package dev.emotecraftmusic;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One ordered, coalescing writer for an immutable list of records. */
final class MusicListFile<T> {
    private static final Logger LOG = LoggerFactory.getLogger("Emotecraft Music");
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private final Path path;
    private final TypeToken<List<T>> type;
    private final ExecutorService writer;
    private record Write<T>(List<T> snapshot, CompletableFuture<Boolean> result) {}

    private final ArrayDeque<Write<T>> pending = new ArrayDeque<>();
    private boolean writing;
    private boolean closed;
    private boolean readFailed;
    private volatile IOException writeFailure;

    MusicListFile(Path path, TypeToken<List<T>> type) {
        this.path = path.toAbsolutePath();
        this.type = type;
        writer = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "emotecraft-music-" + path.getFileName());
            thread.setDaemon(true);
            return thread;
        });
    }

    synchronized List<T> load(Consumer<List<T>> validate) {
        try (var reader = Files.newBufferedReader(path)) {
            List<T> snapshot = List.copyOf(JSON.fromJson(reader, type));
            validate.accept(snapshot);
            return snapshot;
        } catch (NoSuchFileException e) {
            if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
            readFailed = true;
            LOG.warn("Could not open {}", path, e);
        } catch (IOException | RuntimeException e) {
            readFailed = true;
            LOG.warn("Could not read {}", path, e);
        }
        return List.of();
    }

    // Read failure protection stays in effect for this session, even if the lists are edited in memory.
    boolean readFailed() { return readFailed; }
    boolean writeFailed() { return writeFailure != null; }

    void save(List<T> snapshot) { save(snapshot, null); }

    synchronized void save(List<T> snapshot, CompletableFuture<Boolean> result) {
        if (closed || readFailed) {
            if (result != null) result.complete(false);
            return;
        }
        // Keep the exact snapshot when a caller is waiting for its write result.
        if (!pending.isEmpty() && pending.getLast().result() == null) pending.removeLast();
        pending.addLast(new Write<>(List.copyOf(snapshot), result));
        if (!writing) {
            writing = true;
            writer.execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            Write<T> request;
            synchronized (this) {
                request = pending.pollFirst();
                if (request == null) {
                    writing = false;
                    return;
                }
            }
            boolean saved = false;
            try {
                write(request.snapshot());
                saved = true;
                writeFailure = null;
            } catch (IOException | RuntimeException e) {
                writeFailure = new IOException("Could not save " + path, e);
                LOG.warn("Could not save {}", path, e);
            }
            if (request.result() != null) request.result().complete(saved);
        }
    }

    private void write(List<T> snapshot) throws IOException {
        Path directory = path.getParent();
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, path.getFileName() + "-", ".tmp");
        try {
            try (var output = Files.newBufferedWriter(temporary)) {
                JSON.toJson(snapshot, type.getType(), output);
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void shutdown() throws IOException {
        synchronized (this) {
            closed = true;
            writer.shutdown();
        }
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IOException("Timed out saving " + path);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while saving " + path, e);
        }
        if (writeFailure != null) throw writeFailure;
    }
}
