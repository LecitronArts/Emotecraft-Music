package dev.emotecraftmusic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Persistent local LX source registry. Only import scripts from authors you trust. */
final class CustomMusicSources {
    record Source(String id, String name, String description, boolean searchable, boolean catalogSearch, boolean initialized, boolean disabled) {
        boolean canSearch() { return searchable || catalogSearch; }
    }
    record PlaylistImport(List<TrackSource> tracks, int skipped) {}
    private record PlaylistTrackKey(String platform, String songId, String variant) {}

    /** Safe to display; no source snippets, host paths or exception causes. Line zero means unknown. */
    static final class ScriptException extends IOException {
        enum Kind { SYNTAX, INITIALIZATION, EXECUTION, LIMIT, RUNTIME }
        private final Kind kind;
        private final int line;

        ScriptException(Kind kind, int line) {
            super(switch (kind) {
                case SYNTAX -> "Custom source uses unsupported or invalid JavaScript syntax.";
                case INITIALIZATION -> "Custom source did not register a valid LX musicUrl resolver.";
                case EXECUTION -> "Custom source script failed.";
                case LIMIT -> "Custom source exceeded its execution or data limits.";
                case RUNTIME -> BundledExecutable.windowsX64()
                        ? "Could not start the bundled Node.js runtime. Use the complete release JAR and check that the runtime cache is writable."
                        : "The source worker needs a working Node.js 22 or newer on PATH.";
            } + (line > 0 ? " (line " + line + ")" : ""));
            this.kind = kind;
            this.line = line;
        }

        Kind kind() { return kind; }
        int line() { return line; }
    }

    private record Entry(Source source, Map<String, List<String>> qualities) {}
    private record Registry(String active, LinkedHashMap<String, Entry> entries) {}
    record Payload(String id, String platform, JsonObject musicInfo) {}

    private static final int MAX_SCRIPTS = 32;
    private static final int MAX_FALLBACK_ATTEMPTS = 4;
    private static final HttpClient IMPORT_HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(java.time.Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final int MAX_SCRIPT_BYTES = 256 * 1024;
    private static final int MAX_REGISTRY_BYTES = 128 * 1024;
    private static final int MAX_TRACK_CHARS = 8192;
    private static final int MAX_SEARCH_ROW_CHARS = 16 * 1024;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern PLATFORM = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern TAG = Pattern.compile("(?m)^\\s*\\*?\\s*@(name|description|version|author|homepage)[ \\t]+([^\\r\\n]+)");
    private static final List<String> QUALITIES = List.of("128k", "320k", "flac", "flac24bit");
    private final Path directory;

    private final BundledExecutable node;

    CustomMusicSources(Path directory) {
        this.directory = Objects.requireNonNull(directory);
        node = new BundledExecutable(directory.toAbsolutePath().resolveSibling("runtime"),
                "node", "node-v[0-9]+\\.[0-9]+\\.[0-9]+-win-x64\\.exe");
    }

    synchronized List<Source> list() throws IOException {
        return readRegistry().entries().values().stream().map(Entry::source).toList();
    }

    Source importScript(Path path) throws IOException, InterruptedException {
        if (!path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".js")) {
            throw new IOException("Select a local .js custom source file.");
        }
        return register(readFile(path, MAX_SCRIPT_BYTES), path.getFileName().toString());
    }

    Source importScript(String address) throws IOException, InterruptedException {
        URI uri = LxScriptRuntime.mediaUri(address.strip());
        Path temporary = Files.createTempFile("emusic-source-", ".js");
        try {
            for (int redirects = 0; ; redirects++) {
                try {
                    HttpBytes.download(IMPORT_HTTP, uri, temporary, MAX_SCRIPT_BYTES, 8,
                            headers -> headers.firstValue("Content-Type").orElse("")
                                    .toLowerCase(java.util.Locale.ROOT).startsWith("text/html"));
                    break;
                } catch (HttpBytes.Redirect redirect) {
                    if (redirects == 3 || redirect.location.isBlank() || redirect.location.length() > 4096) throw redirect;
                    try { uri = LxScriptRuntime.mediaUri(uri.resolve(redirect.location).toASCIIString()); }
                    catch (IllegalArgumentException e) { throw redirect; }
                }
            }
            String path = uri.getPath();
            String filename = path.substring(path.lastIndexOf('/') + 1);
            return register(readFile(temporary, MAX_SCRIPT_BYTES), filename);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private synchronized Source register(byte[] bytes, String filename) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        String script = decode(bytes);
        String start = script.stripLeading();
        if (start.isBlank() || start.startsWith("<")) throw new IOException("Invalid custom source file.");
        String id = digest(bytes);
        var registry = readRegistry();
        var existing = registry.entries().get(id);
        if (existing != null) throw new MusicText.Failure("emotecraft_music.source.import_duplicate", existing.source().name());
        if (registry.entries().size() >= MAX_SCRIPTS) throw new MusicText.Failure("emotecraft_music.source.import_limit", MAX_SCRIPTS);
        var metadata = header(script, filename);
        var source = new Source(id, string(metadata.get("name")), string(metadata.get("description")), false, false, false, false);
        Files.createDirectories(directory);
        atomicWrite(scriptPath(id), bytes);
        registry.entries().put(id, new Entry(source, Map.of()));
        try {
            writeRegistry(registry);
        } catch (IOException e) {
            try { Files.deleteIfExists(scriptPath(id)); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
        return source;
    }

    synchronized void remove(String id) throws IOException {
        var registry = readRegistry();
        if (registry.entries().remove(id) == null) return;
        writeRegistry(new Registry(Objects.equals(id, registry.active()) ? null : registry.active(), registry.entries()));
        Files.deleteIfExists(scriptPath(id));
    }

    synchronized String activeId() throws IOException { return readRegistry().active(); }

    void setActive(String id) throws IOException, InterruptedException {
        Entry selected;
        String previous;
        synchronized (this) {
            var registry = readRegistry();
            previous = registry.active();
            if (Objects.equals(id, previous)) return;
            if (id == null) {
                var current = lookup(registry, previous);
                var source = current.source();
                var disabled = new Source(source.id(), source.name(), source.description(), source.searchable(),
                        source.catalogSearch(), source.initialized(), true);
                registry.entries().put(previous, new Entry(disabled, current.qualities()));
                writeRegistry(new Registry(null, registry.entries()));
                return;
            }
            selected = lookup(registry, id);
        }
        var metadata = new JsonObject();
        metadata.addProperty("name", selected.source().name());
        metadata.addProperty("description", selected.source().description());
        JsonElement initialization = run(selected, null);
        Entry initialized;
        try { initialized = inspect(id, metadata, initialization); }
        catch (IOException e) { throw new ScriptException(ScriptException.Kind.INITIALIZATION, 0); }
        synchronized (this) {
            var registry = readRegistry();
            if (!Objects.equals(previous, registry.active()) || !selected.equals(registry.entries().get(id))) {
                throw new MusicText.Failure("emotecraft_music.source.source_changed");
            }
            registry.entries().put(id, initialized);
            writeRegistry(new Registry(id, registry.entries()));
        }
    }

    synchronized List<String> platforms() throws IOException {
        var registry = readRegistry();
        return registry.active() == null ? List.of() : active(registry).qualities().keySet().stream().sorted().toList();
    }

    synchronized TrackSource importTrack(String platform, String musicInfoJson, String title) throws IOException {
        var entry = active(readRegistry());
        supportedQualities(entry, platform);
        if (musicInfoJson == null || musicInfoJson.length() > MAX_TRACK_CHARS) throw new IOException("Invalid custom track musicInfo size.");
        return track(entry.source().id(), platform, object(parse(musicInfoJson)), title);
    }

    PlaylistImport importPlaylist(Path path, String expectedSourceId) throws IOException {
        Entry entry;
        synchronized (this) { entry = playlistSource(expectedSourceId); }
        var tracks = new ArrayList<TrackSource>();
        var seen = new HashSet<PlaylistTrackKey>();
        var rows = LxPlaylist.read(path);
        for (var row : rows) {
            var music = LxPlaylist.musicInfo(row);
            if (music == null) continue;
            String platform = string(music.get("source"));
            if (platform == null || "local".equals(platform) || !entry.qualities().containsKey(platform)) continue;
            var meta = music.getAsJsonObject("meta");
            String songId = meta.get("songId").getAsString();
            var key = new PlaylistTrackKey(platform, songId, "kg".equals(platform) ? string(meta.get("hash")) : null);
            if (seen.contains(key)) continue;
            try {
                String title = clean(string(music.get("name")), 180);
                if (title.isBlank()) continue;
                tracks.add(track(entry.source().id(), platform, music, title));
                seen.add(key);
            } catch (IOException ignored) {
                // A single unrepresentable row should not discard the rest of the local playlist.
            }
        }
        synchronized (this) { playlistSource(expectedSourceId); }
        return new PlaylistImport(List.copyOf(tracks), rows.size() - tracks.size());
    }

    private Entry playlistSource(String expectedSourceId) throws IOException {
        var registry = readRegistry();
        if (expectedSourceId == null || !expectedSourceId.equals(registry.active())) {
            throw new MusicText.Failure("emotecraft_music.source.playlist_source_changed");
        }
        return active(registry);
    }

    List<TrackSource> search(String query) throws IOException, InterruptedException { return search(query, null); }

    List<TrackSource> search(String query, String expectedSourceId) throws IOException, InterruptedException {
        if (query == null || query.isBlank()) return List.of();
        if (query.length() > 256) throw new IOException("Custom source search query is too long.");
        Entry entry;
        synchronized (this) {
            var registry = readRegistry();
            if (expectedSourceId != null && !expectedSourceId.equals(registry.active())) return List.of();
            if (registry.active() == null) return List.of();
            entry = active(registry);
        }
        if (!entry.source().searchable()) {
            var tracks = new ArrayList<TrackSource>();
            for (var song : LxCatalog.search(entry.qualities().keySet(), query.strip())) {
                tracks.add(track(entry.source().id(), song.platform(), song.info(), song.title()));
            }
            return List.copyOf(tracks);
        }
        var request = new JsonObject();
        request.addProperty("query", query.strip());
        var result = run(entry, new LxScriptRuntime.Action("search", request));
        if (!result.isJsonArray() || result.getAsJsonArray().size() > 30) {
            throw new IOException("Custom source search must return an array of at most 30 tracks.");
        }
        List<TrackSource> tracks = new ArrayList<>();
        IOException firstInvalidRow = null;
        for (var item : result.getAsJsonArray()) {
            try {
                String encoded = string(item);
                if (encoded == null || encoded.length() > MAX_SEARCH_ROW_CHARS) throw new IOException("Invalid custom source search row.");
                var row = object(parse(encoded));
                String platform = string(row.get("platform"));
                supportedQualities(entry, platform);
                tracks.add(track(entry.source().id(), platform, object(row.get("musicInfo")), string(row.get("title"))));
            } catch (IOException e) {
                if (firstInvalidRow == null) firstInvalidRow = e;
            }
        }
        if (tracks.isEmpty() && firstInvalidRow != null) throw firstInvalidRow;
        return List.copyOf(tracks);
    }

    @FunctionalInterface
    interface Playback<T> {
        T play(URI uri) throws IOException, InterruptedException;
    }

    URI resolve(String trackValue) throws IOException, InterruptedException {
        Payload payload = payload(trackValue);
        return resolve(entryFor(payload), payload);
    }

    <T> T play(String trackValue, Playback<T> playback) throws IOException, InterruptedException {
        return play(trackValue, playback, LxCatalog::searchAlternatives);
    }

    @FunctionalInterface
    interface CatalogSearch {
        List<LxCatalog.Song> search(java.util.Set<String> platforms, String query) throws IOException, InterruptedException;
    }

    <T> T play(String trackValue, Playback<T> playback, CatalogSearch catalog) throws IOException, InterruptedException {
        Payload original = payload(trackValue);
        Entry entry = entryFor(original);
        IOException failure;
        try {
            return playback.play(resolve(entry, original));
        } catch (IOException e) {
            if (!canSwitch(e)) throw e;
            failure = e;
        }
        var alternatives = new HashSet<>(entry.qualities().keySet());
        alternatives.remove(original.platform());
        String query = LxCatalog.matchQuery(original.musicInfo());
        if (query == null || LxCatalog.recordingCode(original.musicInfo()) == null || !LxCatalog.supports(alternatives)) throw failure;
        List<LxCatalog.Song> results;
        try { results = catalog.search(alternatives, query); }
        catch (IOException e) {
            failure.addSuppressed(e);
            throw failure;
        }
        var attempted = new HashSet<Payload>();
        for (var song : results) {
            if (!alternatives.contains(song.platform()) || !LxCatalog.samePlaybackRecording(original.musicInfo(), song.info())) continue;
            var candidate = new Payload(original.id(), song.platform(), song.info());
            if (!attempted.add(candidate)) continue;
            try {
                return playback.play(resolve(entryFor(candidate), candidate));
            } catch (IOException e) {
                if (!canSwitch(e)) throw e;
                failure.addSuppressed(e);
            }
            if (attempted.size() >= MAX_FALLBACK_ATTEMPTS) break;
        }
        throw failure;
    }

    private static boolean canSwitch(IOException failure) {
        if (failure instanceof HttpBytes.Status status) return status.code != 429;
        if (failure instanceof HttpBytes.Redirect) return true;
        if (failure instanceof ScriptException script) return script.kind() == ScriptException.Kind.EXECUTION;
        if (!(failure instanceof MusicText.Failure)) return true;
        return switch (failure.getMessage()) {
            case "emotecraft_music.error.media_response", "emotecraft_music.error.audio_invalid",
                 "emotecraft_music.error.download", "emotecraft_music.error.request_timeout" -> true;
            default -> false;
        };
    }

    private synchronized Entry entryFor(Payload payload) throws IOException {
        var entry = lookup(readRegistry(), payload.id());
        if (entry.source().disabled()) throw new MusicText.Failure("emotecraft_music.error.source_disabled");
        return entry;
    }

    private URI resolve(Entry entry, Payload payload) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        var music = LxPlaylist.playbackInfo(payload.platform(), payload.musicInfo());
        var info = new JsonObject();
        info.addProperty("type", quality(entry, payload.platform(), music));
        info.add("musicInfo", music);
        var request = new JsonObject();
        request.addProperty("source", payload.platform());
        request.addProperty("action", "musicUrl");
        request.add("info", info);
        var result = run(entry, new LxScriptRuntime.Action("request", request));
        String url = string(result);
        if (url == null || url.length() > 2048) throw new IOException("Custom source did not return a valid music URL.");
        return LxScriptRuntime.mediaUri(url);
    }

    private JsonElement run(Entry entry, LxScriptRuntime.Action action) throws IOException, InterruptedException {
        var id = entry.source().id();
        byte[] bytes = readFile(scriptPath(id), MAX_SCRIPT_BYTES);
        if (!digest(bytes).equals(id)) throw new IOException("Custom source script changed on disk; re-import it before use.");
        String script = decode(bytes);
        return LxScriptRuntime.execute(node, script, header(script, entry.source().name()), action);
    }

    private static Entry inspect(String id, JsonObject metadata, JsonElement initialization) throws IOException {
        var init = object(initialization);
        var sources = object(init.get("sources"));
        Map<String, List<String>> qualities = new LinkedHashMap<>();
        for (var pair : sources.entrySet()) {
            if (!PLATFORM.matcher(pair.getKey()).matches() || !pair.getValue().isJsonObject()) continue;
            var capability = pair.getValue().getAsJsonObject();
            if (!"music".equals(string(capability.get("type"))) || !contains(capability.get("actions"), "musicUrl")) continue;
            var supported = QUALITIES.stream().filter(q -> contains(capability.get("qualitys"), q)).toList();
            qualities.put(pair.getKey(), supported.isEmpty() ? List.of("128k") : supported);
        }
        if (qualities.isEmpty() || qualities.size() > 24)
            throw new IOException("Custom source must advertise between 1 and 24 LX musicUrl platforms.");
        return new Entry(new Source(id, string(metadata.get("name")), string(metadata.get("description")),
                bool(init.get("searchable")), LxCatalog.supports(qualities.keySet()), true, false), Map.copyOf(qualities));
    }

    private static TrackSource track(String id, String platform, JsonObject info, String title) throws IOException {
        var payload = new JsonObject();
        payload.addProperty("v", 1);
        payload.addProperty("scriptId", id);
        payload.addProperty("platform", platform);
        payload.add("musicInfo", info);
        String value = payload.toString();
        // The playback reader applies its limits to the complete payload, including the wrapper.
        payload(value);
        if (title == null || title.isBlank()) title = string(info.get("name"));
        if (title == null || title.isBlank()) title = string(info.get("title"));
        if (title == null || title.isBlank()) title = platform;
        return new TrackSource(TrackSource.Kind.SOURCE, value, title);
    }

    static Payload payload(String value) throws IOException {
        if (value == null || value.length() > MAX_TRACK_CHARS) throw new IOException("Invalid custom track payload size.");
        var json = object(parse(value));
        var version = json.get("v");
        String id = string(json.get("scriptId"));
        String platform = string(json.get("platform"));
        if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                || !"1".equals(version.getAsString()) || id == null || !ID.matcher(id).matches()
                || platform == null || !PLATFORM.matcher(platform).matches()) throw new IOException("Invalid custom track payload.");
        return new Payload(id, platform, object(json.get("musicInfo")));
    }

    private Path scriptPath(String id) { return directory.resolve(id + ".js"); }

    private static Entry active(Registry registry) throws IOException {
        if (registry.active() == null) throw new IOException("No custom music source is active.");
        return lookup(registry, registry.active());
    }

    private static Entry lookup(Registry registry, String id) throws IOException {
        var entry = registry.entries().get(id);
        if (entry == null) throw new IOException("Custom music source is not installed.");
        return entry;
    }

    private static List<String> supportedQualities(Entry entry, String platform) throws IOException {
        var supported = platform == null ? null : entry.qualities().get(platform);
        if (supported == null) throw new IOException("The custom source does not resolve this music platform.");
        return supported;
    }

    private static String quality(Entry entry, String platform, JsonObject music) throws IOException {
        var supported = supportedQualities(entry, platform);
        var qualities = music.get("_types") instanceof JsonObject types ? types : new JsonObject();
        var listed = music.get("types") instanceof JsonArray types ? types : new JsonArray();
        for (String quality : supported) {
            if (qualities.get(quality) instanceof JsonObject) return quality;
            for (var row : listed) {
                if (row instanceof JsonObject type && quality.equals(string(type.get("type")))) return quality;
            }
        }
        return supported.getFirst();
    }

    private Registry readRegistry() throws IOException {
        var entries = new LinkedHashMap<String, Entry>();
        var file = directory.resolve("sources.json");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return new Registry(null, entries);
        var root = object(parse(decode(readFile(file, MAX_REGISTRY_BYTES))));
        var rows = root.get("sources");
        if (rows == null || !rows.isJsonArray() || rows.getAsJsonArray().size() > MAX_SCRIPTS) throw corrupt();
        for (var row : rows.getAsJsonArray()) {
            var item = object(row);
            String id = string(item.get("id"));
            String name = string(item.get("name"));
            String description = string(item.get("description"));
            if (id == null || !ID.matcher(id).matches() || name == null || description == null || entries.containsKey(id)) throw corrupt();
            Map<String, List<String>> qualities = new LinkedHashMap<>();
            for (var pair : object(item.get("platforms")).entrySet()) {
                if (!PLATFORM.matcher(pair.getKey()).matches()) throw corrupt();
                var value = pair.getValue();
                var list = new ArrayList<String>();
                if (value instanceof JsonArray array) {
                    if (array.isEmpty() || array.size() > QUALITIES.size()) throw corrupt();
                    for (var itemQuality : array) {
                        String quality = string(itemQuality);
                        if (quality == null || !QUALITIES.contains(quality) || list.contains(quality)) throw corrupt();
                        list.add(quality);
                    }
                } else {
                    String quality = string(value);
                    if (quality == null || !QUALITIES.contains(quality)) throw corrupt();
                    list.add(quality);
                }
                qualities.put(pair.getKey(), QUALITIES.stream().filter(list::contains).toList());
            }
            boolean initialized = !qualities.isEmpty();
            if (!initialized && !bool(item.get("pending"))) throw corrupt();
            entries.put(id, new Entry(new Source(id, name, description, initialized && bool(item.get("searchable")),
                    LxCatalog.supports(qualities.keySet()), initialized, bool(item.get("disabled"))), Map.copyOf(qualities)));
        }
        String active = string(root.get("active"));
        if (active != null) {
            var entry = entries.get(active);
            if (entry == null || !entry.source().initialized() || entry.source().disabled()) throw corrupt();
        }
        return new Registry(active, entries);
    }

    private void writeRegistry(Registry registry) throws IOException {
        var root = new JsonObject();
        root.addProperty("active", registry.active());
        var rows = new JsonArray();
        for (var entry : registry.entries().values()) {
            var row = new JsonObject();
            row.addProperty("id", entry.source().id());
            row.addProperty("name", entry.source().name());
            row.addProperty("description", entry.source().description());
            row.addProperty("searchable", entry.source().searchable());
            if (!entry.source().initialized()) row.addProperty("pending", true);
            if (entry.source().disabled()) row.addProperty("disabled", true);
            var platforms = new JsonObject();
            entry.qualities().forEach((platform, qualities) -> {
                var values = new JsonArray();
                qualities.forEach(values::add);
                platforms.add(platform, values);
            });
            row.add("platforms", platforms);
            rows.add(row);
        }
        root.add("sources", rows);
        byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_REGISTRY_BYTES) throw new IOException("Custom music source registry is too large.");
        atomicWrite(directory.resolve("sources.json"), bytes);
    }

    private static IOException corrupt() { return new IOException("Invalid custom music source registry."); }

    private static JsonObject header(String script, String filename) {
        var data = new JsonObject();
        data.addProperty("name", clean(filename.replaceFirst("(?i)\\.js$", ""), 80));
        for (String key : List.of("description", "author", "homepage", "version")) data.addProperty(key, "");
        String start = script.stripLeading();
        int end = start.indexOf("*/");
        if (start.startsWith("/*") && end >= 0 && end <= 4096) {
            var matcher = TAG.matcher(start.substring(2, end));
            while (matcher.find()) data.addProperty(matcher.group(1), clean(matcher.group(2), 180));
        }
        if (data.get("name").getAsString().isBlank()) data.addProperty("name", "Custom source");
        return data;
    }

    private static String clean(String value, int limit) {
        String stripped = value.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        return stripped.length() <= limit ? stripped : stripped.substring(0, limit);
    }

    private static byte[] readFile(Path path, int max) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Custom source file is missing or not a regular file.");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(max + 1);
            if (bytes.length > max) throw new IOException("Custom source file exceeds its size limit.");
            return bytes;
        }
    }

    static String decode(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        return text.startsWith("\ufeff") ? text.substring(1) : text;
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(directory, ".lx-", ".tmp");
        try {
            Files.write(temp, bytes);
            try { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }

    static String string(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString() ? element.getAsString() : null;
    }

    static JsonObject object(JsonElement value) throws IOException {
        if (value == null || !value.isJsonObject()) throw new IOException("Expected a JSON object in custom source data.");
        return value.getAsJsonObject();
    }

    private static boolean bool(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean() && element.getAsBoolean();
    }

    private static boolean contains(JsonElement arr, String value) {
        if (arr == null || !arr.isJsonArray()) return false;
        for (var item : arr.getAsJsonArray()) if (value.equals(string(item))) return true;
        return false;
    }

    static JsonElement parse(String text) throws IOException { return parse(text, 4096); }

    static JsonElement parse(String text, int maxNodes) throws IOException {
        try (var reader = new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            var value = parse(reader, 0, new int[] { maxNodes });
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Unexpected trailing custom source JSON data.");
            return value;
        } catch (IllegalStateException | NumberFormatException e) { throw new IOException("Invalid custom source JSON.", e); }
    }

    private static JsonElement parse(JsonReader reader, int depth, int[] budget) throws IOException {
        if (depth > 16 || --budget[0] < 0) throw new IOException("Custom source JSON is too complex.");
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                var object = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (object.has(key)) throw new IOException("Duplicate custom source JSON key.");
                    object.add(key, parse(reader, depth + 1, budget));
                }
                reader.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                var array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) array.add(parse(reader, depth + 1, budget));
                reader.endArray();
                yield array;
            }
            case STRING -> new JsonPrimitive(reader.nextString());
            case NUMBER -> {
                String number = reader.nextString();
                if (number.length() > 64 || !Double.isFinite(Double.parseDouble(number))) throw new IOException("Invalid custom source JSON number.");
                yield new JsonPrimitive(new BigDecimal(number));
            }
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> { reader.nextNull(); yield JsonNull.INSTANCE; }
            default -> throw new IOException("Invalid custom source JSON.");
        };
    }
}
