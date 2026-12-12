package dev.emotecraftmusic;

import com.google.gson.reflect.TypeToken;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class LocalPlaylistsSmoke {
    private static final TrackSource LOCAL = TrackSource.library("a.opus");
    private static final TrackSource FILE = new TrackSource(TrackSource.Kind.FILE, "C:/missing/music.opus", "Missing file");
    private static final TrackSource URL = new TrackSource(TrackSource.Kind.URL, "https://example.invalid/a.opus", "Link");
    private static final TrackSource SOURCE = new TrackSource(TrackSource.Kind.SOURCE, "custom:offline", "Custom source");
    private static final TrackSource NETEASE = new TrackSource(TrackSource.Kind.NETEASE_ONLINE, "123", "NetEase");

    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory("emusic-playlist-smoke-");
        var queuePath = directory.resolve("queue.json");
        var playlistPath = directory.resolve("playlists.json");
        try {
            verifyPersistence(queuePath, playlistPath);
            verifyCorruption(queuePath, playlistPath);
            verifySaveResults(directory);
            System.out.println("Queue persistence and local playlists smoke passed");
        } finally {
            Files.deleteIfExists(queuePath);
            Files.deleteIfExists(playlistPath);
            Files.deleteIfExists(directory);
        }
    }

    private static void verifySaveResults(Path directory) throws Exception {
        var path = directory.resolve("confirmed-playlists.json");
        var playlists = new LocalPlaylists(path);
        try {
            var created = new java.util.concurrent.CompletableFuture<Boolean>();
            var id = playlists.create("Confirmed", List.of(LOCAL), created);
            check(created.get(5, java.util.concurrent.TimeUnit.SECONDS) && Files.isRegularFile(path),
                    "playlist creation reports success after writing the file");
            Files.delete(path);
            Files.createDirectory(path); // Force replacement to fail on all supported systems.
            var appended = new java.util.concurrent.CompletableFuture<Boolean>();
            check(playlists.append(id, URL, appended), "append accepted in memory");
            check(!appended.get(5, java.util.concurrent.TimeUnit.SECONDS) && playlists.writeFailed(),
                    "append reports the failed write to its caller");
            Files.delete(path);
            var recovered = new java.util.concurrent.CompletableFuture<Boolean>();
            check(playlists.append(id, SOURCE, recovered) && recovered.get(5, java.util.concurrent.TimeUnit.SECONDS),
                    "the next write can succeed after the filesystem recovers");
        } finally {
            try { playlists.shutdown(); }
            finally { Files.deleteIfExists(path); }
        }
    }

    private static void verifyPersistence(Path queuePath, Path playlistPath) throws Exception {
        var playlistFile = new LocalPlaylists(playlistPath);
        playlistFile.load();
        var queueFile = queueFile(queuePath);
        var queue = new PlaybackQueue(queueFile::save);
        queue.restoreRows(queueFile.load(ignored -> {}));
        check(queue.size() == 0 && playlistFile.entries().isEmpty(), "first launch has empty lists");
        var first = queue.append(LOCAL);
        queue.append(URL);
        var duplicate = queue.append(LOCAL);
        var priority = queue.playNext(NETEASE);
        queue.append(FILE);
        queue.append(SOURCE);
        check(queue.move(duplicate.id(), 1), "drag reorder");
        check(queue.remove(first.id()), "remove one duplicate");
        queue.append(LOCAL);
        var savedTracks = List.of(NETEASE, LOCAL, URL, FILE, SOURCE, LOCAL);
        check(queue.sources().equals(savedTracks), "visible order after queue edits");

        var id = playlistFile.create("  通勤 Mix  ", queue.sources());
        check(playlistFile.find(id).name().equals("通勤 Mix"), "stored name is trimmed");
        reject(() -> playlistFile.create("通勤 mix", List.of()), "case-insensitive name uniqueness");
        reject(() -> playlistFile.create(" \t", List.of()), "blank names rejected");
        var emptyId = playlistFile.create("Empty", List.of());
        reject(() -> playlistFile.rename(emptyId, "通勤 mix"), "duplicate rename rejected");
        check(playlistFile.rename(id, "Daily mix"), "rename existing playlist");
        check(playlistFile.append(id, URL) && playlistFile.move(id, 6, 1) && playlistFile.remove(id, 3), "playlist edits");
        check(queue.sources().equals(savedTracks), "edits never reach current queue");
        check(playlistFile.delete(emptyId), "delete empty playlist");
        var savedPlaylist = playlistFile.find(id);
        check(savedPlaylist.tracks().equals(List.of(NETEASE, URL, LOCAL, FILE, SOURCE, LOCAL)), "playlist order");
        check(queue.started(queue.select(priority.id())), "playback settles without rewriting queue");
        queue.loadFailed(queue.select(duplicate.id()));
        playlistFile.shutdown();
        queueFile.shutdown();

        var restoredFile = queueFile(queuePath);
        var restored = new PlaybackQueue(restoredFile::save);
        restored.restoreRows(restoredFile.load(ignored -> {}));
        check(restored.sources().equals(savedTracks), "mixed queue and duplicate positions round-trip");
        check(restored.currentListId() == 0 && restored.previous() == null, "playback and navigation history reset");
        check(restored.next(PlaybackMode.SEQUENTIAL).entry().equals(restored.entries().getFirst()), "next starts at beginning");
        check(restored.entries().stream().noneMatch(entry -> restored.hasLoadFailure(entry.id())), "failures reset");
        check(restored.entries().get(1).id() != restored.entries().getLast().id(), "duplicate tracks have independent rows");

        var restoredPlaylists = new LocalPlaylists(playlistPath);
        restoredPlaylists.load();
        check(restoredPlaylists.entries().equals(List.of(savedPlaylist)), "playlist identities, names and tracks round-trip");
        var pending = restored.select(restored.entries().getFirst().id());
        restored.replace(restoredPlaylists.find(id).tracks());
        check(!restored.canStart(pending), "replacing invalidates earlier selections");
        check(restored.sources().equals(savedPlaylist.tracks()), "loading copies a playlist into the queue");
        while (restored.size() > 0) restored.remove(restored.entries().getLast().id());
        check(restoredPlaylists.find(id).equals(savedPlaylist), "removing queue rows never edits the source playlist");
        restoredFile.shutdown();
        restoredPlaylists.shutdown();

        var cleared = queueFile(queuePath);
        check(cleared.load(ignored -> {}).isEmpty() && !cleared.readFailed(), "last ordered save restores cleared queue");
        cleared.shutdown();
    }

    private static void verifyCorruption(Path queuePath, Path playlistPath) throws Exception {
        var corrupt = "[{\"kind\":\"UNKNOWN\",\"value\":\"track\",\"title\":\"Bad\"}]";
        Files.writeString(queuePath, corrupt);
        var queueFile = queueFile(queuePath);
        var queue = new PlaybackQueue(queueFile::save);
        queue.restoreRows(queueFile.load(ignored -> {}));
        check(queueFile.readFailed() && queue.size() == 0, "bad queue is isolated");
        queue.append(LOCAL);
        queueFile.shutdown();
        check(Files.readString(queuePath).equals(corrupt), "queue edits preserve unreadable original");
        var playlists = new LocalPlaylists(playlistPath);
        playlists.load();
        check(playlists.entries().size() == 1 && !playlists.readFailed(), "valid playlists load with broken queue");
        playlists.shutdown();

        var raw = Files.readString(playlistPath);
        var duplicate = raw.substring(0, raw.length() - 1) + "," + raw.substring(1);
        Files.writeString(playlistPath, duplicate);
        playlists = new LocalPlaylists(playlistPath);
        playlists.load();
        check(playlists.readFailed() && playlists.entries().isEmpty(), "duplicate playlist identity detected on load");
        playlists.create("Temporary", List.of(LOCAL));
        playlists.shutdown();
        check(Files.readString(playlistPath).equals(duplicate), "playlist edits preserve unreadable original");

        Files.writeString(queuePath, "[]");
        var validQueue = queueFile(queuePath);
        check(validQueue.load(ignored -> {}).isEmpty() && !validQueue.readFailed(), "valid queue loads with broken playlists");
        var changed = new ArrayList<>(List.of(LOCAL));
        validQueue.save(changed);
        changed.clear();
        validQueue.shutdown();
        var immutable = queueFile(queuePath);
        check(immutable.load(ignored -> {}).equals(List.of(LOCAL)), "writer owns an immutable snapshot");
        immutable.shutdown();
    }

    private static MusicListFile<TrackSource> queueFile(Path path) {
        return new MusicListFile<>(path, new TypeToken<List<TrackSource>>() {});
    }

    private static void reject(Runnable action, String message) {
        try { action.run(); }
        catch (IllegalArgumentException e) { return; }
        throw new AssertionError(message);
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
