package dev.emotecraftmusic;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonArray;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class PlaybackHistory {
    private static final int MAX_ENTRIES = 100;
    // Up to six JSON bytes per UTF-16 code unit, plus metadata for 100 entries.
    private static final int MAX_FILE_BYTES = 5 * 1024 * 1024;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path path;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "emotecraft-music-history");
        thread.setDaemon(true);
        return thread;
    });
    private List<Entry> entries = List.of();
    private CompletableFuture<Void> lastWrite;
    private boolean closed;

    PlaybackHistory(Path path) { this.path = path.toAbsolutePath(); }

    /** Reads the existing file during initialization, before accepting any edits. */
    synchronized void load() throws IOException {
        if (closed || lastWrite != null) throw new IllegalStateException("History has already been modified or closed.");
        if (!Files.exists(path)) return;
        if (Files.size(path) > MAX_FILE_BYTES) throw new IOException("History file is too large.");
        try (var reader = Files.newBufferedReader(path)) {
            JsonArray stored = JSON.fromJson(reader, JsonArray.class);
            var loaded = new ArrayList<Entry>();
            if (stored != null) for (var row : stored) {
                if (row.isJsonNull() || TrackSource.isRetiredTrackEntry(row)) continue;
                var entry = JSON.fromJson(row, Entry.class);
                if (entry.source() != null) loaded.add(entry);
                if (loaded.size() == MAX_ENTRIES) break;
            }
            entries = List.copyOf(loaded);
        } catch (JsonParseException e) {
            throw new IOException("Invalid playback history.", e);
        }
    }

    synchronized List<Entry> entries() { return entries; }

    /** Updates the visible history now. The returned stage reports this snapshot's disk write. */
    synchronized CompletionStage<Void> record(TrackSource source) {
        if (closed) return closedStage();
        Objects.requireNonNull(source);
        var updated = new ArrayList<Entry>();
        updated.add(new Entry(source, Instant.now().toEpochMilli()));
        for (Entry entry : entries) {
            if (updated.size() == MAX_ENTRIES) break;
            if (entry.source.kind() != source.kind() || !entry.source.value().equals(source.value())) updated.add(entry);
        }
        return publish(List.copyOf(updated));
    }

    /** Clears the visible history now. The returned stage reports the empty snapshot's disk write. */
    synchronized CompletionStage<Void> clear() {
        if (closed) return closedStage();
        return publish(List.of());
    }

    // Called under the history monitor so publishing snapshots and submitting writes share one order.
    private CompletionStage<Void> publish(List<Entry> snapshot) {
        entries = snapshot;
        lastWrite = CompletableFuture.runAsync(() -> {
            try {
                save(snapshot);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, writer);
        return lastWrite.minimalCompletionStage();
    }

    private static CompletionStage<Void> closedStage() {
        return CompletableFuture.failedStage(new IllegalStateException("Playback history is closed."));
    }

    /**
     * Stops accepting edits and waits up to five seconds for the final snapshot.
     * Call from the lifecycle thread. A timeout does not cancel the queued writes.
     */
    void shutdown() throws IOException {
        CompletableFuture<Void> pending;
        synchronized (this) {
            closed = true;
            writer.shutdown();
            pending = lastWrite;
        }
        if (pending == null) return;
        try {
            pending.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while saving playback history.", e);
        } catch (TimeoutException e) {
            throw new IOException("Timed out waiting for playback history to save.", e);
        } catch (ExecutionException e) {
            throw new IOException("Could not save final playback history.", e.getCause());
        }
    }

    private void save(List<Entry> snapshot) throws IOException {
        Path directory = path.getParent();
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "history-", ".tmp");
        try {
            Files.writeString(temp, JSON.toJson(snapshot));
            if (Files.size(temp) > MAX_FILE_BYTES) throw new IOException("History file is too large.");
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException | RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }

    record Entry(TrackSource source, long playedAt) {}
}
