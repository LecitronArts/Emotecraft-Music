package dev.emotecraftmusic;

import java.util.LinkedHashMap;
import java.util.List;

/** Cursor is a catalog page number or a NetEase row offset, never a viewport position. */
record SongPage(List<TrackSource> rows, int next) {
    static final SongPage EMPTY = new SongPage(List.of(), -1);

    SongPage { rows = List.copyOf(rows); }

    SongPage append(SongPage page) {
        var merged = new LinkedHashMap<String, TrackSource>();
        for (var row : rows) merged.put(row.value(), row);
        int before = merged.size();
        for (var row : page.rows) merged.putIfAbsent(row.value(), row);
        // Older scripts ignore the page parameter and repeat their first response.
        return new SongPage(List.copyOf(merged.values()), merged.size() == before ? -1 : page.next);
    }
}
