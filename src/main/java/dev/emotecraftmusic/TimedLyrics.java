package dev.emotecraftmusic;

import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** A sorted playback timeline. Empty timed rows clear the active lyric during instrumental breaks. */
record TimedLyrics(List<Line> lines) {
    private static final Pattern TIME = Pattern.compile("\\G\\[(\\d{1,3}):([0-5]\\d)(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\s*\\[offset:([+-]?\\d{1,7})]\\s*$");

    static TimedLyrics parse(String lrc) {
        return parse(lrc, "");
    }

    static TimedLyrics parse(String lrc, String translatedLrc) {
        var originals = parseRows(lrc);
        if (originals.values().stream().noneMatch(text -> !text.isEmpty())) return new TimedLyrics(List.of());
        var translations = parseRows(translatedLrc);
        translations.values().removeIf(String::isEmpty);
        // Reserve exact matches first so a nearby line never steals another line's translation.
        var matched = new TreeMap<Long, String>();
        originals.forEach((time, text) -> {
            if (!text.isEmpty() && translations.containsKey(time)) matched.put(time, translations.remove(time));
        });
        originals.forEach((time, text) -> {
            if (text.isEmpty() || matched.containsKey(time)) return;
            var before = translations.floorEntry(time);
            var after = translations.ceilingEntry(time);
            var nearest = before == null ? after : after == null || time - before.getKey() <= after.getKey() - time ? before : after;
            if (nearest != null && Math.abs(nearest.getKey() - time) <= 300) {
                matched.put(time, translations.remove(nearest.getKey()));
            }
        });
        return new TimedLyrics(originals.entrySet().stream().map(entry -> {
            String text = entry.getValue();
            String translation = matched.getOrDefault(entry.getKey(), "");
            return new Line(entry.getKey(), text, text.equals(translation) ? "" : translation);
        }).toList());
    }

    private static TreeMap<Long, String> parseRows(String lrc) {
        var offsetTag = OFFSET.matcher(lrc);
        int offset = offsetTag.find() ? Integer.parseInt(offsetTag.group(1)) : 0;
        var sorted = new TreeMap<Long, String>();
        lrc.lines().limit(1200).forEach(row -> {
            var tags = TIME.matcher(row.stripLeading());
            var times = new java.util.ArrayList<Long>();
            int end = 0;
            while (times.size() < 32 && tags.find()) {
                String fraction = tags.group(3);
                int millis = fraction == null ? 0 : Integer.parseInt((fraction + "00").substring(0, 3));
                times.add(Math.max(0, ((Long.parseLong(tags.group(1)) * 60 + Integer.parseInt(tags.group(2))) * 1000)
                        + millis + offset));
                end = tags.end();
            }
            String text = row.stripLeading().substring(end).replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
            if (text.codePointCount(0, text.length()) > 300) text = text.substring(0, text.offsetByCodePoints(0, 300));
            for (long time : times) sorted.merge(time, text, (first, next) -> first.isEmpty() ? next : first);
        });
        return sorted;
    }

    int indexAt(long millis) {
        int low = 0, high = lines.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (lines.get(mid).millis <= millis) low = mid + 1;
            else high = mid;
        }
        return low - 1;
    }

    record Line(long millis, String text, String translation) {}
}
