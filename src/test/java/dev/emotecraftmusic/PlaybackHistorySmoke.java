package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Exercises the history writer against real files without launching Minecraft. */
public final class PlaybackHistorySmoke {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("emotecraft-history-test-");
        Path path = dir.resolve("history.json");
        try {
            verifyCompatibilityAndOrdering(path);
            verifyLargeSnapshot(path);
            verifyFailureAndRecovery(path);
            verifyFailedFinalWrite(path);
            System.out.println("PlaybackHistorySmoke passed");
        } finally {
            Files.deleteIfExists(path);
            Files.delete(dir);
        }
    }

    private static void verifyCompatibilityAndOrdering(Path path) throws Exception {
        Files.writeString(path, """
                [null, {"playedAt":12},
                 {"source":{"kind":"NETEASE","value":"42","title":"Retired Track"},"playedAt":99},
                 {"source":{"kind":"LIBRARY","value":"old","title":"Old Song"},"playedAt":42}]
                """);
        var history = new PlaybackHistory(path);
        var a = TrackSource.library("a");
        var b = TrackSource.library("b");
        var updatedB = new TrackSource(TrackSource.Kind.LIBRARY, "b", "Renamed");
        try {
            history.load();
            require(history.entries().equals(List.of(new PlaybackHistory.Entry(
                    new TrackSource(TrackSource.Kind.LIBRARY, "old", "Old Song"), 42))), "legacy JSON");
            CompletionStage<Void> first = history.record(a);
            List<PlaybackHistory.Entry> beforeClear = history.entries();
            require(beforeClear.getFirst().source().equals(a), "record visible immediately");
            CompletionStage<Void> clear = history.clear();
            require(history.entries().isEmpty(), "clear visible immediately");
            require(beforeClear.size() == 2, "old read snapshot stays stable");
            CompletionStage<Void> next = history.record(b);
            CompletionStage<Void> rename = history.record(updatedB);
            history.shutdown();
            for (var result : List.of(first, clear, next, rename)) await(result);
            require(history.entries().size() == 1, "deduplicated by kind and value");
            require(read(path).equals(history.entries()), "queued writes drain in order on shutdown");
            require(read(path).getFirst().source().equals(updatedB), "newer record survives prior clear");
            expectFailure(history.record(a), IllegalStateException.class);
            expectFailure(history.clear(), IllegalStateException.class);
            require(history.entries().equals(read(path)), "closed edits do not change either snapshot");
        } finally {
            history.shutdown();
        }
        var clearLast = new PlaybackHistory(path);
        try {
            clearLast.load();
            clearLast.record(a);
            clearLast.clear();
        } finally {
            clearLast.shutdown();
        }
        require(Files.readString(path).strip().equals("[]"), "final clear persists an empty JSON array");
    }

    private static void verifyLargeSnapshot(Path path) throws Exception {
        String valuePrefix = "&".repeat(8189);
        var legacy = new StringBuilder("[");
        for (int i = 100; i < 200; i++) {
            if (i > 100) legacy.append(',');
            legacy.append("{\"source\":{\"kind\":\"URL\",\"value\":\"").append(valuePrefix).append(i)
                    .append("\",\"title\":\"Song\"},\"playedAt\":42}");
        }
        Files.writeString(path, legacy.append(']'));
        var history = new PlaybackHistory(path);
        try {
            history.load();
            await(history.record(TrackSource.library("newest")));
            require(history.entries().size() == 100, "history size remains capped");
            require(Files.size(path) > 2 * 1024 * 1024, "exercises the expanded limit for escaped JSON");
            require(read(path).equals(history.entries()), "maximum-length sources can round trip");
        } finally {
            history.shutdown();
        }
    }

    private static void verifyFailureAndRecovery(Path path) throws Exception {
        Files.delete(path);
        Files.createDirectory(path); // A directory at the target path forces the atomic move to fail.
        var history = new PlaybackHistory(path);
        try {
            var first = TrackSource.library("before-failure");
            expectFailure(history.record(first), IOException.class);
            require(history.entries().getFirst().source().equals(first), "failure preserves in-memory entries");
            require(Files.isDirectory(path), "failed replacement leaves the target intact");
            try (var files = Files.list(path.getParent())) {
                require(files.toList().equals(List.of(path)), "failed replacement removes its temporary file");
            }
            expectFailure(history.clear(), IOException.class);
            require(history.entries().isEmpty(), "failed clear still clears in-memory entries");
            Files.delete(path);
            await(history.record(TrackSource.library("recovered")));
            require(history.entries().size() == 1 && read(path).equals(history.entries()),
                    "next successful snapshot persists the clear and subsequent record");
        } finally {
            history.shutdown();
        }
    }

    private static void verifyFailedFinalWrite(Path path) throws Exception {
        Files.delete(path);
        Files.createDirectory(path);
        var history = new PlaybackHistory(path);
        expectFailure(history.clear(), IOException.class);
        try {
            history.shutdown();
            throw new AssertionError("shutdown must report the final write failure");
        } catch (IOException e) {
            require(e.getCause() instanceof IOException, "shutdown preserves the write failure");
        }
    }

    private static List<PlaybackHistory.Entry> read(Path path) throws IOException {
        var reader = new PlaybackHistory(path);
        try {
            reader.load();
            return reader.entries();
        } finally {
            reader.shutdown();
        }
    }

    private static void await(CompletionStage<Void> result) throws Exception {
        result.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void expectFailure(CompletionStage<Void> result, Class<? extends Throwable> type) throws Exception {
        try {
            await(result);
            throw new AssertionError("expected " + type.getSimpleName());
        } catch (ExecutionException e) {
            require(type.isInstance(e.getCause()), "unexpected cause " + e.getCause());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
