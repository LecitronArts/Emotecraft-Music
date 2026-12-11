package dev.emotecraftmusic;

import java.util.List;
import java.util.Set;

public final class PlaybackQueueSmoke {
    public static void main(String[] args) {
        retainedAfterPlay();
        loopAndSkip();
        editsKeepPosition();
        historyNavigation();
        presetHistoryNavigation();
        replacementAndShuffle();
        for (var mode : PlaybackMode.values()) require(PlaybackMode.fromKey(mode.key()) == mode, "mode key round-trips");
        require(PlaybackMode.fromKey(null) == PlaybackMode.SEQUENTIAL, "unset mode defaults to sequential");
        require(PlaybackMode.fromKey("invalid") == PlaybackMode.SEQUENTIAL, "unknown mode defaults to sequential");
        require(PlaybackMode.SEQUENTIAL.next().next().next().next() == PlaybackMode.SEQUENTIAL, "mode button cycles");
        System.out.println("PASS playback list: retained rows, sequential end, repeat wrap, failures, live edits and history");
    }

    private static void retainedAfterPlay() {
        var queue = new PlaybackQueue();
        var first = queue.append(TrackSource.demo());
        var second = queue.append(TrackSource.library("second"));
        var both = List.of(first, second);
        require(queue.started(queue.select(first.id())), "start first row");
        require(queue.entries().equals(both), "playing a song must not remove or move it");
        require(queue.currentListId() == first.id(), "highlight the current playlist row");
        var next = queue.nextInList(PlaybackMode.SEQUENTIAL, Set.of());
        require(next.entry().equals(second) && queue.started(next), "start second row");
        require(queue.nextInList(PlaybackMode.SEQUENTIAL, Set.of()) == null, "sequential stops at the tail");
        require(queue.entries().equals(both), "all rows survive sequential playback");
        require(queue.nextInList(PlaybackMode.LOOP_QUEUE, Set.of()).entry().equals(first), "switching mode wraps from the same cursor");
        require(queue.started(queue.select(first.id())), "finished list can be replayed by selecting a song");
    }

    private static void loopAndSkip() {
        var queue = new PlaybackQueue();
        var missing = queue.append(TrackSource.library("missing"));
        var playable = queue.append(TrackSource.demo());
        var both = List.of(missing, playable);
        var failed = queue.nextInList(PlaybackMode.LOOP_QUEUE, Set.of());
        queue.loadFailed(failed);
        var attempted = Set.of(missing.id());
        var next = queue.nextInList(PlaybackMode.LOOP_QUEUE, attempted);
        require(next.entry().equals(playable) && queue.started(next), "failed head is bypassed");
        require(queue.hasLoadFailure(missing.id()), "failed row remains marked");
        var wrapped = queue.nextInList(PlaybackMode.LOOP_QUEUE, attempted);
        require(wrapped.entry().equals(playable) && queue.started(wrapped), "only playable row repeats");
        require(queue.entries().equals(both), "list loop must not reorder rows");
        require(!queue.canStart(wrapped), "committed selection is stale even though the row remains");
        require(queue.nextInList(PlaybackMode.LOOP_QUEUE, Set.of(missing.id(), playable.id())) == null, "exhausted attempts stop");
        require(queue.started(queue.select(missing.id())) && !queue.hasLoadFailure(missing.id()), "successful retry clears failure");
    }

    private static void editsKeepPosition() {
        var queue = new PlaybackQueue();
        var a = queue.append(TrackSource.demo());
        var b = queue.append(TrackSource.demo());
        var c = queue.append(TrackSource.demo());
        require(queue.started(queue.select(b.id())), "start the second of three duplicate tracks by ID");
        require(queue.move(a.id(), 2), "move duplicate independently");
        require(queue.next(PlaybackMode.SEQUENTIAL).entry().equals(c), "reorder uses current row identity, not old index");
        var inserted = queue.playNext(TrackSource.demo());
        require(queue.entries().equals(List.of(b, inserted, c, a)), "play next inserts immediately after current without moving it");
        require(queue.next(PlaybackMode.SEQUENTIAL).entry().equals(inserted), "manual next honors the insertion");
        require(queue.remove(b.id()), "remove currently playing row");
        require(queue.currentListId() == 0 && queue.nextInList(PlaybackMode.SEQUENTIAL, Set.of()).entry().equals(inserted), "removing current preserves its successor");
        var inFlight = queue.select(inserted.id());
        require(queue.remove(inserted.id()) && !queue.canStart(inFlight), "removal invalidates an in-flight selection");
        require(queue.next(PlaybackMode.SEQUENTIAL).entry().equals(c), "removing an upcoming row skips to its successor");
    }

    private static void historyNavigation() {
        var queue = new PlaybackQueue();
        var a = queue.append(TrackSource.demo());
        var b = queue.append(TrackSource.demo());
        require(queue.started(queue.select(a.id())) && queue.started(queue.select(b.id())), "start both rows");
        require(queue.started(queue.previous()) && queue.currentListId() == a.id(), "previous restores playlist position by ID");
        require(queue.nextInList(PlaybackMode.SEQUENTIAL, Set.of()).entry().equals(b), "natural continuation follows playlist after going back");
        require(queue.started(queue.next(PlaybackMode.SEQUENTIAL)) && queue.currentListId() == b.id(), "manual next retraces history");
        queue.started(TrackSource.demo());
        require(queue.currentListId() == 0 && queue.nextInList(PlaybackMode.SEQUENTIAL, Set.of()) == null, "direct play is not a list row and keeps list progress");
        require(queue.entries().equals(List.of(a, b)), "history navigation does not edit the playlist");
    }

    private static void replacementAndShuffle() {
        var queue = new PlaybackQueue();
        var original = queue.append(TrackSource.demo());
        require(queue.started(queue.select(original.id())), "play original");
        var stale = queue.select(original.id());
        queue.replace(List.of(TrackSource.demo(), TrackSource.demo(), TrackSource.library("third")));
        require(!queue.canStart(stale) && queue.currentListId() == 0, "replacement invalidates old queue IDs");
        var first = queue.nextInList(PlaybackMode.SHUFFLE, Set.of());
        require(queue.nextInList(PlaybackMode.SHUFFLE, Set.of()).entry().equals(first.entry()), "shuffle preview stays stable");
        var priority = queue.playNext(TrackSource.library("priority"));
        var visible = queue.entries();
        var candidate = queue.nextInList(PlaybackMode.SHUFFLE, Set.of());
        require(candidate.entry().equals(priority), "automatic shuffle honors Play Next");
        queue.loadFailed(candidate);
        var seen = new java.util.HashSet<Long>();
        while ((candidate = queue.nextInList(PlaybackMode.SHUFFLE, Set.of())) != null) {
            require(candidate.entry().id() != priority.id() && seen.add(candidate.entry().id()), "shuffle skips failures and does not repeat entries");
            require(queue.started(candidate), "shuffled entry starts");
        }
        require(seen.size() == 3 && queue.entries().equals(visible), "duplicate tracks play by ID without reordering rows");
        for (int i = 0; i < 3; i++) require(queue.started(queue.previous()), "replacement keeps back history");
        require(queue.currentListId() == 0, "old history is not a row in the new queue");
    }

    private static void presetHistoryNavigation() {
        var queue = new PlaybackQueue();
        var source = TrackSource.demo();
        var action = java.util.UUID.randomUUID();
        var preset = new MusicPreset(java.util.UUID.randomUUID(), "Preset", source, action, 500, 700, -3);
        var plain = queue.started(source);
        var bound = queue.started(source, preset);
        queue.started(TrackSource.library("other"));

        var previous = queue.previous();
        require(previous.entry().equals(bound) && preset.equals(previous.entry().preset()),
                "previous restores the preset snapshot for the actual playback");
        require(queue.started(previous), "replay preset through history");
        var beforePreset = queue.previous();
        require(beforePreset.entry().equals(plain) && beforePreset.entry().preset() == null,
                "the same source can also be replayed without binding");
        require(queue.started(beforePreset), "replay unbound entry through history");
        var forward = queue.next(PlaybackMode.SEQUENTIAL);
        require(preset.equals(forward.entry().preset()), "forward history preserves the preset too");
        require(queue.entries().isEmpty(), "presets do not enter the visible playlist");
    }

    private static void require(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
    }
}
