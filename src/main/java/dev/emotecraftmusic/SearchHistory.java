package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Recent submitted keywords, shared by the searchable online sources. */
final class SearchHistory {
    static final int MAX_QUERY_LENGTH = 160;
    private static final int MAX_ENTRIES = 50;
    private final Path path;
    private List<String> entries = List.of();

    SearchHistory(Path path) { this.path = path.toAbsolutePath(); }

    void load() throws IOException {
        if (Files.notExists(path)) return;
        if (Files.size(path) > 64 * 1024) throw new IOException("Search history exceeds size limit");
        entries = normalize(Files.readAllLines(path), null);
    }

    List<String> matching(String input, int limit) {
        String query = key(input.strip());
        return entries.stream().filter(term -> key(term).contains(query)).limit(limit).toList();
    }

    void record(String input) throws IOException {
        save(normalize(entries, input));
    }

    void remove(String input) throws IOException {
        String term = key(input.strip());
        save(entries.stream().filter(entry -> !key(entry).equals(term)).toList());
    }

    void clear() throws IOException {
        save(List.of());
    }

    private void save(List<String> updated) throws IOException {
        if (updated.equals(entries)) return;
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "search-history-", ".tmp");
        try {
            Files.write(temp, updated);
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            entries = updated;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static List<String> normalize(List<String> existing, String newest) {
        var unique = new LinkedHashMap<String, String>();
        if (newest != null) add(unique, newest);
        for (String term : existing) {
            if (unique.size() >= MAX_ENTRIES) break;
            add(unique, term);
        }
        return List.copyOf(unique.values());
    }

    private static void add(LinkedHashMap<String, String> unique, String raw) {
        String term = raw.strip();
        if (!term.isEmpty() && term.length() <= MAX_QUERY_LENGTH && term.indexOf('\n') < 0 && term.indexOf('\r') < 0) {
            unique.putIfAbsent(key(term), term);
        }
    }

    private static String key(String term) { return term.toLowerCase(Locale.ROOT); }
}
