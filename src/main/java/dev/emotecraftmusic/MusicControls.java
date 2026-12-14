package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Client-thread playback preferences and Minecraft-managed shortcut bindings. */
final class MusicControls {
    private static final Logger LOG = LoggerFactory.getLogger("Emotecraft Music");
    private static final long SAVE_DELAY = TimeUnit.MILLISECONDS.toNanos(400);
    private static final long RETRY_DELAY = TimeUnit.SECONDS.toNanos(5);
    private static final String NEXT = "key.emotecraft_music.next_track";
    private static final String PREVIOUS = "key.emotecraft_music.previous_track";
    private static final String STOP = "key.emotecraft_music.stop";
    private static final Path FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("emotecraft-music").resolve("playback.properties");

    private static KeyMapping next;
    private static KeyMapping previous;
    private static KeyMapping stop;
    private static volatile float volume = 1f;
    private static volatile float imageVolume;
    private static boolean hudVisible = true;
    private static PlaybackMode playbackMode = PlaybackMode.SEQUENTIAL;
    private static boolean dirty;
    private static long saveAt;

    private MusicControls() {}

    static void register(MusicMod music, KeyMapping.Category category) {
        load();
        next = bind(NEXT, category);
        previous = bind(PREVIOUS, category);
        stop = bind(STOP, category);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Drain queued presses even when a screen or the title menu owns input.
            boolean stopPressed = pressed(stop);
            boolean previousPressed = pressed(previous);
            boolean nextPressed = pressed(next);
            if (client.player != null && client.gui.screen() == null) {
                if (stopPressed) music.stop(client);
                else if (previousPressed) music.previousTrack();
                else if (nextPressed) music.nextTrack();
            }
            if (dirty && System.nanoTime() - saveAt >= 0) flush();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> flush());
    }

    private static KeyMapping bind(String name, KeyMapping.Category category) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping(name, InputConstants.UNKNOWN.getValue(), category));
    }

    private static boolean pressed(KeyMapping mapping) {
        boolean pressed = false;
        while (mapping.consumeClick()) pressed = true;
        return pressed;
    }

    static Component previousKey() { return keyLabel(previous); }
    static Component nextKey() { return keyLabel(next); }
    static Component stopKey() { return keyLabel(stop); }

    private static Component keyLabel(KeyMapping mapping) {
        return mapping == null || mapping.isUnbound()
                ? MusicText.tr("emotecraft_music.preferences.unbound")
                : mapping.getTranslatedKeyMessage();
    }

    static float volume() { return volume; }

    static void volume(float gain) {
        if (!Float.isFinite(gain)) return;
        float clamped = Math.clamp(gain, 0f, 1f);
        if (volume == clamped) return;
        volume = clamped;
        scheduleSave();
    }

    static float imageVolume() { return imageVolume; }

    static void imageVolume(float gain) {
        if (!Float.isFinite(gain)) return;
        float clamped = Math.clamp(gain, 0f, 1f);
        if (imageVolume == clamped) return;
        imageVolume = clamped;
        scheduleSave();
    }

    static boolean hudVisible() { return hudVisible; }

    static void hudVisible(boolean visible) {
        if (hudVisible == visible) return;
        hudVisible = visible;
        scheduleSave();
    }

    static PlaybackMode playbackMode() { return playbackMode; }

    static void cyclePlaybackMode() {
        setPlaybackMode(playbackMode.next());
    }

    static void setPlaybackMode(PlaybackMode mode) {
        if (playbackMode == mode) return;
        playbackMode = mode;
        scheduleSave();
    }

    private static void scheduleSave() {
        dirty = true;
        saveAt = System.nanoTime() + SAVE_DELAY;
    }

    private static void load() {
        if (Files.notExists(FILE)) return;
        Properties preferences = new Properties();
        try (var input = Files.newInputStream(FILE)) {
            preferences.load(input);
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Could not read playback preferences from {}", FILE, e);
            return;
        }
        try {
            float savedImageVolume = Float.parseFloat(preferences.getProperty("imageVolume", "0"));
            if (Float.isFinite(savedImageVolume)) imageVolume = Math.clamp(savedImageVolume, 0f, 1f);
        } catch (NumberFormatException e) {
            LOG.warn("Invalid image volume in {}", FILE);
        }
        playbackMode = PlaybackMode.fromKey(preferences.getProperty("playbackMode"));
        hudVisible = !"false".equalsIgnoreCase(preferences.getProperty("hudVisible", "true").trim());
        try {
            float savedVolume = Float.parseFloat(preferences.getProperty("volume", "1"));
            if (Float.isFinite(savedVolume)) volume = Math.clamp(savedVolume, 0f, 1f);
        } catch (NumberFormatException e) {
            LOG.warn("Invalid volume in {}", FILE);
        }
    }

    static void flush() {
        if (!dirty) return;
        Properties preferences = new Properties();
        preferences.setProperty("volume", Float.toString(volume));
        preferences.setProperty("imageVolume", Float.toString(imageVolume));
        preferences.setProperty("hudVisible", Boolean.toString(hudVisible));
        preferences.setProperty("playbackMode", playbackMode.key());
        Path temporary = null;
        try {
            Files.createDirectories(FILE.getParent());
            temporary = Files.createTempFile(FILE.getParent(), "playback-", ".tmp");
            try (var output = Files.newOutputStream(temporary)) {
                preferences.store(output, "Emotecraft Music playback preferences");
            }
            try {
                Files.move(temporary, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, FILE, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException e) {
            saveAt = System.nanoTime() + RETRY_DELAY;
            LOG.warn("Could not save playback preferences to {}", FILE, e);
        } finally {
            if (temporary != null && dirty) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    LOG.debug("Could not remove temporary preferences file {}", temporary, e);
                }
            }
        }
    }
}
