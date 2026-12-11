package dev.emotecraftmusic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.ThreadLocalRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** In-memory playlist and navigation history, confined to the client thread. */
final class PlaybackQueue {
    private static final int HISTORY_LIMIT = 100;

    private final Consumer<List<TrackSource>> onChange;
    private final List<Entry> rows = new ArrayList<>();
    private final List<Entry> history = new ArrayList<>();
    private final Set<Long> loadFailures = new HashSet<>();
    private List<Entry> shuffleRemaining;
    private long nextId = 1;
    private long playbackRevision;
    private long playNextId;
    private int cursor = -1;
    // Boundary between played rows and the next row. It survives removal of the current row.
    private int nextIndex;

    record Entry(long id, TrackSource source, MusicPreset preset) {}

    private enum Origin { QUEUE, HISTORY }

    /** One candidate to load. Commit it only once playback has actually started. */
    static final class Selection {
        private final PlaybackQueue queue;
        private final Entry entry;
        private final Origin origin;
        private final int historyIndex;
        private final long revision;

        private Selection(PlaybackQueue queue, Entry entry, Origin origin, int historyIndex) {
            this.queue = queue;
            this.entry = entry;
            this.origin = origin;
            this.historyIndex = historyIndex;
            this.revision = queue.playbackRevision;
        }

        Entry entry() {
            return entry;
        }

        TrackSource source() {
            return entry.source();
        }
    }

    PlaybackQueue() { this(null); }

    PlaybackQueue(Consumer<List<TrackSource>> onChange) { this.onChange = onChange; }

    int size() { return rows.size(); }

    List<TrackSource> sources() { return rows.stream().map(Entry::source).toList(); }

    private void changed() {
        if (onChange != null) onChange.accept(sources());
    }

    List<Entry> entries() {
        return List.copyOf(rows);
    }

    void replace(List<TrackSource> sources) {
        restoreRows(sources);
        changed();
    }

    /** Initialize the visible list without saving or starting playback. */
    void restoreRows(List<TrackSource> sources) {
        var snapshot = List.copyOf(sources);
        rows.clear();
        loadFailures.clear();
        history.subList(cursor + 1, history.size()).clear();
        nextIndex = 0;
        playNextId = 0;
        playbackRevision++;
        resetShuffle();
        for (var source : snapshot) rows.add(newEntry(source));
    }

    void resetShuffle() { shuffleRemaining = null; }

    private void addToShuffle(Entry entry) {
        if (shuffleRemaining != null) {
            shuffleRemaining.add(ThreadLocalRandom.current().nextInt(shuffleRemaining.size() + 1), entry);
        }
    }

    Entry append(TrackSource source) {
        Entry entry = newEntry(source);
        rows.add(entry);
        addToShuffle(entry);
        changed();
        return entry;
    }

    Entry playNext(TrackSource source) {
        Entry entry = newEntry(source);
        rows.add(nextIndex, entry);
        addToShuffle(entry);
        playNextId = entry.id();
        changed();
        return entry;
    }

    boolean remove(long id) {
        int index = indexOf(id);
        if (index < 0) return false;
        var removed = rows.remove(index);
        if (shuffleRemaining != null) shuffleRemaining.remove(removed);
        if (index < nextIndex) nextIndex--;
        loadFailures.remove(id);
        if (playNextId == id) playNextId = 0;
        changed();
        return true;
    }

    /** Move a playlist row to its final, zero-based position. */
    boolean move(long id, int destinationIndex) {
        int originIndex = indexOf(id);
        if (originIndex < 0 || destinationIndex < 0 || destinationIndex >= rows.size()) return false;
        if (originIndex != destinationIndex) {
            rows.add(destinationIndex, rows.remove(originIndex));
            int active = currentListIndex();
            if (active >= 0) {
                nextIndex = active + 1;
            } else {
                if (originIndex < nextIndex) nextIndex--;
                if (destinationIndex < nextIndex) nextIndex++;
            }
            playNextId = 0;
            changed();
        }
        return true;
    }

    private Entry current() {
        return cursor < 0 ? null : history.get(cursor);
    }

    Selection select(long id) {
        int index = indexOf(id);
        return index < 0 ? null : queuedSelection(rows.get(index));
    }

    long currentListId() {
        int index = currentListIndex();
        return index < 0 ? 0 : rows.get(index).id();
    }

    private int currentListIndex() {
        Entry entry = current();
        return entry == null ? -1 : indexOf(entry.id());
    }

    /** Honor explicit Play Next, otherwise retrace forward history before following list order. */
    Selection next(PlaybackMode mode) {
        if (playNextId != 0) return select(playNextId);
        if (cursor + 1 < history.size()) return historySelection(cursor + 1);
        return nextInList(mode, Set.of());
    }

    /** Traverse the visible order, wrapping only in repeat-list mode and visiting each ID at most once. */
    Selection nextInList(PlaybackMode mode, Set<Long> attempted) {
        if (playNextId != 0 && !attempted.contains(playNextId)) return select(playNextId);
        if (mode == PlaybackMode.SHUFFLE) {
            if (shuffleRemaining == null) {
                shuffleRemaining = new ArrayList<>(rows);
                shuffleRemaining.remove(current());
                Collections.shuffle(shuffleRemaining);
            }
            for (var entry : shuffleRemaining) {
                if (!attempted.contains(entry.id())) return queuedSelection(entry);
            }
            return null;
        }
        var after = firstUnattempted(nextIndex, rows.size(), attempted);
        if (after != null || mode != PlaybackMode.LOOP_QUEUE) return after;
        return firstUnattempted(0, nextIndex, attempted);
    }

    private Selection firstUnattempted(int start, int end, Set<Long> attempted) {
        for (int i = start; i < end; i++) {
            Entry entry = rows.get(i);
            if (!attempted.contains(entry.id())) return queuedSelection(entry);
        }
        return null;
    }

    void loadFailed(Selection selection) {
        if (selection.origin == Origin.QUEUE && canStart(selection)) {
            loadFailures.add(selection.entry().id());
            if (shuffleRemaining != null) shuffleRemaining.remove(selection.entry());
            if (playNextId == selection.entry().id()) playNextId = 0;
        }
    }

    boolean hasLoadFailure(long id) { return loadFailures.contains(id); }

    Selection previous() {
        return cursor > 0 ? historySelection(cursor - 1) : null;
    }

    /** Check on the client thread immediately before starting a completed async load. */
    boolean canStart(Selection selection) {
        return selection != null && selection.queue == this && selection.revision == playbackRevision
                && (selection.origin == Origin.HISTORY || indexOf(selection.entry.id()) >= 0);
    }

    boolean started(Selection selection) {
        if (!canStart(selection)) return false;
        if (selection.origin == Origin.HISTORY) {
            cursor = selection.historyIndex;
            playbackRevision++;
        } else {
            recordStart(selection.entry);
        }
        if (shuffleRemaining != null) shuffleRemaining.remove(selection.entry);
        int index = indexOf(selection.entry.id());
        if (index >= 0) {
            nextIndex = index + 1;
            loadFailures.remove(selection.entry.id());
            playNextId = 0;
        }
        return true;
    }

    Entry started(TrackSource source) {
        return started(source, null);
    }

    Entry started(TrackSource source, MusicPreset preset) {
        Entry entry = new Entry(nextId++, Objects.requireNonNull(source), preset);
        recordStart(entry);
        return entry;
    }

    private void recordStart(Entry entry) {
        history.subList(cursor + 1, history.size()).clear();
        history.add(entry);
        if (history.size() > HISTORY_LIMIT) history.removeFirst();
        cursor = history.size() - 1;
        playbackRevision++;
    }

    private Entry newEntry(TrackSource source) {
        return new Entry(nextId++, Objects.requireNonNull(source), null);
    }

    private int indexOf(long id) {
        for (int index = 0; index < rows.size(); index++) {
            if (rows.get(index).id() == id) return index;
        }
        return -1;
    }

    private Selection queuedSelection(Entry entry) {
        return new Selection(this, entry, Origin.QUEUE, -1);
    }

    private Selection historySelection(int index) {
        return new Selection(this, history.get(index), Origin.HISTORY, index);
    }
}
