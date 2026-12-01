package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Shared by all song lists. Only the client thread reads or changes cache/texture state. */
final class StudioTrackArtwork {
    static int rowSize(int height) { return Math.min(22, height - 2); }

    static void drawCaption(GuiGraphicsExtractor g, MusicText.TrackCaption caption, int x, float centerY,
                            int width, int height, int ink) {
        boolean compact = height < 21;
        float gap = compact ? 4 : 5.5f;
        NeteaseLibraryView.text(g, caption.title(), x, centerY - gap, width, ink, compact ? 8 : StudioNanoVG.BODY);
        NeteaseLibraryView.text(g, caption.subtitle(), x, centerY + gap, width, StudioPalette.SECONDARY,
                compact ? 7 : StudioNanoVG.SMALL);
    }
    private static final int CAPACITY = 96;
    private static final long RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final StudioTrackArtwork INSTANCE = new StudioTrackArtwork();

    private record Entry(Identifier texture, long retryAt) {}

    private final LinkedHashMap<String, Entry> cache = new LinkedHashMap<>(16, .75f, true);
    private final HashSet<String> pending = new HashSet<>();
    private final ThreadPoolExecutor loader = new ThreadPoolExecutor(3, 3, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(24), Thread.ofVirtual().name("Studio track artwork-", 0).factory());
    private int sequence;
    private boolean closed;

    private StudioTrackArtwork() { loader.allowCoreThreadTimeOut(true); }

    static void draw(GuiGraphicsExtractor g, TrackSource track, int x, int y, int size, boolean accent) {
        StudioSkin.draw(g, "emphasis", x, y, size, size);
        if (track != null) {
            MusicMod music = MusicMod.instance();
            if (music != null && music.hud().drawCover(g, track, x, y, size)) return;
            if (INSTANCE.drawOnline(g, track, x, y, size)) return;
        }
        int icon = Math.max(1, size * 3 / 4);
        int inset = (size - icon) / 2;
        StudioSkin.draw(g, accent ? "note_accent" : "note", x + inset, y + inset, icon, icon);
    }

    static void drawNetease(GuiGraphicsExtractor g, String url, int x, int y, int size, boolean avatar, String icon) {
        if (!avatar) StudioSkin.draw(g, "nav_selected", x, y, size, size);
        if (!url.isBlank() && INSTANCE.drawCached(g, (avatar ? "avatar:" : "playlist:") + url,
                () -> OnlineTrackDetails.neteaseArtwork(url, avatar), x, y, size)) return;
        int inset = size / 5;
        StudioSkin.drawTinted(g, icon, x + inset, y + inset, size - 2 * inset, size - 2 * inset, StudioPalette.ACCENT);
    }

    private boolean drawOnline(GuiGraphicsExtractor g, TrackSource track, int x, int y, int size) {
        return track.isOnlineSong() && drawCached(g, track.kind().name() + ":" + track.value(),
                () -> OnlineTrackDetails.cover(OnlineTrackDetails.track(track)), x, y, size);
    }

    private boolean drawCached(GuiGraphicsExtractor g, String key, StudioListPanel.Work<int[]> work, int x, int y, int size) {
        if (closed) return false;
        var entry = cache.get(key);
        if (entry != null) {
            if (entry.texture() != null) {
                StudioSkin.image(g, entry.texture(), x, y, size, size, FilterMode.LINEAR);
                return true;
            }
            if (System.nanoTime() - entry.retryAt() < 0) return false;
        }
        if (pending.add(key)) {
            var client = Minecraft.getInstance();
            try {
                loader.execute(() -> load(client, key, work));
            } catch (RejectedExecutionException e) {
                pending.remove(key); // The next render may retry once a slot is available.
            }
        }
        return false;
    }

    private void load(Minecraft client, String key, StudioListPanel.Work<int[]> work) {
        int[] pixels = null;
        try {
            pixels = work.run();
        } catch (IOException | RuntimeException ignored) {
            // Invalid metadata or a failed image leaves the placeholder in place.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            int[] result = pixels;
            client.execute(() -> complete(client, key, result));
        }
    }

    private void complete(Minecraft client, String key, int[] pixels) {
        pending.remove(key);
        if (closed) return;
        var id = pixels == null ? null : upload(client, pixels);
        cache.put(key, new Entry(id, System.nanoTime() + RETRY_NANOS));
        if (cache.size() > CAPACITY) {
            var evicted = cache.pollFirstEntry().getValue().texture();
            if (evicted != null) client.getTextureManager().release(evicted);
        }
    }

    private Identifier upload(Minecraft client, int[] pixels) {
        int size = OnlineTrackDetails.COVER_SIZE;
        var id = Identifier.fromNamespaceAndPath("emotecraft_music", "track_thumbnail/" + sequence++);
        var image = new NativeImage(size, size, false);
        DynamicTexture texture = null;
        try {
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) image.setPixel(x, y, pixels[y * size + x]);
            }
            texture = new DynamicTexture(() -> "Emotecraft Music track thumbnail", image);
            client.getTextureManager().register(id, texture);
            return id;
        } catch (RuntimeException e) {
            if (texture == null) image.close();
            else texture.close();
            return null;
        }
    }

    static void shutdown(Minecraft client) {
        INSTANCE.closed = true;
        INSTANCE.loader.shutdownNow();
        INSTANCE.pending.clear();
        for (var entry : INSTANCE.cache.values()) {
            if (entry.texture() != null) client.getTextureManager().release(entry.texture());
        }
        INSTANCE.cache.clear();
    }
}
