package dev.emotecraftmusic;

import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

/** Named local lists, edited on the client thread. Track positions preserve duplicate occurrences. */
final class LocalPlaylists {
    static final int MAX_NAME = 80;

    record Playlist(UUID id, String name, List<TrackSource> tracks) {
        Playlist {
            Objects.requireNonNull(id);
            name = cleanName(name);
            tracks = List.copyOf(tracks);
        }

        Playlist withTracks(List<TrackSource> updated) { return new Playlist(id, name, updated); }
    }

    private final MusicListFile<Playlist> file;
    private List<Playlist> entries = List.of();

    LocalPlaylists(Path path) { file = new MusicListFile<>(path, new TypeToken<List<Playlist>>() {}); }

    void load() {
        entries = file.load(snapshot -> {
            var ids = new HashSet<UUID>();
            var names = new HashSet<String>();
            for (Playlist playlist : snapshot) {
                if (!ids.add(playlist.id()) || !names.add(nameKey(playlist.name()))) {
                    throw new IllegalArgumentException("Duplicate playlist ID or name");
                }
            }
        });
    }

    List<Playlist> entries() { return entries; }
    boolean readFailed() { return file.readFailed(); }
    boolean writeFailed() { return file.writeFailed(); }
    void shutdown() throws IOException { file.shutdown(); }

    Playlist find(UUID id) {
        for (Playlist playlist : entries) if (playlist.id().equals(id)) return playlist;
        return null;
    }

    boolean nameTaken(String name, UUID except) {
        var key = nameKey(name);
        for (Playlist playlist : entries) {
            if (!playlist.id().equals(except) && nameKey(playlist.name()).equals(key)) return true;
        }
        return false;
    }

    static String cleanName(String name) {
        String clean = Objects.requireNonNull(name).replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        if (clean.isEmpty() || clean.length() > MAX_NAME) throw new IllegalArgumentException("Invalid playlist name");
        return clean;
    }

    private static String nameKey(String name) { return name.toLowerCase(Locale.ROOT); }

    UUID create(String name, List<TrackSource> tracks) { return create(name, tracks, null); }

    UUID create(String name, List<TrackSource> tracks, CompletableFuture<Boolean> result) {
        var playlist = new Playlist(UUID.randomUUID(), name, tracks);
        if (nameTaken(playlist.name(), null)) throw new IllegalArgumentException("Duplicate playlist name");
        var updated = new ArrayList<>(entries);
        updated.add(playlist);
        publish(updated, result);
        return playlist.id();
    }

    boolean rename(UUID id, String name) {
        String clean = cleanName(name);
        if (nameTaken(clean, id)) throw new IllegalArgumentException("Duplicate playlist name");
        return edit(id, playlist -> new Playlist(id, clean, playlist.tracks()));
    }

    boolean delete(UUID id) {
        var updated = new ArrayList<>(entries);
        if (!updated.removeIf(playlist -> playlist.id().equals(id))) return false;
        publish(updated);
        return true;
    }

    boolean append(UUID id, TrackSource track) { return append(id, track, null); }

    boolean append(UUID id, TrackSource track, CompletableFuture<Boolean> result) {
        return edit(id, playlist -> {
            var updated = new ArrayList<>(playlist.tracks());
            updated.add(Objects.requireNonNull(track));
            return playlist.withTracks(updated);
        }, result);
    }

    boolean remove(UUID id, int index) {
        return edit(id, playlist -> {
            if (index < 0 || index >= playlist.tracks().size()) return playlist;
            var updated = new ArrayList<>(playlist.tracks());
            updated.remove(index);
            return playlist.withTracks(updated);
        });
    }

    boolean move(UUID id, int from, int to) {
        return edit(id, playlist -> {
            int size = playlist.tracks().size();
            if (from < 0 || from >= size || to < 0 || to >= size || from == to) return playlist;
            var updated = new ArrayList<>(playlist.tracks());
            updated.add(to, updated.remove(from));
            return playlist.withTracks(updated);
        });
    }

    private boolean edit(UUID id, UnaryOperator<Playlist> change) { return edit(id, change, null); }

    private boolean edit(UUID id, UnaryOperator<Playlist> change, CompletableFuture<Boolean> result) {
        var existing = find(id);
        if (existing == null) return false;
        var updatedPlaylist = change.apply(existing);
        if (!updatedPlaylist.equals(existing)) {
            var updated = new ArrayList<>(entries);
            updated.set(entries.indexOf(existing), updatedPlaylist);
            publish(updated, result);
        }
        return true;
    }

    private void publish(List<Playlist> updated) { publish(updated, null); }

    private void publish(List<Playlist> updated, CompletableFuture<Boolean> result) {
        entries = List.copyOf(updated);
        file.save(entries, result);
    }
}
