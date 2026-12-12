package dev.emotecraftmusic;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

/** Client-thread index. Unsaved images live only in memory, saved images are indexed from disk. */
final class SstvHistory {
    static final SstvHistory CLIENT = new SstvHistory();
    private static final int MAX_ENTRIES = 64;
    private static final long MAX_CACHED_BYTES = 64L * 1024 * 1024;

    record Entry(SstvTransfer.Reception reception, Path file, Instant time) {}

    private final LinkedHashMap<Long, Entry> cached = new LinkedHashMap<>();
    private final HashSet<Long> saving = new HashSet<>();
    private long cachedBytes;
    private long savedRevision;

    void remember(SstvTransfer.Reception reception) {
        if (!reception.complete() || reception.local() || cached.containsKey(reception.id())) return;
        cached.put(reception.id(), new Entry(reception, null, Instant.now()));
        cachedBytes += bytes(reception);
        while (cached.size() > MAX_ENTRIES || cachedBytes > MAX_CACHED_BYTES) {
            discard(cached.firstEntry().getKey());
        }
    }

    boolean contains(long id) { return cached.containsKey(id); }

    List<Entry> cached() { return List.copyOf(cached.reversed().values()); }
    long savedRevision() { return savedRevision; }
    boolean saving(long id) { return saving.contains(id); }

    void discard(long id) {
        var entry = cached.remove(id);
        if (entry != null) cachedBytes -= bytes(entry.reception());
    }

    void clear() {
        cached.clear();
        cachedBytes = 0;
    }

    private static long bytes(SstvTransfer.Reception reception) {
        return (long) reception.argb().length * Integer.BYTES;
    }

    static Path directory() {
        return FabricLoader.getInstance().getGameDir().resolve("emotecraft-music").resolve("sstv");
    }

    static List<Entry> saved(Path directory) throws IOException {
        var entries = new ArrayList<Entry>();
        try (var files = Files.newDirectoryStream(directory, "sstv-*.png")) {
            for (var file : files) {
                if (!Files.isRegularFile(file)) continue;
                try {
                    entries.add(new Entry(null, file, Files.getLastModifiedTime(file).toInstant()));
                } catch (NoSuchFileException ignored) {
                    // The file was removed after enumeration.
                }
            }
        } catch (NoSuchFileException ignored) {
            // The save directory is created on the first successful export.
        }
        entries.sort(Comparator.comparing(Entry::time).reversed().thenComparing(Entry::file));
        return List.copyOf(entries);
    }

    static void deleteExport(Path directory, Path file) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        String name = target.getFileName() == null ? "" : target.getFileName().toString();
        if (!directory.toAbsolutePath().normalize().equals(target.getParent())
                || !name.startsWith("sstv-") || !name.endsWith(".png")
                || Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not an SSTV export");
        }
        Files.deleteIfExists(target);
    }

    void deleteSaved(Minecraft client, Path file, Consumer<Boolean> finished) {
        Thread.ofVirtual().name("emusic-sstv-delete").start(() -> {
            boolean deleted;
            try {
                deleteExport(directory(), file);
                deleted = true;
            } catch (IOException | RuntimeException failure) {
                deleted = false;
            }
            boolean success = deleted;
            client.execute(() -> {
                if (success) savedRevision++;
                finished.accept(success);
            });
        });
    }

    boolean save(Minecraft client, SstvTransfer.Reception reception, Consumer<Boolean> finished) {
        if (!reception.complete() || !saving.add(reception.id())) return false;
        Thread.ofVirtual().name("emusic-sstv-save").start(() -> {
            boolean saved;
            try {
                SstvTransfer.saveReceived(directory(), reception);
                saved = true;
            } catch (IOException | RuntimeException failure) {
                saved = false;
            }
            boolean success = saved;
            client.execute(() -> {
                saving.remove(reception.id());
                if (success) {
                    discard(reception.id());
                    savedRevision++;
                }
                finished.accept(success);
            });
        });
        return true;
    }
}
