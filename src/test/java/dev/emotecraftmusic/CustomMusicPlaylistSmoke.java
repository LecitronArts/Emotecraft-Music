package dev.emotecraftmusic;

import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/** Synthetic LX exports and resolvers; no media is opened and no script makes a network request. */
final class CustomMusicPlaylistSmoke {
    // Descending names/IDs make accidental sorting visible; WY and TX deliberately share a songId.
    private static final String WY = """
            {"id":"wy_90","name":"夜空","singer":"演奏者","source":"wy","interval":"03:19",
             "meta":{"songId":90,"albumName":"练习册","qualitys":[{"type":"320k","size":"1 MB"}],"extra":{"keep":[true,null,7]}},
             "extraTopLevel":"preserve me"}
            """;
    private static final String TX = """
            {"id":"tx_90","name":"Blue","singer":"Studio","source":"tx","interval":"01:35",
             "meta":{"songId":90,"albumName":"Synthetic","id":231,"strMediaMid":"media-blue"}}
            """;
    private static final String KG_Z = """
            {"id":"12_hash-z","name":"Variant Z","singer":"Studio","source":"kg","interval":"02:00",
             "meta":{"songId":"12","albumName":"Synthetic","hash":"hash-z"}}
            """;
    private static final String KG_A = KG_Z.replace("hash-z", "hash-a").replace("Variant Z", "Variant A");
    private static final String LOCAL = """
            {"id":"local_demo","name":"Local only","singer":"Studio","source":"local","interval":"00:10",
             "meta":{"songId":"demo.mp3","filePath":"demo.mp3","ext":"mp3"}}
            """;
    private static final String UNSUPPORTED = """
            {"id":"kw_11","name":"Not advertised","singer":"Studio","source":"kw","interval":"02:00",
             "meta":{"songId":"11","albumName":"Synthetic"}}
            """;
    private static final String LEGACY = """
            {"type":"playListPart","data":{"id":"legacy","name":"旧收藏","list":[
              {"source":"tx","songmid":"qq-mid","songId":812,"strMediaMid":"qq-media","albumMid":"qq-album-mid",
               "name":"旧曲","singer":"Older Studio","interval":"03:21","albumName":"Old album","albumId":99,
               "img":"https://example.invalid/cover.png","types":[{"type":"320k","size":"2 MB"}],"_types":{"320k":{"size":"2 MB"}}},
              {"source":"kg","songmid":81,"hash":"legacy-hash","albumAudioId":707,
               "name":"Old variant","singer":"Studio","interval":"02:00","albumName":"Old album","types":[],"_types":{}},
              {"source":"mg","songmid":"migu-mid","copyrightId":"rights-id",
               "name":"Old rights","singer":"Studio","interval":"01:00","albumName":"Old album","types":[],"_types":{}},
              {"source":"local","songmid":"demo.mp3","filePath":"demo.mp3","name":"Old local","types":[],"_types":{}}
            ]}}
            """;
    // Independent oracle for legacy conversion, following the official toNewMusicInfo mappings.
    private static final String LEGACY_EXPECTED = """
            {"id":"tx_qq-mid","name":"旧曲","singer":"Older Studio","source":"tx","interval":"03:21",
             "meta":{"songId":"qq-mid","albumName":"Old album","albumId":99,"picUrl":"https://example.invalid/cover.png",
                     "id":812,"strMediaMid":"qq-media","albumMid":"qq-album-mid",
                     "qualitys":[{"type":"320k","size":"2 MB"}],"_qualitys":{"320k":{"size":"2 MB"}}}},
            {"id":"81_legacy-hash","name":"Old variant","singer":"Studio","source":"kg","interval":"02:00",
             "meta":{"songId":81,"albumName":"Old album","hash":"legacy-hash","albumAudioId":707,"qualitys":[],"_qualitys":{}}},
            {"id":"mg_migu-mid","name":"Old rights","singer":"Studio","source":"mg","interval":"01:00",
             "meta":{"songId":"migu-mid","albumName":"Old album","copyrightId":"rights-id","qualitys":[],"_qualitys":{}}}
            """;
    private static final String URL_PREFIX = "https://1.1.1.1/playlist/"; // Numeric host; resolve() only returns a URI.

    private CustomMusicPlaylistSmoke() {}

    static void run(Path root) throws Exception {
        Files.createDirectory(root);
        try (var registry = new CustomMusicSources(root.resolve("registry"))) {
            verifyImports(root, registry);
        }
    }

    private static void verifyImports(Path root, CustomMusicSources registry) throws Exception {
        String expected = String.join(",", WY, TX, KG_Z, KG_A, LEGACY_EXPECTED);
        String first = install(registry, root, "first", expected, "'wy', 'tx', 'kg', 'mg'");
        String second = install(registry, root, "second", expected, "'tx'");
        registry.setActive(first);

        String wyDuplicate = WY.replace("wy_90", "different-export-id").replace("夜空", "Later duplicate")
                .replace("\"songId\":90", "\"songId\":90,\"hash\":\"ignored-on-wy\"");
        String kgDuplicate = KG_Z.replace("12_hash-z", "different-kg-id");
        String part = part("z", WY, LOCAL, UNSUPPORTED, TX, wyDuplicate);
        var partFile = json(root, "part", part);
        assertImport(registry, partFile, first, "first", 3, 0, 1);
        assertImport(registry, gzip(root, "part", part), first, "first", 3, 0, 1);

        String lists = "[" + partList("z", KG_Z, WY, LOCAL) + "," + partList("empty") + ","
                + partList("a", TX, kgDuplicate, KG_A, wyDuplicate, UNSUPPORTED) + "]";
        var full = json(root, "full", "{\"type\":\"playList_v2\",\"data\":" + lists + "}");
        var backup = json(root, "backup", "{\"type\":\"allData_v2\",\"setting\":{\"example\":true},\"playList\":" + lists + "}");
        assertImport(registry, full, first, "first", 4, 2, 0, 1, 3);
        assertImport(registry, backup, first, "first", 4, 2, 0, 1, 3);
        assertImport(registry, json(root, "legacy", LEGACY), first, "first", 1, 4, 5, 6);
        assertImport(registry, gzip(root, "v1.14-double", new JsonPrimitive(LEGACY).toString()), first, "first", 1, 4, 5, 6);

        assertImport(registry, json(root, "empty", part("empty")), first, "first", 0);
        assertImport(registry, json(root, "filtered", part("filtered", LOCAL, UNSUPPORTED)), first, "first", 2);

        // This valid track cannot be resolved by design. Import still succeeds without search, URL
        // resolution, or opening the local row, and the failure is deferred until explicit resolve().
        var offline = json(root, "offline", part("offline", WY.replace("夜空", "Offline only"), LOCAL));
        var deferred = registry.importPlaylist(offline, first);
        check(deferred.tracks().size() == 1 && deferred.skipped() == 1, "offline import does not preflight the resolver");
        expectIo("explicit resolution of offline-only track", () -> registry.resolve(deferred.tracks().getFirst().value()));

        var compressed = gzip(root, "complete", part);
        byte[] bytes = Files.readAllBytes(compressed);
        var truncated = Files.write(root.resolve("truncated.lxmc"), Arrays.copyOf(bytes, bytes.length - 4));
        for (var invalid : List.of(root.resolve("missing.json"), json(root, "syntax", "{\"type\":"),
                json(root, "settings", "{\"type\":\"setting_v2\",\"data\":{}}"),
                json(root, "bad-list", "{\"type\":\"playListPart_v2\",\"data\":{\"list\":{}}}"),
                json(root, "bad-backup", "{\"type\":\"allData_v2\",\"playList\":{}}"),
                Files.writeString(root.resolve("not-gzip.lxmc"), part), truncated)) {
            expectIo(invalid.getFileName().toString(), () -> registry.importPlaylist(invalid, first));
        }

        var original = registry.importPlaylist(partFile, first).tracks().get(1); // TX is supported by both scripts.
        registry.setActive(second);
        expectIo("stale expected source after switch", () -> registry.importPlaylist(partFile, first));
        assertImport(registry, partFile, second, "second", 4, 1);
        check(registry.resolve(original.value()).toString().equals(URL_PREFIX + "first/1"),
                "already imported tracks retain their original resolver after switching sources");
        registry.setActive(null);
        expectIo("expected source after clearing selection", () -> registry.importPlaylist(partFile, second));
    }

    private static String install(CustomMusicSources registry, Path root, String tag, String expected, String platforms)
            throws Exception {
        String script = """
                /**
                 * @name Playlist fixture
                 */
                const expected = [%s];
                const matches = (a, b) => {
                    if (a === b) return true;
                    if (!a || !b || typeof a !== 'object' || typeof b !== 'object' || Array.isArray(a) !== Array.isArray(b)) return false;
                    const keys = Object.keys(b);
                    return Object.keys(a).length === keys.length && keys.every(k => Object.hasOwn(a, k) && matches(a[k], b[k]));
                };
                lx.on('search', () => { throw new Error('playlist import must not search'); });
                lx.on(lx.EVENT_NAMES.request, async ({source, action, info}) => {
                    if (action !== 'musicUrl' || info.type !== '320k') throw new Error('unexpected resolver action');
                    const music = info.musicInfo;
                    if (music.songmid !== music.meta.songId || !matches(music._types, music.meta._qualitys ?? {})
                        || typeof music.typeUrl !== 'object') throw new Error('missing LX playback fields');
                    if (source === 'kg' && (music.hash !== music.meta.hash || music.albumAudioId !== music.meta.albumAudioId))
                        throw new Error('missing Kugou playback fields');
                    if (source === 'tx' && (music.strMediaMid !== music.meta.strMediaMid || music.songId !== music.meta.id))
                        throw new Error('missing QQ playback fields');
                    const index = expected.findIndex(row => source === row.source &&
                        Object.keys(row).every(key => matches(music[key], row[key])));
                    if (index < 0) throw new Error('unexpected musicInfo');
                    return '%s%s/' + index;
                });
                const sources = Object.fromEntries([%s].map(platform => [platform,
                    {name: platform, type: 'music', actions: ['musicUrl'], qualitys: ['320k']}]));
                lx.send(lx.EVENT_NAMES.inited, {sources});
                """.formatted(expected, URL_PREFIX, tag, platforms);
        return registry.importScript(Files.writeString(root.resolve(tag + ".js"), script)).id();
    }

    private static void assertImport(CustomMusicSources registry, Path file, String id, String resolver,
                                     int skipped, int... order) throws Exception {
        var result = registry.importPlaylist(file, id);
        check(result.skipped() == skipped, file.getFileName() + ": skipped=" + result.skipped() + ", expected " + skipped);
        check(result.tracks().size() == order.length, file.getFileName() + ": unexpected track count " + result.tracks().size());
        for (int i = 0; i < order.length; i++) {
            var track = result.tracks().get(i);
            String label = file.getFileName() + ": track " + (i + 1) + " (expected resolver row " + order[i] + ")";
            check(track.kind() == TrackSource.Kind.SOURCE, label + " is not a source track");
            try {
                check(registry.resolve(track.value()).toString().equals(URL_PREFIX + resolver + "/" + order[i]),
                        label + " resolved out of order or with the wrong source");
            } catch (IOException e) {
                throw new AssertionError(label + " rejected by the LX resolver", e);
            }
        }
    }

    private static String part(String id, String... songs) {
        return "{\"type\":\"playListPart_v2\",\"data\":" + partList(id, songs) + "}";
    }

    private static String partList(String id, String... songs) {
        return "{\"id\":\"" + id + "\",\"name\":\"List " + id + "\",\"list\":[" + String.join(",", songs) + "]}";
    }

    private static Path json(Path root, String name, String data) throws IOException {
        return Files.writeString(root.resolve(name + ".json"), data, StandardCharsets.UTF_8);
    }

    // Official renderer/worker/main/common.ts delegates to common/utils/nodejs.ts: gzip(JSON.stringify(data)).
    private static Path gzip(Path root, String name, String serialized) throws IOException {
        Path file = root.resolve(name + ".lxmc");
        try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(serialized.getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void expectIo(String detail, IoOperation action) throws Exception {
        try { action.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError(detail + ": expected IOException");
    }

    @FunctionalInterface private interface IoOperation { void run() throws Exception; }
}
