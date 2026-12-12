package dev.emotecraftmusic;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

record VoiceSettings(boolean enabled, String microphone, int microphoneGain) {
    static final int DEFAULT_GAIN = 100;
    static final int MAX_GAIN = 300;
    static final VoiceSettings DEFAULT = new VoiceSettings(true, "", DEFAULT_GAIN);

    VoiceSettings {
        microphoneGain = Math.clamp(microphoneGain, 0, MAX_GAIN);
    }

    private static Path settingsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("emotecraft-music").resolve("voice.properties");
    }

    static VoiceSettings load() throws IOException {
        return load(settingsFile());
    }

    static VoiceSettings load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return DEFAULT;
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) { properties.load(reader); }
        int gain;
        try { gain = Integer.parseInt(properties.getProperty("microphoneGain", "100")); }
        catch (NumberFormatException e) { gain = DEFAULT_GAIN; }
        return new VoiceSettings(Boolean.parseBoolean(properties.getProperty("enabled", "true")),
                properties.getProperty("microphone", ""), gain);
    }

    void save() throws IOException { save(settingsFile()); }

    void save(Path file) throws IOException {
        var properties = new Properties();
        properties.setProperty("enabled", Boolean.toString(enabled));
        properties.setProperty("microphone", microphone);
        properties.setProperty("microphoneGain", Integer.toString(microphoneGain));
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), "voice-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) { properties.store(writer, null); }
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
