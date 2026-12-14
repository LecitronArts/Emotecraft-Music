package dev.emotecraftmusic;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import net.minecraft.client.renderer.texture.DynamicTexture;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.FilterMode;

/** Shared in-world panel for playback and SSTV transfers. */
final class MusicHud {
    static final Identifier ID = Identifier.fromNamespaceAndPath("emotecraft_music", "now_playing");
    private static final Identifier COVER = Identifier.fromNamespaceAndPath("emotecraft_music", "playing_cover");
    private static final int MARGIN = 8, WIDTH = 312, HEIGHT = 116;
    private static final int MAX_HEIGHT = HEIGHT + 2 * SstvHud.ROW_HEIGHT;
    private static final int FILE_ROW_HEIGHT = 72, MAX_FILE_ROWS = 4;
    private static final int ARTWORK_SIZE = 48, LYRIC_X = 121, LYRIC_WIDTH = 176;
    private static final int PROGRESS_Y = 97, PROGRESS_HEIGHT = 4;
    static final int ARTWORK_TOP = 12;
    static final int LYRIC_TOP_FEATHER = 10;
    private static final float DEFAULT_SCALE = .74f;
    private static final long OPEN = 280_000_000L, CLOSE = 220_000_000L;

    private final MusicMod music;
    private final VoiceHud voice = new VoiceHud();
    private final SstvHud sstv = new SstvHud();
    private final ChatSpeechCaption speech = new ChatSpeechCaption();
    private Card card;
    private StudioBackdrop.Region region;
    private final StudioMotion.Value playbackReveal = new StudioMotion.Value(0);
    // Keep rows keyed to the transfer itself so phase changes do not restart their motion.
    private final java.util.Map<String, FileHudRow> fileRows = new java.util.LinkedHashMap<>();

    private static final class FileHudRow {
        private OpusFileTransfer.Status status;
        private final StudioMotion.Value visibility = new StudioMotion.Value(0);
        private float progress;
        private long progressUpdated;
        private String progressPhase;
        private float reveal;

        private float smoothProgress(float target, String phase) {
            long now = System.nanoTime();
            if ("preparing".equals(progressPhase) && "sending".equals(phase)) progress = 0;
            progressPhase = phase;
            if (StudioMotion.reduced()) {
                progress = target;
            } else if (progressUpdated != 0) {
                float elapsed = Math.clamp((now - progressUpdated) / 1_000_000_000f, 0, .1f);
                float blend = 1 - (float) Math.exp(-elapsed / .14f);
                progress = Math.fma(target - progress, blend, progress);
            }
            progressUpdated = now;
            return progress;
        }
    }

    MusicHud(MusicMod music) { this.music = music; }

    SstvHud sstv() { return sstv; }

    void register() {
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, ID, (graphics, delta) -> extract(graphics));
    }

    void prepareSpeech(String message, long duration) {
        releaseLyrics();
        speech.prepare(message, duration);
    }

    void prepare(Minecraft client, TrackSource source, long lyricStart, long leadIn, long duration) {
        speech.clear();
        releaseLyrics();
        var next = new Card(source, lyricStart, leadIn, duration);
        card = next;
        if (!source.isOnlineSong()) {
            next.lyrics = TimedLyrics.parse("");
            return;
        }
        OnlineTrackDetails.Track track;
        try { track = OnlineTrackDetails.track(source); }
        catch (java.io.IOException e) { next.lyrics = TimedLyrics.parse(""); return; }
        next.lyricsTask = Thread.startVirtualThread(() -> {
            try {
                var lyrics = OnlineTrackDetails.lyrics(source, track, music.sources());
                client.execute(() -> {
                    if (card == next && !next.ended) {
                        next.lyrics = lyrics;
                        next.translated = lyrics.lines().stream().anyMatch(line -> !line.translation().isEmpty());
                    }
                });
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        updatePresentation(next, track);
        next.coverTask = Thread.startVirtualThread(() -> {
            try {
                var presentation = OnlineTrackDetails.presentation(track);
                if (presentation != track) client.execute(() -> {
                    if (card == next && !next.ended) updatePresentation(next, presentation);
                });
                var pixels = OnlineTrackDetails.coverPrepared(source, presentation, music.sources());
                if (pixels == null) return;
                client.execute(() -> {
                    if (card == next && !next.ended) installCover(client, next, pixels);
                });
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
    }

    void resumeLoop(Minecraft client, TrackSource source, long lyricStart, long leadIn, long duration) {
        if (card == null || card.ended || !card.source.equals(source)) {
            prepare(client, source, lyricStart, leadIn, duration);
        }
    }

    private static void updatePresentation(Card card, OnlineTrackDetails.Track track) {
        String title = OnlineTrackDetails.field(track.info(), "name").strip();
        if (!title.isEmpty()) card.title = title;
        card.artist = OnlineTrackDetails.field(track.info(), "singer").strip();
    }

    private static void installCover(Minecraft client, Card card, int[] pixels) {
        int size = OnlineTrackDetails.COVER_SIZE;
        var image = new NativeImage(size, size, false);
        DynamicTexture texture = null;
        try {
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) image.setPixel(x, y, pixels[y * size + x]);
            }
            texture = new DynamicTexture(() -> "Emotecraft Music cover", image);
            client.getTextureManager().register(COVER, texture);
            card.cover = true;
        } catch (RuntimeException e) {
            if (texture == null) image.close();
            else texture.close();
        }
    }

    boolean drawCover(GuiGraphicsExtractor g, TrackSource source, int x, int y, int size) {
        if (card == null || !card.cover || !card.source.equals(source)) return false;
        StudioSkin.image(g, COVER, x, y, size, size, FilterMode.LINEAR);
        return true;
    }

    long lyricOffset(TrackSource source) {
        return card != null && card.source.equals(source) ? card.lyricStart - card.leadIn : 0;
    }

    void stop() {
        speech.stop();
        stopLyrics();
    }

    private void stopLyrics() {
        if (card == null || card.ended) return;
        card.ended = true;
        if (card.lyricsTask != null) card.lyricsTask.interrupt();
        if (card.coverTask != null) card.coverTask.interrupt();
    }

    void tick(Minecraft client) {
        sstv.tick(client);
        if (client.player == null) {
            clear();
            return;
        }
        if (music.playing(client) == null) stop();
        // Retire finished playback even when the HUD callback is hidden.
        if ((speech.ended() || (card != null && card.ended)) && playbackReveal.approach(0, OPEN, CLOSE) <= 0) {
            speech.clear();
            releaseLyrics();
        }
    }

    void clear() {
        speech.clear();
        releaseLyrics();
        playbackReveal.snap(0);
        voice.clear();
        region = null;
    }

    private void releaseLyrics() {
        stopLyrics();
        if (card != null && card.cover) Minecraft.getInstance().getTextureManager().release(COVER);
        card = null;
    }

    private void extract(GuiGraphicsExtractor g) {
        region = null;
        if (!MusicControls.hudVisible()) return;
        var client = Minecraft.getInstance();
        if (client.player == null || client.gui.screen() instanceof StudioWindow) return;

        boolean speaking = speech.present();
        long position = speaking ? (speech.ended() ? -1 : music.hudSpeechPosition(client))
                : (card == null || card.ended ? -1 : music.hudPosition(client));
        // Keep the last rendered playback position as the pause screen opens.
        if (position >= 0 && !client.isPaused()) {
            if (speaking) speech.position(position);
            else card.position = position;
        }
        float playback = playbackReveal.approach(position >= 0 ? 1 : 0, OPEN, CLOSE);
        int fullPlaybackHeight = speaking ? ChatSpeechCaption.HEIGHT : card == null ? 0 : HEIGHT;
        float playbackHeight = fullPlaybackHeight * playback;
        var transfer = sstv.frame();
        voice.frame(music.voice());
        float voiceTop = playbackHeight + transfer.height();
        var statuses = OpusFileTransfer.statuses();
        var visibleNames = new java.util.HashSet<String>();
        for (var status : statuses) {
            visibleNames.add(status.id());
            fileRows.computeIfAbsent(status.id(), ignored -> new FileHudRow()).status = status;
        }
        float fileTop = voiceTop + voice.height();
        var files = new java.util.ArrayList<FileHudRow>(fileRows.values());
        float fileHeight = 0;
        for (var row : files) {
            row.reveal = row.visibility.approach(visibleNames.contains(row.status.id()) ? 1 : 0,
                    StudioMotion.OPEN, StudioMotion.CLOSE);
            fileHeight += FILE_ROW_HEIGHT * row.reveal;
        }
        fileRows.entrySet().removeIf(entry -> !visibleNames.contains(entry.getKey()) && entry.getValue().reveal <= 0);
        files.removeIf(row -> row.reveal <= 0);
        float height = fileTop + fileHeight;
        if (height < 1) return;
        float preceding = Math.max(fullPlaybackHeight == 0 ? 0 : playback, transfer.reveal());
        float visibility = files.isEmpty() ? Math.max(preceding, voice.reveal()) : 1f;

        // Reserve room for both transfers without changing the text scale as rows animate.
        float maxWidth = Math.min(g.guiWidth() - 2f * MARGIN, g.guiWidth() / 3f);
        float maxHeight = (g.guiHeight() - 2f * MARGIN) * .75f;
        int fileReserve = Math.min(MAX_FILE_ROWS, Math.max(statuses.size(), fileRows.size())) * FILE_ROW_HEIGHT;
        int cropHeight = (playbackHeight > 0 ? fullPlaybackHeight : 0) + transfer.fullHeight() + voice.fullHeight() + fileReserve;
        float fit = Math.min(DEFAULT_SCALE, Math.min(maxWidth / WIDTH, maxHeight / Math.max(MAX_HEIGHT, cropHeight)));
        if (fit <= 0) return;
        float scale = fit * (.96f + .04f * visibility);
        var window = client.getWindow();
        int guiScale = window.getGuiScale();
        float left = Math.round((window.getWidth() - WIDTH * scale * guiScale) / 2f) / (float) guiScale;
        float radius = Math.min(19, height / 2);
        // Resize the blur targets only when the set of sections changes, never during a reveal.
        region = new StudioBackdrop.Region(left, MARGIN, WIDTH * scale, height * scale,
                visibility, radius * scale, true, WIDTH * fit, cropHeight * fit, voice.height() * scale);
        g.pose().pushMatrix().translate(left, MARGIN).scale(scale);
        try {
            var font = StudioNanoVG.get();
            font.beginHud(fit);
            try {
                if (playbackHeight >= 1) {
                    if (speaking) speech.draw(g, font, fit, WIDTH, playback, playbackHeight);
                    else drawMusicSection(g, client, font, playback, playbackHeight);
                    if (transfer.height() >= 1) divider(g, playbackHeight, Math.min(playback, transfer.reveal()));
                }
                sstv.draw(g, client, font, transfer, playbackHeight, WIDTH);
                voice.draw(g, font, voiceTop, WIDTH, voiceTop >= 1 ? preceding : 0);
                float fileY = fileTop;
                for (var row : files) {
                    var file = row.status;
                    int y = Math.round(fileY);
                    if (y > 0) divider(g, y, row.reveal);
                    int clipBottom = (int) Math.ceil(fileY + FILE_ROW_HEIGHT * row.reveal);
                    float alpha = StudioSkin.opacity(row.reveal);
                    g.enableScissor(0, (int) Math.floor(fileY), WIDTH, clipBottom);
                    g.pose().pushMatrix().translate(0, fileY - 5 * (1 - row.reveal));
                    try {
                        String stateKey = file.phase().equals("received") ? "complete"
                                : file.phase().equals("failed") ? "failure_status" : file.phase();
                        String state = FileTransferScreen.label(stateKey).getString();
                        float progress = row.smoothProgress(file.phase().equals("received") ? 1 : file.progress(), file.phase());
                        String percentage = SstvPanel.percent(progress).getString();
                        float percentageWidth = font.width(percentage, 12);
                        float right = WIDTH - 12;
                        font.draw(g, font.fit(state, right - 12 - percentageWidth, 14), 12, 19, 0xfff7f9ff, 14);
                        font.draw(g, percentage, right - percentageWidth, 19, 0xfff7f9ff, 12);

                        String caption;
                        String sender = transferSender(client, file.id());
                        if (sender != null) {
                            caption = FileTransferScreen.label("source_status", sender).getString();
                            if (file.phase().equals("received")) {
                                caption += " - " + file.name();
                            }
                        } else {
                            caption = file.name();
                        }
                        font.draw(g, font.fit(caption, right - 12, 10), 12, 39, 0xd4dce5f7, 10);

                        int trackWidth = WIDTH - 24;
                        StudioSkin.draw(g, "hud_progress", 12, 56, trackWidth, 4, .24f);
                        int filled = Math.round(trackWidth * progress);
                        if (filled > 0) StudioSkin.draw(g, "hud_progress", 12, 56, filled, 4, .94f);
                    } finally {
                        g.pose().popMatrix();
                        g.disableScissor();
                        StudioSkin.opacity(alpha);
                    }
                    fileY += FILE_ROW_HEIGHT * row.reveal;
                }
            } finally {
                font.end();
            }
        } finally {
            g.pose().popMatrix();
        }
    }

    private static String transferSender(Minecraft client, String transferId) {
        try {
            var info = client.getConnection().getPlayerInfo(java.util.UUID.fromString(transferId));
            return info == null ? null : info.getProfile().name();
        } catch (IllegalArgumentException | NullPointerException ignored) {
            return null;
        }
    }

    static void divider(GuiGraphicsExtractor g, float top, float opacity) {
        // Inset the separator to the same grid as the artwork and transfer previews.
        int y = Math.round(top);
        g.fill(12, y, WIDTH - 12, y + 1, (Math.round(30 * opacity) << 24) | 0xdce5f7);
    }

    private void drawMusicSection(GuiGraphicsExtractor g, Minecraft client, StudioNanoVG font,
                                  float reveal, float height) {
        float previousAlpha = StudioSkin.opacity(reveal);
        g.enableScissor(0, 0, WIDTH, (int) Math.ceil(height));
        try {
            if (!drawCover(g, card.source, 12, ARTWORK_TOP, ARTWORK_SIZE)) {
                StudioSkin.draw(g, "artwork", 12, ARTWORK_TOP, ARTWORK_SIZE, ARTWORK_SIZE, .65f);
            }
            StudioSkin.draw(g, "hud_note", 91, 12, 18, 18, .92f);
            font.draw(g, font.fit(card.title, 97, 14), 12, 80, 0xfff7f9ff, 14);
            String subtitle = card.artist.isBlank() ? sourceName(card.source) : card.artist;
            font.draw(g, font.fit(subtitle, 97, 10), 12, 97, 0xe0dce5f7, 10);
            drawLyrics(g, font, card);
            drawProgress(g, font, card, client.isPaused() || music.hudPaused());
        } finally {
            g.disableScissor();
            StudioSkin.opacity(previousAlpha);
        }
    }

    private static void drawLyrics(GuiGraphicsExtractor g, StudioNanoVG font, Card card) {
        if (card.lyrics == null || card.lyrics.lines().isEmpty()) {
            String key = card.lyrics == null ? "loading" : "no_lyrics";
            String message = MusicText.tr("emotecraft_music.song." + key).getString();
            font.draw(g, font.fit(message, LYRIC_WIDTH, 12), LYRIC_X, 48, 0xd4dce5f7, 12);
        } else {
            long lyricTime = card.position - card.leadIn + card.lyricStart;
            int current = card.position < card.leadIn ? -1 : card.lyrics.indexAt(lyricTime);
            long now = System.nanoTime();
            if (current != card.lyricIndex) {
                card.lyricChanged = current == card.lyricIndex + 1 ? now : 0;
                card.lyricIndex = current;
            }
            float progress = StudioMotion.reduced() || card.lyricChanged == 0 ? 1
                    : StudioMotion.ease(StudioMotion.elapsed(card.lyricChanged, 360_000_000L));
            var lines = card.lyrics.lines();
            g.enableScissor(115, ARTWORK_TOP, 304, 96);
            try {
                for (int i = Math.max(0, current - 5); i <= current; i++) {
                    float relative = i - current + 1 - progress;
                    float y = (card.translated ? 65 : 70) + (card.translated ? 26 : 16) * relative;
                    float distance = Math.abs(relative);
                    float opacity = Math.clamp(1 - .12f * distance, .22f, 1);
                    float blur = lyricBlur(y, card.translated ? 65 : 70);
                    var line = lines.get(i);
                    long duration = i + 1 < lines.size() ? lines.get(i + 1).millis() - line.millis() : Long.MAX_VALUE;
                    long elapsed = Math.clamp(lyricTime - line.millis(), 0, duration);
                    drawLyricLine(g, font, line.text(), y, 12, 0xf8f9ff, opacity * lyricBottomEdge(y), blur, elapsed, duration);
                    float translatedY = y + 12;
                    drawLyricLine(g, font, line.translation(), translatedY, 10, 0xe1e9fa,
                            .82f * opacity * lyricBottomEdge(translatedY), blur, elapsed, duration);
                }
            } finally {
                g.disableScissor();
            }
        }
    }

    private static void drawProgress(GuiGraphicsExtractor g, StudioNanoVG font, Card card, boolean paused) {
        int size = StudioNanoVG.SMALL;
        int gap = 6;
        String elapsed = MusicTimeline.time(card.position);
        String total = MusicTimeline.time(card.duration);
        int elapsedWidth = (int) Math.ceil(font.width(elapsed, size));
        int totalWidth = (int) Math.ceil(font.width(total, size));
        int trackX = LYRIC_X + elapsedWidth + gap;
        int totalX = LYRIC_X + LYRIC_WIDTH - totalWidth;
        int trackWidth = Math.max(0, totalX - gap - trackX);
        float labelY = PROGRESS_Y + PROGRESS_HEIGHT / 2f;
        font.draw(g, elapsed, LYRIC_X, labelY, 0xcfdce5f7, size);
        font.draw(g, total, totalX, labelY, 0xcfdce5f7, size);
        StudioSkin.draw(g, "hud_progress", trackX, PROGRESS_Y, trackWidth, PROGRESS_HEIGHT, .22f);
        float target = MusicTimeline.progress(card.position, card.duration);
        long now = System.nanoTime();
        if (card.progressNanos == 0 || StudioMotion.reduced()
                || (paused && card.progressPaused && target != card.progressTarget)) {
            card.progress = target;
        } else if (Math.abs(target - card.progress) * card.duration > 500) {
            // Catch up immediately after a seek or a long frame gap.
            card.progress = target;
        } else if (!paused && !card.ended) {
            card.progress = MusicTimeline.animateProgress(card.progress, target, now - card.progressNanos);
        }
        card.progressNanos = now;
        card.progressPaused = paused;
        card.progressTarget = target;
        float filled = trackWidth * card.progress;
        if (filled > 0) {
            int spriteWidth = (int) Math.ceil(filled);
            // Keep the moving edge at fractional coordinates between whole GUI units.
            g.pose().pushMatrix().translate(trackX, PROGRESS_Y).scale(filled / spriteWidth, 1);
            try {
                StudioSkin.draw(g, "hud_progress", 0, 0, spriteWidth, PROGRESS_HEIGHT, .93f);
            } finally {
                g.pose().popMatrix();
            }
        }
    }

    private static void drawLyricLine(GuiGraphicsExtractor g, StudioNanoVG font, String text, float y,
                                      int size, int rgb, float alpha, float blur, long elapsed, long duration) {
        if (text.isEmpty() || alpha < .01f) return;
        int color = Math.round(alpha * 255) << 24 | rgb;
        float overflow = Math.max(0, font.width(text, size) - LYRIC_WIDTH);
        float offset = StudioMotion.reduced() ? 0 : LyricScroll.offset(overflow, elapsed, duration);
        font.drawFaded(g, text, LYRIC_X - offset, y, color, size, blur, LYRIC_X, LYRIC_WIDTH, offset, overflow,
                ARTWORK_TOP, LYRIC_TOP_FEATHER);
    }

    static float lyricBlur(float y, float focusY) {
        return 2.6f * (1 - smooth(ARTWORK_TOP, focusY, y));
    }

    private static float lyricBottomEdge(float y) {
        return 1 - smooth(78, 88, y);
    }

    private static float smooth(float start, float end, float value) {
        float t = Math.clamp((value - start) / (end - start), 0, 1);
        return t * t * (3 - 2 * t);
    }

    void renderBackdrop(GameRenderer renderer) {
        if (!MusicControls.hudVisible()) return;
        var pending = region;
        region = null;
        if (pending != null) StudioBackdrop.render(renderer.mainRenderTarget(), pending,
                Minecraft.getInstance().getWindow().getGuiScale(), Math.max(1, Math.round(7 * pending.alpha())));
    }

    private static String sourceName(TrackSource source) {
        return MusicText.tr("emotecraft_music.hud.source." + source.kind().name().toLowerCase(java.util.Locale.ROOT)).getString();
    }

    private static final class Card {
        final TrackSource source;
        String title;
        String artist = "";
        final long lyricStart, leadIn, duration;
        TimedLyrics lyrics;
        long position, lyricChanged;
        int lyricIndex = -2;
        boolean translated;
        Thread lyricsTask, coverTask;
        boolean ended, cover;
        float progress, progressTarget;
        long progressNanos;
        boolean progressPaused;

        Card(TrackSource source, long lyricStart, long leadIn, long duration) {
            this.source = source;
            this.lyricStart = lyricStart;
            this.leadIn = leadIn;
            this.duration = duration;
            this.title = MusicText.title(source).getString();
        }
    }
}
