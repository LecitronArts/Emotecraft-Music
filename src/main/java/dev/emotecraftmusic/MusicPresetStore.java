package dev.emotecraftmusic;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonArray;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

final class MusicPresetStore {
    private static final int MAX_ENTRIES = 128;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path path;
    private List<MusicPreset> entries = List.of();

    MusicPresetStore(Path path) { this.path = path; }

    void load() throws IOException {
        if (Files.notExists(path)) {
            entries = List.of();
            return;
        }
        if (Files.size(path) > MAX_BYTES) throw new IOException("Preset file exceeds size limit");
        try (var reader = Files.newBufferedReader(path)) {
            JsonArray stored = JSON.fromJson(reader, JsonArray.class);
            if (stored == null || stored.size() > MAX_ENTRIES) throw new IOException("Invalid preset count");
            var ids = new HashSet<UUID>();
            var loaded = new ArrayList<MusicPreset>();
            for (var row : stored) {
                if (TrackSource.isRetiredTrackEntry(row)) continue;
                var preset = JSON.fromJson(row, MusicPreset.class);
                if (preset == null || !ids.add(preset.id())) throw new IOException("Invalid preset identity");
                loaded.add(preset);
            }
            entries = List.copyOf(loaded);
        } catch (JsonParseException e) {
            throw new IOException("Invalid music presets", e);
        }
    }

    List<MusicPreset> entries() { return entries; }

    void put(MusicPreset preset) throws IOException {
        var updated = new ArrayList<>(entries);
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).id().equals(preset.id())) {
                updated.set(i, preset);
                save(updated);
                return;
            }
        }
        if (updated.size() >= MAX_ENTRIES) throw new MusicText.Failure("emotecraft_music.preset.limit", MAX_ENTRIES);
        updated.addFirst(preset);
        save(updated);
    }

    void delete(UUID id) throws IOException {
        var updated = new ArrayList<>(entries);
        if (updated.removeIf(preset -> preset.id().equals(id))) save(updated);
    }

    private void save(List<MusicPreset> updated) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), "music-presets-", ".tmp");
        try {
            Files.writeString(temporary, JSON.toJson(updated));
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
            entries = List.copyOf(updated);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
