package dev.emotecraftmusic;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercises the documented script contract through the Node worker and public registry entry points. */
final class LxDesktopCompatibilitySmoke {
    private LxDesktopCompatibilitySmoke() { }

    static void run(Path root) throws Exception {
        verifyWorker(root);
        verifyReplyAndTimerIsolation(root);
        verifyImmediateInitialization(root);
        verifyLocalSource(root);
    }

    private static void verifyWorker(Path root) throws Exception {
        byte[] bytes = {0, 1, -1, -128};
        var parallel = new CountDownLatch(2);
        var alerts = new ArrayList<LxScriptRuntime.UpdateAlert>();
        try (var worker = LxScriptRuntime.open(new RuntimeSetup(root.resolve("runtime")), """
                /**
                 * @name Desktop API fixture
                 */
                const { EVENT_NAMES, currentScriptInfo, utils, on, send, request } = lx;
                if (Object.keys(EVENT_NAMES).sort().join() !== 'inited,request,updateAlert') throw Error('event names');
                if (!currentScriptInfo.rawScript.startsWith('/**') || lx.version !== '2.0.0') throw Error('script info');
                const { buffer, crypto, zlib } = utils;
                if (crypto.md5('hello') !== '5d41402abc4b2a76b9719d911017c592' || crypto.randomBytes(16).length !== 16)
                    throw Error('crypto');
                if (crypto.aesEncrypt(buffer.from('hello'), 'aes-128-cbc', buffer.from('00'.repeat(16), 'hex'),
                    buffer.from('00'.repeat(16), 'hex')).toString('hex') !== '9834ed518cbc8fbe9af3c6ecb75eb8c0') throw Error('AES');
                let sequence = 0;
                const get = (suffix, options) => new Promise((resolve, reject) => {
                    request('https://example.invalid/' + suffix, options, (err, resp, body) => {
                        if (err) return reject(err);
                        if (resp.raw.toString('hex') !== '0001ff80' || resp.raw[2] !== 255 || body.length !== 4)
                            return reject(Error('response bytes'));
                        resolve(resp.raw);
                    });
                });
                on(EVENT_NAMES.request, async () => {
                    if (sequence++ === 0) {
                        await send(EVENT_NAMES.updateAlert, { log: 'fixture update', updateUrl: 'https://example.invalid/update' });
                        let rejected = false;
                        await send(EVENT_NAMES.updateAlert, { log: 'repeat' }).catch(() => { rejected = true; });
                        if (!rejected) throw Error('duplicate alert');
                    }
                    return 'https://1.1.1.1/' + sequence;
                });
                (async () => {
                    const [raw] = await Promise.all([
                        get('upload', { method: 'POST', formData: {
                            note: 'text value', file: { buffer: buffer.from([0, 1, 255, 128]), filename: 'test.bin' }
                        } }), get('parallel', {})
                    ]);
                    const inflated = await zlib.inflate(await zlib.deflate(raw));
                    if (buffer.bufToString(inflated, 'hex') !== '0001ff80') throw Error('zlib');
                    await send(EVENT_NAMES.inited, { sources: { kw: {name: 'Fixture', type: 'music', actions: ['musicUrl'], qualitys: ['128k']} } });
                })().catch(err => setTimeout(() => { throw err; }, 1));
                """, new JsonObject(), (url, options, deadline) -> {
                    if (url.endsWith("/upload")) {
                        var body = LxScriptRuntime.requestBody(options.getAsJsonObject());
                        check(body.contentType().startsWith("multipart/form-data; boundary="), "multipart content type");
                        String data = new String(body.bytes(), StandardCharsets.ISO_8859_1);
                        check(data.contains("name=\"note\"\r\n\r\ntext value") && data.contains("filename=\"test.bin\""), "multipart fields");
                        check(Arrays.toString(body.bytes()).contains("0, 1, -1, -128"), "multipart retains binary bytes");
                    }
                    parallel.countDown();
                    check(parallel.await(2, TimeUnit.SECONDS), "requests overlap during initialization");
                    return LxScriptRuntime.encodeHttpReply(200, Map.of(), bytes);
                }, alerts::add)) {
            check(worker.initialization().getAsJsonObject().getAsJsonObject("sources").has("kw"), "HTTP initialization");
            var action = new LxScriptRuntime.Action("request", new JsonObject());
            check(worker.invoke(action).getAsString().endsWith("/1") && worker.invoke(action).getAsString().endsWith("/2"),
                    "actions reuse a script context");
            check(alerts.equals(List.of(new LxScriptRuntime.UpdateAlert("fixture update", "https://example.invalid/update"))), "alert validation");
        }
    }

    private static void verifyReplyAndTimerIsolation(Path root) throws Exception {
        var action = new LxScriptRuntime.Action("request", new JsonObject());
        try (var worker = LxScriptRuntime.open(new RuntimeSetup(root.resolve("runtime")), """
                let call = 0;
                lx.on('request', async () => {
                    if (call++ === 0) {
                        setInterval(() => { throw Error('timer from previous operation'); }, 5);
                        return 'first';
                    }
                    const get = path => new Promise((resolve, reject) => {
                        lx.request('https://example.invalid/' + path, {}, (err, reply, body) => {
                            if (err) reject(err);
                            else resolve({reply, body});
                        });
                    });
                    const {reply, body} = await get('binary');
                    if (reply.raw.length !== 512 * 1024 || reply.raw.at(-1) !== 0 || body.length !== reply.raw.length)
                        throw Error('truncated binary reply');
                    const json = await get('json');
                    if (json.body.value !== 42 || json.reply.body !== json.body) throw Error('JSON reply');
                    return 'second';
                });
                lx.send('inited', {sources:{kw:{type:'music', actions:['musicUrl'], qualitys:['128k']}}});
                """, new JsonObject(), (url, options, deadline) -> {
                    if (url.endsWith("/binary")) {
                        Thread.sleep(100);
                        return LxScriptRuntime.encodeHttpReply(200, Map.of(), new byte[512 * 1024]);
                    }
                    return LxScriptRuntime.encodeHttpReply(200, Map.of(), "{\"value\":42}".getBytes(StandardCharsets.UTF_8));
                }, null)) {
            check(worker.invoke(action).getAsString().equals("first"), "first request completes with a pending timer");
            check(worker.invoke(action).getAsString().equals("second"), "old timer is gone and 512 KiB binary reply survives");
        }
    }

    private static void verifyImmediateInitialization(Path root) throws Exception {
        var metadata = new JsonObject();
        var action = new LxScriptRuntime.Action("request", metadata);
        var result = LxScriptRuntime.execute(new RuntimeSetup(root.resolve("runtime")), """
                let state;
                lx.request('https://example.invalid/bootstrap', {}, (err, _, body) => { if (!err) state = body; });
                lx.on('request', async () => state);
                lx.send('inited', {sources:{kw:{type:'music', actions:['musicUrl'], qualitys:['128k']}}});
                """, metadata, action, (url, options, deadline) -> {
                    var reply = new JsonObject();
                    reply.addProperty("body", "bootstrap completed");
                    return reply;
                });
        check(result.getAsString().equals("bootstrap completed"), "inited does not discard startup HTTP requests");
    }

    private static void verifyLocalSource(Path root) throws Exception {
        var directory = root.resolve("local-compatibility");
        try (var registry = new CustomMusicSources(directory)) {
            var missingHeader = Files.writeString(root.resolve("missing-header.js"), "lx.on('request', async () => '');");
            expectIo(() -> registry.importScript(missingHeader));
            var script = Files.writeString(root.resolve("local-compatibility.js"), """
                    /**
                     * @name LX Local fixture
                     */
                    let count = 0;
                    lx.on(lx.EVENT_NAMES.request, ({source, action, info}) => {
                        if (source !== 'local' || info.musicInfo.ext !== 'mp3' || info.musicInfo.filePath !== 'fixture.mp3')
                            throw Error('local metadata');
                        if (action === 'musicUrl' && info.type === null) return Promise.resolve('https://1.1.1.1/' + (++count));
                        if (action === 'pic' && !Object.hasOwn(info, 'type')) return Promise.resolve('https://1.1.1.1/cover');
                        if (action === 'lyric' && !Object.hasOwn(info, 'type')) return Promise.resolve({lyric:'[00:01.000]Fixture', tlyric: 'T'});
                        return 'invalid synchronous result';
                    });
                    lx.send(lx.EVENT_NAMES.inited, {sources: {
                        local: {name:'Local', type:'music', actions:['musicUrl', 'pic', 'lyric'], qualitys: []},
                        xyz: {name:'Unknown', type:'music', actions:['musicUrl'], qualitys:['128k']}
                    }});
                    """);
            var source = registry.importScript(script);
            registry.setActive(source.id());
            check(registry.platforms().equals(List.of("local")), "only official platform keys are registered");
            var playlist = Files.writeString(root.resolve("local-compatibility.json"), """
                    {"type":"playListPart_v2","data":{"list":[{"id":"file","source":"local","name":"Local fixture",
                    "meta":{"songId":"file", "filePath":"fixture.mp3", "ext":"mp3"}}]}}
                    """);
            var imported = registry.importPlaylist(playlist, source.id());
            check(imported.skipped() == 0 && imported.tracks().size() == 1, "local playlist import");
            String track = imported.tracks().getFirst().value();
            check(registry.resolve(track).getPath().equals("/1") && registry.resolve(track).getPath().equals("/2"),
                    "registry reuses the initialized local session with null quality");
            check(registry.localPicture(track).getPath().equals("/cover"), "local picture");
            check(registry.localLyrics(track).get("tlyric").getAsString().equals("T"), "local lyrics");
            registry.setActive(null);
            expectIo(() -> registry.resolve(track));
            registry.setActive(source.id());
            check(registry.resolve(track).getPath().equals("/1"), "disabling resets the session");
            var sync = Files.writeString(root.resolve("sync-result.js"), """
                    /** @name Synchronous fixture */
                    lx.on('request', () => 'https://1.1.1.1/sync');
                    lx.send('inited', {sources:{kw:{type:'music', actions:['musicUrl'], qualitys:['128k']}}});
                    """);
            registry.setActive(registry.importScript(sync).id());
            expectIo(() -> registry.resolve(registry.importTrack("kw", "{}", null).value()));
        }
    }

    private static void expectIo(Action action) throws Exception {
        try { action.run(); }
        catch (IOException e) { return; }
        throw new AssertionError("Expected IOException");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }
}
