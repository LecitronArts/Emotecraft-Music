package dev.emotecraftmusic;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/** Persistent, bounded file-transfer history used by the transfer screen. */
final class TransferHistory {
    private static final int MAX_ENTRIES = 80;
    private static final Path FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("emotecraft-music").resolve("transfer-history.tsv");
    private static final List<Entry> ENTRIES = new ArrayList<>();
    private static boolean loaded;

    record Entry(String id, Direction direction, String name, long size, long timestamp, Path path, String status) {
        enum Direction { SENT, RECEIVED }
    }

    static synchronized List<Entry> entries() {
        load();
        return List.copyOf(ENTRIES);
    }

    static synchronized void record(Entry.Direction direction, String name, long size, Path path, String status) {
        load();
        ENTRIES.removeIf(entry -> entry.id().equals(path.toAbsolutePath().toString() + ":" + size + ":" + direction));
        ENTRIES.add(0, new Entry(path.toAbsolutePath().toString() + ":" + size + ":" + direction,
                direction, name, Math.max(0, size), Instant.now().toEpochMilli(), path, status));
        while (ENTRIES.size() > MAX_ENTRIES) ENTRIES.removeLast();
        save();
    }

    static synchronized void clear() {
        ENTRIES.clear();
        loaded = true;
        try { Files.deleteIfExists(FILE); } catch (IOException ignored) {}
    }

    private static void load() {
        if (loaded) return;
        loaded = true;
        if (!Files.isRegularFile(FILE)) return;
        try {
            for (String line : Files.readAllLines(FILE, StandardCharsets.UTF_8)) {
                String[] fields = line.split("\\t", -1);
                if (fields.length != 7) continue;
                try {
                    var direction = Entry.Direction.valueOf(fields[1]);
                    String name = decode(fields[2]);
                    Path path = Path.of(decode(fields[5]));
                    ENTRIES.add(new Entry(fields[0], direction, name, Long.parseLong(fields[3]),
                            Long.parseLong(fields[4]), path, decode(fields[6])));
                } catch (RuntimeException ignored) {}
            }
            ENTRIES.sort(Comparator.comparingLong(Entry::timestamp).reversed());
            if (ENTRIES.size() > MAX_ENTRIES) ENTRIES.subList(MAX_ENTRIES, ENTRIES.size()).clear();
        } catch (IOException ignored) {}
    }

    private static void save() {
        try {
            Files.createDirectories(FILE.getParent());
            Path temporary = Files.createTempFile(FILE.getParent(), "transfer-history-", ".tmp");
            try {
                var lines = ENTRIES.stream().map(entry -> String.join("\t", entry.id(), entry.direction().name(),
                        encode(entry.name()), Long.toString(entry.size()), Long.toString(entry.timestamp()),
                        encode(entry.path().toString()), encode(entry.status()))).toList();
                Files.write(temporary, lines, StandardCharsets.UTF_8);
                Files.move(temporary, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException ignored) {}
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private TransferHistory() {}
}
