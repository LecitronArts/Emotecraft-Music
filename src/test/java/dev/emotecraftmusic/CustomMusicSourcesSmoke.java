package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Deterministic offline smoke for LX custom sources. No network target receives traffic. */
public final class CustomMusicSourcesSmoke {
    private static final String INIT = """
            lx.send(lx.EVENT_NAMES.inited, {
                sources: { wy: { name: 'Test', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } }
            });
            """;
    private static final String TRACK_URL = "https://1.1.1.1/test.mp3"; // Numeric public IP; resolve() does not download.

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lx smoke-");
        try {
            if (System.getProperty("emusic.test.bundledNodePath") != null) checkBundledNode(root);
            checkImportWithoutCommonPool(root);
            checkSources(root);
            checkGuestTimers(root);
            checkTimersDuringRequests(root);
            checkSearchRowIsolation(root);
            LxCatalogSmoke.run();
            checkPlaybackFallback(root);
            CustomMusicPlaylistSmoke.run(root.resolve("playlists"));
            if (args.length == 1 && (args[0].startsWith("https://") || args[0].startsWith("http://"))) {
                var registry = new CustomMusicSources(root.resolve("online"));
                var imported = registry.importScript(args[0]);
                check(!imported.initialized() && registry.activeId() == null && registry.list().equals(List.of(imported)),
                        "online script imported without executing it");
                expectIo(() -> registry.importScript(args[0]));
                check(registry.list().size() == 1, "online duplicate rejected");
                System.out.println("Online script download, pending registry entry and duplicate detection passed");
            } else if (args.length == 1) {
                var registry = new CustomMusicSources(root.resolve("sources"));
                var source = registry.importScript(Path.of(args[0]));
                registry.setActive(source.id());
                var reopened = new CustomMusicSources(root.resolve("sources"));
                check(reopened.list().getFirst().initialized() && source.id().equals(reopened.activeId()),
                        "test script import and active selection survive reload");
                System.out.printf("External script: %d platform(s); script search=%s, host search=%s%n",
                        reopened.platforms().size(), reopened.list().getFirst().searchable(), reopened.list().getFirst().catalogSearch());
                String liveQuery = System.getenv("EMUSIC_QA_LIVE_QUERY");
                if (liveQuery != null && !liveQuery.isBlank()) {
                    var found = reopened.search(liveQuery, source.id());
                    check(!found.isEmpty(), "live catalog returned search results for the installed script");
                    var platforms = new java.util.TreeSet<String>();
                    for (var track : found) {
                        var payload = CustomMusicSources.object(CustomMusicSources.parse(track.value()));
                        check(source.id().equals(payload.get("scriptId").getAsString()), "result bound to active source");
                        platforms.add(payload.get("platform").getAsString());
                    }
                    System.out.printf("Live catalog: %d tracks on %s%n", found.size(), platforms);
                    if (Boolean.parseBoolean(System.getenv("EMUSIC_QA_LIVE_PLAYBACK"))) {
                        var audio = new AudioSources(new MusicTracks(root));
                        for (var track : found) {
                            var payload = CustomMusicSources.object(CustomMusicSources.parse(track.value()));
                            var music = payload.getAsJsonObject("musicInfo");
                            if (!liveQuery.equalsIgnoreCase(CustomMusicSources.string(music.get("name")))) continue;
                            String platform = payload.get("platform").getAsString();
                            try {
                                var url = reopened.resolve(track.value());
                                boolean missing = (java.util.Objects.toString(url.getRawQuery(), "") + "&" + url.getRawPath())
                                        .matches(".*[=/](?:undefined|null)(?:[&/]|$).*");
                                System.out.printf("Live resolve %s: empty URL field=%s%n", platform, missing);
                                audio.load(track);
                                System.out.printf("Live playback %s: downloaded and transcoded%n", platform);
                            } catch (IOException e) {
                                System.out.printf("Live playback %s: %s%n", platform, e instanceof HttpBytes.Status status
                                        ? "HTTP " + status.code : e instanceof MusicText.Failure ? e.getMessage() : e.getClass().getSimpleName());
                            }
                        }
                    }

                }
            }
            System.out.println("Custom music sources smoke passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void checkPlaybackFallback(Path root) throws Exception {
        var registry = new CustomMusicSources(root.resolve("fallback"));
        var source = registry.importScript(source(root, "fallback", """
                lx.on('request', ({source, info}) => {
                    if (info.type !== (source === 'kg' ? '320k' : '128k')) throw new Error('unexpected quality');
                    if (source === 'kg' && info.musicInfo._types['320k'].hash !== 'hq') throw new Error('missing hash');
                    return 'https://1.1.1.1/' + source + '/' + info.musicInfo.songmid;
                });
                const platforms = Object.fromEntries(['kg','tx'].map(key => [key,
                    {name: key, type: 'music', actions: ['musicUrl'], qualitys: ['128k','320k']} ]));
                lx.send(lx.EVENT_NAMES.inited, {sources: platforms});
                """));
        registry.setActive(source.id());
        var track = registry.importTrack("kg", """
                {"name":"aLIEz", "singer":"Artist A、Artist B", "interval":"04:28",
                 "meta":{"songId":42,"isrc":"USABC2400001","_qualitys":{"320k":{"hash":"hq"}}}}
                """, "aLIEz");
        var qq = CustomMusicSources.parse("""
                {"name":"ALIEZ", "singer":"Artist B / Artist A", "interval":"04:30",
                 "meta":{"songId":"qq","isrc":"us-abc-24-00001","_qualitys":{"128k":{}}}}
                """).getAsJsonObject();
        var wrong = qq.deepCopy();
        wrong.addProperty("interval", "04:03");
        var differentRecording = qq.deepCopy();
        differentRecording.getAsJsonObject("meta").addProperty("isrc", "USABC2400002");
        var unknownRecording = qq.deepCopy();
        unknownRecording.getAsJsonObject("meta").remove("isrc");
        var conflictingRecording = qq.deepCopy();
        conflictingRecording.addProperty("ISRC", "USABC2400002");
        differentRecording.getAsJsonObject("meta").addProperty("songId", "different");
        unknownRecording.getAsJsonObject("meta").addProperty("songId", "unknown");
        conflictingRecording.getAsJsonObject("meta").addProperty("songId", "conflict");
        wrong.getAsJsonObject("meta").addProperty("songId", "wrong-duration");
        var unavailable = qq.deepCopy();
        unavailable.getAsJsonObject("meta").addProperty("songId", "unavailable");
        var attempted = new java.util.ArrayList<String>();
        var result = registry.play(track.value(), uri -> {
            attempted.add(uri.getPath());
            if (!uri.getPath().equals("/tx/qq")) throw new HttpBytes.Status(404);
            return uri;
        }, (platforms, query) -> {
            check(platforms.equals(java.util.Set.of("tx")), "alternate belongs to the original script");
            return List.of(new LxCatalog.Song("tx", wrong, "different duration"),
                    new LxCatalog.Song("tx", differentRecording, "different recording"),
                    new LxCatalog.Song("tx", unknownRecording, "unconfirmed recording"),
                    new LxCatalog.Song("tx", conflictingRecording, "conflicting recording IDs"),
                    new LxCatalog.Song("tx", unavailable, "unavailable"),
                    new LxCatalog.Song("tx", unavailable.deepCopy(), "duplicate"),
                    new LxCatalog.Song("tx", qq, "same"));
        });
        check(result.getPath().equals("/tx/qq") && attempted.equals(List.of("/kg/42", "/tx/unavailable", "/tx/qq")),
                "retry distinct matching candidates even on the same platform");
        check(!LxCatalog.sameRecording(qq, wrong), "different recording length rejected");
        var noIdentifier = registry.importTrack("tx", unknownRecording.toString(), "aLIEz");
        try {
            registry.play(noIdentifier.value(), uri -> { throw new HttpBytes.Status(404); },
                    (platforms, query) -> { throw new AssertionError("unidentified recording must not trigger fallback search"); });
            throw new AssertionError("missing original playback error");
        } catch (HttpBytes.Status e) { check(e.code == 404, "original failure preserved without fallback"); }
        try {
            registry.play(track.value(), uri -> { throw new HttpBytes.Status(429); },
                    (platforms, query) -> { throw new AssertionError("must respect rate limit"); });
            throw new AssertionError("missing rate limit");
        } catch (HttpBytes.Status e) { check(e.code == 429, "original rate limit surfaced"); }
    }

    private static void checkImportWithoutCommonPool(Path root) throws Exception {
        // A game or another mod can occupy every common-pool worker. LX import must still finish.
        var pool = ForkJoinPool.commonPool();
        var occupied = new CountDownLatch(pool.getParallelism());
        var release = new CountDownLatch(1);
        var registry = new CustomMusicSources(root.resolve("common-pool-regression"));
        Path script = source(root, "common-pool-regression",
                "lx.on('request', () => '" + TRACK_URL + "');\n" + INIT);
        var importTask = new FutureTask<>(() -> registry.importScript(script));
        Thread importer = null;
        try {
            for (int i = 0; i < pool.getParallelism(); i++) pool.execute(() -> {
                occupied.countDown();
                try { release.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            check(occupied.await(5, TimeUnit.SECONDS), "common pool saturated");
            importer = Thread.startVirtualThread(importTask);
            var imported = importTask.get(5, TimeUnit.SECONDS);
            check(registry.list().equals(List.of(imported)), "import persisted before common pool was released");
        } catch (TimeoutException e) {
            throw new AssertionError("LX import never completed while the common pool was occupied", e);
        } finally {
            release.countDown();
            if (importer != null) {
                if (!importTask.isDone()) importTask.cancel(true);
                check(importer.join(java.time.Duration.ofSeconds(5)), "import worker stopped");
            }
        }
    }

    private static void checkGuestTimers(Path root) throws Exception {
        var registry = new CustomMusicSources(root.resolve("timers"));
        var file = source(root, "timer-source", """
                const cancelled = setTimeout(() => { throw new Error('cancelled callback ran'); }, 0);
                clearInterval(cancelled);
                const timer = setInterval((quality) => {
                    clearInterval(timer);
                    lx.send('inited', { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: [quality] } } });
                }, 5, '320k');
                lx.on('request', () => new Promise(resolve => setTimeout(resolve, 5, 'https://1.1.1.1/test.mp3')));
                """);
        registry.setActive(registry.importScript(file).id());
        check(registry.platforms().equals(List.of("wy")), "delayed initialization via an interval");
        check(registry.resolve(registry.importTrack("wy", "{}", null).value()).toString().equals(TRACK_URL),
                "delayed resolver via a timeout");
    }

    private static void checkTimersDuringRequests(Path root) throws Exception {
        var node = new BundledExecutable(root.resolve("runtime"), "node", "node-v[0-9]+\\.[0-9]+\\.[0-9]+-win-x64\\.exe");
        var data = new com.google.gson.JsonObject();
        var action = new LxScriptRuntime.Action("request", data);
        var cancelled = new CountDownLatch(1);
        var outcome = LxScriptRuntime.execute(node, """
                lx.on('request', () => new Promise((resolve, reject) => {
                    const cancel = lx.request('https://example.invalid/slow', () => reject(Error('cancelled callback ran')));
                    setTimeout(() => {
                        cancel();
                        lx.request('https://example.invalid/backup', (err, response, body) => {
                            if (err) reject(err);
                            else resolve(body);
                        });
                    }, 250);
                }));
                """ + INIT, data, action, (url, options, deadline) -> {
                    if (url.endsWith("/slow")) {
                        try { Thread.sleep(5_000); }
                        catch (InterruptedException e) { cancelled.countDown(); throw e; }
                        throw new IOException("slow request was not cancelled");
                    }
                    check(url.endsWith("/backup"), "timer issued the backup request");
                    var response = new com.google.gson.JsonObject();
                    response.addProperty("body", "backup-won");
                    return response;
                });
        check("backup-won".equals(outcome.getAsString()), "timer ran during a pending host request");
        check(cancelled.await(2, TimeUnit.SECONDS), "abort interrupted the broker request");

        var stopped = new CountDownLatch(1);
        outcome = LxScriptRuntime.execute(node, """
                lx.on('request', () => new Promise(resolve => {
                    lx.request('https://example.invalid/slow', () => resolve('http-won'));
                    setTimeout(resolve, 250, 'timer-won');
                }));
                """ + INIT, data, action, (url, options, deadline) -> {
                    try { Thread.sleep(5_000); }
                    catch (InterruptedException e) { stopped.countDown(); throw e; }
                    throw new IOException("request should have stopped when the worker returned");
                });
        check("timer-won".equals(outcome.getAsString()), "worker can return before the HTTP reply");
        check(stopped.await(2, TimeUnit.SECONDS), "return cancelled remaining broker work");
    }

    private static void checkSearchRowIsolation(Path root) throws Exception {
        var registry = new CustomMusicSources(root.resolve("search-isolation"));
        var source = registry.importScript(source(root, "mixed-search", """
                lx.on('request', () => 'https://1.1.1.1/test.mp3');
                const oversized = {platform: 'wy', musicInfo: {name: 'Oversized', description: 'x'.repeat(8192)}};
                lx.on('search', ({query}) => {
                    if (query === 'empty') return [];
                    if (query === 'invalid') return [oversized];
                    if (query === 'over-limit') return Array(31).fill(oversized);
                    if (query === 'not-array') return {tracks: []};
                    const deep = {platform: 'wy', musicInfo: {name: 'Too deep'}};
                    let node = deep.musicInfo;
                    for (let i = 0; i < 40; i++) node = node.child = {};
                    return [oversized, {platform: 'unknown', musicInfo: {}}, null, deep,
                        {platform: 'wy', musicInfo: {name: 'Playable'}}];
                });
                """ + INIT));
        registry.setActive(source.id());
        check(registry.search("mixed").stream().map(TrackSource::title).toList().equals(List.of("Playable")),
                "bad or oversized rows do not hide playable search results");
        check(registry.search("empty").isEmpty(), "empty result is valid");
        expectIo(() -> registry.search("invalid"));
        expectIo(() -> registry.search("over-limit"));
        expectIo(() -> registry.search("not-array"));
    }

    private static void checkBundledNode(Path root) throws Exception {
        check(System.getProperty("emusic.test.bundledNodePath").equals(System.getenv("PATH")),
                "release smoke must not inherit a system PATH");
        Path directory = root.resolve("bundled-node-sources");
        Path runtime = root.resolve("runtime");
        var registry = new CustomMusicSources(directory);
        var imported = registry.importScript(source(root, "bundled-node",
                "lx.on('request', () => '" + TRACK_URL + "');\n" + INIT));
        check(!Files.exists(runtime), "import alone does not extract Node.js");
        registry.setActive(imported.id());
        Path executable;
        try (var paths = Files.list(runtime)) {
            executable = paths.filter(path -> path.getFileName().toString().endsWith("-win-x64.exe"))
                    .findFirst().orElseThrow();
        }
        long expectedSize = Files.size(executable);
        // Seed a separate broken cache instead of modifying a recently executed Windows image.
        Path repairRoot = Files.createDirectory(root.resolve("repair"));
        Path repairDirectory = Files.createDirectory(repairRoot.resolve("sources"));
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) Files.copy(file, repairDirectory.resolve(file.getFileName()));
        }
        Path corrupt = Files.createDirectory(repairRoot.resolve("runtime")).resolve(executable.getFileName());
        Files.writeString(corrupt, "corrupt cache");
        var reopened = new CustomMusicSources(repairDirectory);
        var track = reopened.importTrack("wy", "{}", null);
        check(reopened.resolve(track.value()).toString().equals(TRACK_URL), "bundled Node resolves a track after cache repair");
        check(Files.size(corrupt) == expectedSize, "bundled Node cache repaired");
        System.out.println("Release JAR: lazy Node.js extraction and cache repair passed without system PATH");
    }

    private static void checkSources(Path root) throws Exception {
        Path directory = root.resolve("library");
        var registry = new CustomMusicSources(directory);
        check(registry.list().isEmpty() && registry.activeId() == null, "no load hook needed");
        Path file = source(root, "demo", """
                /**
                 * @name Demo Music
                 * @description Resolve and search a fixed track
                 */
                const { EVENT_NAMES, on, send } = lx;
                on(EVENT_NAMES.request, ({source, action, info}) => {
                    if (source !== 'wy' || action !== 'musicUrl' || info.type !== '320k' || info.musicInfo.songmid !== '42'
                            || info.musicInfo.meta[0].enabled !== true) throw new Error('bad action');
                    return Promise.resolve('%s');
                });
                on(EVENT_NAMES.search, ({query}) => Promise.resolve(query === 'simple' ? [
                    {platform: 'wy', title: 'Test Track', musicInfo: {songmid: '42', meta: [{enabled: true}]}}
                ] : []));
                """.formatted(TRACK_URL) + INIT);
        var imported = registry.importScript(file);
        check(!imported.initialized() && imported.name().equals("Demo Music") && !imported.description().isBlank(), "metadata");
        expectIo(() -> registry.importScript(file));
        check(registry.list().equals(List.of(imported)), "duplicate rejected and pending entry survives reload");
        check(registry.activeId() == null, "import does not activate");
        registry.setActive(imported.id());
        var loaded = new CustomMusicSources(directory);
        check(loaded.list().getFirst().searchable(), "activation persists runtime capabilities");
        check(imported.id().equals(loaded.activeId()) && loaded.platforms().equals(List.of("wy")), "persisted active/capability");
        var track = loaded.search(" simple ").getFirst();
        check(track.kind() == TrackSource.Kind.SOURCE && track.title().equals("Test Track"), "search payload");
        var basic = loaded.importScript(source(root, "basic", "lx.on('request', () => '" + TRACK_URL + "');\n" + INIT));
        check(!basic.searchable(), "LX-compatible resolution-only source");
        loaded.setActive(basic.id());
        expectIo(() -> loaded.search("simple"));
        check(loaded.resolve(track.value()).toString().equals(TRACK_URL), "resolve by stored source id regardless of active id");
        var manual = loaded.importTrack("wy", "{\"songmid\":\"manual\",\"name\":\"Manual\"}", null);
        check(manual.title().equals("Manual") && loaded.resolve(manual.value()).toString().equals(TRACK_URL), "manual track");
        expectIo(() -> loaded.importTrack("kg", "{}", null));
        expectIo(() -> loaded.importTrack("wy", "{x:1}", null));
        expectIo(() -> loaded.importTrack("wy", "[]", null));
        expectIo(() -> loaded.importTrack("wy", "{\"a\":1,\"a\":2}", null));
        expectIo(() -> loaded.importTrack("wy", "{\"name\":\"" + "x".repeat(8192) + "\"}", null));
        String nested = "{\"extra\":" + "[".repeat(14) + "0" + "]".repeat(14) + "}";
        var depthBoundary = loaded.importTrack("wy", nested, null);
        check(loaded.resolve(depthBoundary.value()).toString().equals(TRACK_URL), "accepted depth boundary resolves");
        expectIo(() -> loaded.importTrack("wy", "{\"extra\":" + "[".repeat(15) + "0" + "]".repeat(15) + "}", null));
        loaded.setActive(null);
        var afterDeactivation = new CustomMusicSources(directory);
        check(afterDeactivation.activeId() == null, "deactivation clears active selection on disk");
        expectIo(() -> afterDeactivation.resolve(manual.value()));
        expectIo(() -> afterDeactivation.play(manual.value(), uri -> { throw new AssertionError("disabled source reached playback"); }));
        check(afterDeactivation.resolve(track.value()).toString().equals(TRACK_URL), "only the explicitly deactivated source is blocked");
        loaded.setActive(basic.id());
        check(loaded.resolve(manual.value()).toString().equals(TRACK_URL), "explicit reactivation restores playback");
        expectIo(() -> loaded.resolve("../not-an-id"));
        loaded.remove(imported.id());
        expectIo(() -> loaded.resolve(track.value()));
        loaded.remove(basic.id());
        check(loaded.activeId() == null && loaded.list().isEmpty(), "removal clears active id and persists");

        var restricted = loaded.importScript(source(root, "restricted", """
                if (['Packages','java','javax','JavaAdapter','JavaImporter','load','readFile','getClass','require','fetch']
                        .some(name => typeof globalThis[name] !== 'undefined')) throw new Error('unexpected host global');
                if (typeof lx.request.getClass !== 'undefined' || typeof lx.request.constructor('return this')().java !== 'undefined') {
                    throw new Error('unexpected host object');
                }
                lx.on('request', () => new Promise((resolve, reject) => {
                    const cancel = lx.request('http://127.0.0.1:9876/', {}, () => reject());
                    cancel();
                    lx.request('http://127.0.0.1:9876/', {}, (error, response, body) => {
                        if (error && /public host/.test(error.message) && response === null && body === null) resolve('%s');
                        else reject();
                    });
                }));
                """.formatted(TRACK_URL) + INIT));
        loaded.setActive(restricted.id());
        var restrictedTrack = loaded.importTrack("wy", "{}", null);
        check(loaded.resolve(restrictedTrack.value()).toString().equals(TRACK_URL), "callback, cancellation and private-host restriction");
        Files.writeString(directory.resolve(restricted.id() + ".js"), "throw new Error('modified')");
        expectIo(() -> loaded.resolve(restrictedTrack.value()));
        var blocked = loaded.importScript(source(root, "blocked", "lx.on('request', () => 'http://[::1]/track');\n" + INIT));
        loaded.setActive(blocked.id());
        expectIo(() -> loaded.resolve(loaded.importTrack("wy", "{}", null).value()));
        var pending = loaded.importScript(source(root, "pending", "lx.on('request', () => new Promise(() => {}));\n" + INIT));
        loaded.setActive(pending.id());
        expectIo(() -> loaded.resolve(loaded.importTrack("wy", "{}", null).value()));
        var async = loaded.importScript(source(root, "async-arrow", """
                console.info('local init');
                const marker = "async()=>{this string is unchanged}";
                const resolveSong = async()=>{ return await Promise.resolve('%s'); };
                lx.on('request', () => resolveSong().then(url => {
                    if (marker !== "async()=>{this string is unchanged}") throw new Error('string was modified');
                    return url;
                }));
                """.formatted(TRACK_URL) + INIT));
        loaded.setActive(async.id());
        check(loaded.resolve(loaded.importTrack("wy", "{}", null).value()).toString().equals(TRACK_URL), "native async/await and console");
        expectScriptError(CustomMusicSources.ScriptException.Kind.SYNTAX, 1,
                () -> enable(loaded, source(root, "invalid-syntax", "const fn = ;")));
        expectScriptError(CustomMusicSources.ScriptException.Kind.EXECUTION, 2,
                () -> enable(loaded, source(root, "private-source", "\nthrow new Error('do-not-leak-this');")));
        expectScriptError(CustomMusicSources.ScriptException.Kind.INITIALIZATION, 0,
                () -> enable(loaded, source(root, "not-initialized", "console.log('not logged');")));
        expectIo(() -> enable(loaded, source(root, "loop", "try { while(true) {} } catch(e) { while(true) {} }")));
        expectIo(() -> enable(loaded, source(root, "microtasks", "Promise.resolve().then(function again() {Promise.resolve().then(again)});")));
        expectIo(() -> enable(loaded, source(root, "invalid", "lx.send('inited', {});")));
        expectIo(() -> loaded.importScript(source(root, "large", " ".repeat(256 * 1024 + 1))));
        var resolverLoop = loaded.importScript(source(root, "resolver-loop", "lx.on('request', () => { while(true) {} });\n" + INIT));
        loaded.setActive(resolverLoop.id());
        expectIo(() -> loaded.resolve(loaded.importTrack("wy", "{}", null).value()));
        try {
            Thread.currentThread().interrupt();
            loaded.importScript(source(root, "interrupted", "lx.on('request', () => null);\n" + INIT));
            throw new AssertionError("Expected interruption");
        } catch (InterruptedException expected) {
            check(!Thread.currentThread().isInterrupted(), "standard checked interruption semantics");
        } finally { Thread.interrupted(); }
    }

    private static void enable(CustomMusicSources registry, Path script) throws Exception {
        String previous = registry.activeId();
        var imported = registry.importScript(script);
        check(!imported.initialized() && java.util.Objects.equals(previous, registry.activeId()), "import never starts or switches a source");
        try { registry.setActive(imported.id()); }
        catch (IOException e) {
            check(java.util.Objects.equals(previous, registry.activeId()), "failed activation preserves the previous source");
            throw e;
        }
    }

    private static Path source(Path root, String name, String script) throws IOException {
        return Files.writeString(root.resolve(name + ".js"), script);
    }

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }

    private static void expectIo(Operation operation) throws Exception {
        try { operation.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError("Expected IOException");
    }

    private static void expectScriptError(CustomMusicSources.ScriptException.Kind kind, int line, Operation operation) throws Exception {
        try { operation.run(); }
        catch (CustomMusicSources.ScriptException e) {
            check(e.kind() == kind && e.line() == line, "structured diagnostic: " + e.kind() + " at " + e.line());
            check(e.getCause() == null && !e.getMessage().contains("private-source") && !e.getMessage().contains("do-not-leak-this"),
                    "sanitized script diagnostic");
            return;
        }
        throw new AssertionError("Expected ScriptException");
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }
}
