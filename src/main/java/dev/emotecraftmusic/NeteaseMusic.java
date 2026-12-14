package dev.emotecraftmusic;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;
import org.slf4j.LoggerFactory;

/** Built-in provider. Does not read or modify the custom source registry. */
final class NeteaseMusic implements AutoCloseable {
    private static final String EXPIRED = "emotecraft_music.netease.expired";
    private static final int MAX_RESPONSE = 256 * 1024;
    private static final String RESOURCE = "/emotecraftmusic/runtime/netease/netease-runtime.zip";
    private final RuntimeSetup runtime;
    private final NeteaseSessionStore sessionStore;
    private Path workerRoot;
    private boolean closed;

    private volatile Session session;
    record Account(String id, String name, String avatar) {
        String displayName() { return name.isBlank() ? id : name; }
    }
    record Qr(String key, int size, String bits) {}
    record Poll(int code, Session session) {}
    static final class LoginAttempt {
        final Qr qr;
        private volatile String confirmedCookie;

        LoginAttempt(Qr qr) { this.qr = qr; }
        boolean confirmed() { return confirmedCookie != null; }
    }
    @FunctionalInterface interface LoginRequest {
        JsonElement run(String action, String value, String cookie, int offset) throws IOException, InterruptedException;
    }
    record Playlist(String id, String name, int count, String cover) {}
    static final int PLAYLIST_PAGE_SIZE = 30;
    record Page(List<Playlist> rows, boolean more) {
        Page { rows = List.copyOf(rows); }

        Page append(Page page) {
            var merged = new java.util.LinkedHashMap<String, Playlist>();
            for (var row : rows) merged.put(row.id(), row);
            int before = merged.size();
            for (var row : page.rows) merged.putIfAbsent(row.id(), row);
            return new Page(List.copyOf(merged.values()), merged.size() > before && page.more);
        }
    }
    static final class Session {
        private final Account account;
        private final String cookie;
        Session(Account account, String cookie) { this.account = account; this.cookie = cookie; }
    }

    Account account() { var current = session; return current == null ? null : current.account; }
    synchronized void restoreSession() throws IOException {
        if (closed || session != null || !supported()) return;
        byte[] bytes = sessionStore.read();
        if (bytes == null) return;
        try {
            var saved = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            String id = field(saved, "uid"), name = display(field(saved, "name")), cookie = field(saved, "cookie");
            String avatar = field(saved, "avatar");
            if (!id.matches("[0-9]{1,24}") || name.length() > 180 || avatar.length() > 2048 || !validCookie(cookie)) {
                throw new IOException("Invalid saved NetEase login");
            }
            session = new Session(new Account(id, name, avatar), cookie);
        } catch (RuntimeException e) { throw new IOException("Invalid saved NetEase login"); }
        finally { Arrays.fill(bytes, (byte) 0); }
    }

    synchronized void signIn(Session value) throws IOException {
        if (closed) throw new IOException("NetEase runtime is closed");
        session = java.util.Objects.requireNonNull(value);
        var saved = new JsonObject();
        saved.addProperty("uid", value.account.id());
        saved.addProperty("name", value.account.name());
        saved.addProperty("avatar", value.account.avatar());
        saved.addProperty("cookie", value.cookie);
        byte[] bytes = saved.toString().getBytes(StandardCharsets.UTF_8);
        try { sessionStore.write(bytes); }
        finally { Arrays.fill(bytes, (byte) 0); }
    }

    synchronized Session signOut() throws IOException {
        // Do not report success if the saved login would reappear next launch.
        sessionStore.clear();
        var current = session;
        session = null;
        return current;
    }

    synchronized void invalidateSession(Session current) {
        if (session != current) return;
        session = null;
        try { sessionStore.clear(); }
        catch (IOException e) { LoggerFactory.getLogger("Emotecraft Music").warn("Could not remove expired NetEase login file"); }
    }

    private static boolean validCookie(String cookie) {
        return cookie.length() <= 3 * 4110 && cookie.matches("(?:MUSIC_U|MUSIC_R_T|__csrf)=[^;\\s\\p{Cc}]{1,4096}"
                + "(?:;(?:MUSIC_U|MUSIC_R_T|__csrf)=[^;\\s\\p{Cc}]{1,4096}){0,2}")
                && Arrays.stream(cookie.split(";")).anyMatch(part -> part.startsWith("MUSIC_U="));
    }

    void revoke(Session previous) throws IOException, InterruptedException {
        if (previous != null) request("logout", "", previous.cookie, 0);
    }

    Qr startQr() throws IOException, InterruptedException {
        var result = request("qr-start", "", null, 0).getAsJsonObject();
        String key = field(result, "key"), bits = field(result, "bits");
        int size = result.get("size").getAsInt();
        if (!key.matches("[A-Za-z0-9_-]{1,256}") || size < 21 || size > 81 || bits.length() != size * size
                || !bits.matches("[01]+")) throw invalidResponse();
        return new Qr(key, size, bits);
    }

    Poll poll(LoginAttempt attempt) throws IOException, InterruptedException {
        return poll(attempt, this::request);
    }

    static Poll poll(LoginAttempt attempt, LoginRequest request) throws IOException, InterruptedException {
        String cookie = attempt.confirmedCookie;
        if (cookie == null) {
            var result = request.run("qr-check", attempt.qr.key(), null, 0).getAsJsonObject();
            int code = result.get("code").getAsInt();
            if (code != 803) return new Poll(code, null);
            cookie = field(result, "token");
            if (!validCookie(cookie)) throw new MusicText.Failure("emotecraft_music.netease.qr_credentials_missing");
            // Confirmation may consume the QR key. Retry only the profile request from here.
            attempt.confirmedCookie = cookie;
        }
        var result = request.run("account", "", cookie, 0).getAsJsonObject();
        String uid = field(result, "uid");
        if (!uid.matches("[0-9]{1,24}")) throw invalidResponse();
        var account = new Account(uid, display(field(result, "name")), field(result, "avatar"));
        return new Poll(803, new Session(account, cookie));
    }

    Page playlists(int offset) throws IOException, InterruptedException {
        var current = requiredSession();
        return readPlaylists(accountRequest("playlists", current.account.id(), current, offset));
    }

    Page searchPlaylists(String query, int offset) throws IOException, InterruptedException {
        if (query.isBlank() || query.length() > SearchHistory.MAX_QUERY_LENGTH) return new Page(List.of(), false);
        return readPlaylists(request("search-playlists", query, null, offset).getAsJsonObject());
    }

    private static Page readPlaylists(JsonObject result) throws IOException {
        var lists = new ArrayList<Playlist>();
        for (var row : result.getAsJsonArray("rows")) {
            var item = row.getAsJsonObject();
            String id = field(item, "id");
            if (!id.matches("[0-9]{1,24}")) throw invalidResponse();
            lists.add(new Playlist(id, display(field(item, "name")), Math.max(0, item.get("count").getAsInt()), field(item, "cover")));
        }
        return new Page(List.copyOf(lists), result.get("more").getAsBoolean());
    }

    List<TrackSource> playlistSongs(Playlist playlist, int offset, boolean publicPlaylist) throws IOException, InterruptedException {
        var result = publicPlaylist ? request("playlist-songs", playlist.id(), null, offset).getAsJsonObject()
                : accountRequest("playlist-songs", playlist.id(), requiredSession(), offset);
        return readTracks(result.get("rows"));
    }

    List<TrackSource> allPlaylistSongs(Playlist playlist, boolean publicPlaylist) throws IOException, InterruptedException {
        var session = publicPlaylist ? null : requiredSession();
        List<TrackSource> tracks = new ArrayList<>();
        for (int offset = 0; offset < playlist.count(); offset += PLAYLIST_PAGE_SIZE) {
            if (Thread.interrupted()) throw new InterruptedException();
            var result = publicPlaylist ? request("playlist-songs", playlist.id(), null, offset).getAsJsonObject()
                    : accountRequest("playlist-songs", playlist.id(), session, offset);
            tracks.addAll(readTracks(result.get("rows")));
        }
        return List.copyOf(tracks);
    }

    private Session requiredSession() throws IOException {
        var current = session;
        if (current == null) throw expired();
        return current;
    }

    private JsonObject accountRequest(String action, String value, Session current, int offset) throws IOException, InterruptedException {
        return requestWithSession(action, value, current, offset).getAsJsonObject();
    }

    private JsonElement requestWithSession(String action, String value, Session current, int offset)
            throws IOException, InterruptedException {
        try { return request(action, value, current.cookie, offset); }
        catch (MusicText.Failure e) {
            if (EXPIRED.equals(e.getMessage())) invalidateSession(current);
            throw e;
        }
    }

    private static String field(JsonObject object, String key) { return OnlineTrackDetails.field(object, key); }
    private static String display(String value) { return value.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip(); }
    private static MusicText.Failure expired() { return new MusicText.Failure(EXPIRED); }

    NeteaseMusic(Path config) {
        this(config, new RuntimeSetup(config.resolve("runtime")));
    }

    NeteaseMusic(Path config, RuntimeSetup runtime) {
        sessionStore = new NeteaseSessionStore(config.toAbsolutePath().resolve("netease-session.dat"));
        this.runtime = runtime;
    }

    static boolean supported() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        return os.startsWith("windows") && ("amd64".equalsIgnoreCase(arch) || "x86_64".equalsIgnoreCase(arch));
    }

    boolean verifyRuntime() throws IOException, InterruptedException { return request("verify", "").getAsBoolean(); }

    List<TrackSource> search(String query) throws IOException, InterruptedException {
        return searchPage(query, 0).rows();
    }

    SongPage searchPage(String query, int offset) throws IOException, InterruptedException {
        if (query.isBlank() || query.length() > SearchHistory.MAX_QUERY_LENGTH) return SongPage.EMPTY;
        var current = session;
        var result = (current == null ? request("search", query, null, offset)
                : requestWithSession("search", query, current, offset)).getAsJsonObject();
        return new SongPage(readTracks(result.get("rows")), result.get("next").getAsInt());
    }

    private static List<TrackSource> readTracks(JsonElement response) throws IOException {
        if (!response.isJsonArray() || response.getAsJsonArray().size() > 30) throw invalidResponse();
        var tracks = new ArrayList<TrackSource>();
        for (var row : response.getAsJsonArray()) {
            if (!(row instanceof JsonObject info)) throw invalidResponse();
            String id = OnlineTrackDetails.field(info, "songId");
            String name = OnlineTrackDetails.field(info, "name");
            if (!id.matches("[0-9]{1,24}") || name.isBlank()) throw invalidResponse();
            String singer = OnlineTrackDetails.field(info, "singer");
            tracks.add(new TrackSource(TrackSource.Kind.NETEASE_ONLINE, info.toString(),
                    singer.isBlank() ? name : name + " — " + singer));
        }
        return List.copyOf(tracks);
    }

    static JsonObject trackInfo(TrackSource source) throws IOException {
        try {
            var info = JsonParser.parseString(source.value()).getAsJsonObject();
            String id = OnlineTrackDetails.field(info, "songId");
            if (!id.matches("[0-9]{1,24}")) throw invalidResponse();
            info.addProperty("songmid", id);
            return info;
        } catch (RuntimeException e) { throw invalidResponse(); }
    }

    OnlineTrackDetails.Lyrics lyrics(String id) throws IOException, InterruptedException {
        var result = request("lyric", id);
        if (!result.isJsonObject()) throw invalidResponse();
        return OnlineTrackDetails.neteaseLyrics(result.getAsJsonObject());
    }

    URI resolve(TrackSource source) throws IOException, InterruptedException {
        var result = request("resolve", OnlineTrackDetails.field(trackInfo(source), "songId"));
        if (!result.isJsonPrimitive() || !result.getAsJsonPrimitive().isString()) throw invalidResponse();
        String url = result.getAsString();
        if (url.isBlank()) throw new MusicText.Failure("emotecraft_music.netease.unplayable");
        return LxScriptRuntime.mediaUri(url);
    }

    private JsonElement request(String action, String value) throws IOException, InterruptedException {
        var current = session;
        return current == null || action.equals("verify") ? request(action, value, null, 0)
                : requestWithSession(action, value, current, 0);
    }

    private JsonElement request(String action, String value, String token, int offset) throws IOException, InterruptedException {
        if (!supported()) throw new MusicText.Failure("emotecraft_music.netease.unsupported");
        String node;
        try { node = runtime.executable(RuntimeSetup.Tool.NODE); }
        catch (IOException e) { throw new MusicText.Failure(e, "emotecraft_music.source.script_runtime"); }
        Process process = null;
        try {
            Path root = workerRoot();
            var builder = new ProcessBuilder(node, root.resolve("netease-worker.cjs").toString())
                    .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().keySet().removeIf(key -> key.toUpperCase(java.util.Locale.ROOT).startsWith("NODE_")
                    || key.toUpperCase(java.util.Locale.ROOT).startsWith("DOTENV_") || key.equalsIgnoreCase("ENABLE_RANDOM_CN_IP"));
            for (String key : List.of("TEMP", "TMP", "TMPDIR")) builder.environment().put(key, root.toString());
            process = builder.start();
            var running = process;
            var read = new FutureTask<>(() -> {
                try (var out = running.getInputStream()) { return out.readNBytes(MAX_RESPONSE + 1); }
            });
            Thread.startVirtualThread(read);
            var input = new JsonObject();
            input.addProperty("action", action);
            input.addProperty("value", value);
            input.addProperty("offset", offset);
            if (token != null) input.addProperty("session", token);
            try (var out = process.getOutputStream()) { out.write(input.toString().getBytes(StandardCharsets.UTF_8)); }
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new MusicText.Failure("emotecraft_music.error.request_timeout");
            if (process.exitValue() != 0) throw invalidResponse();
            byte[] answer = read.get();
            if (answer.length > MAX_RESPONSE) throw invalidResponse();
            var response = JsonParser.parseString(new String(answer, StandardCharsets.UTF_8)).getAsJsonObject();
            if ("timeout".equals(OnlineTrackDetails.field(response, "error"))) {
                throw new MusicText.Failure("emotecraft_music.error.request_timeout");
            }
            if ("expired".equals(field(response, "error"))) throw expired();
            var result = response.get("result");
            if (result == null || result.isJsonNull()) throw invalidResponse();
            return result;
        } catch (MusicText.Failure e) { throw e; }
        catch (IOException | RuntimeException | ExecutionException e) {
            throw new MusicText.Failure(e, "emotecraft_music.netease.unavailable");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private synchronized Path workerRoot() throws IOException {
        if (closed) throw new IOException("NetEase runtime is closed");
        if (workerRoot != null) return workerRoot;
        Path staging = Files.createTempDirectory("emusic-wy-");
        try (var input = NeteaseMusic.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing bundled NetEase runtime");
            try (var zip = new ZipInputStream(input)) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    Path target = staging.resolve(entry.getName()).normalize();
                    if (!target.startsWith(staging)) throw new IOException("Invalid bundled path");
                    if (entry.isDirectory()) Files.createDirectories(target);
                    else {
                        Files.createDirectories(target.getParent());
                        Files.copy(zip, target);
                    }
                }
            }
            if (!Files.isRegularFile(staging.resolve("netease-worker.cjs"))) throw new IOException("Missing NetEase worker");
            // Upstream request.js expects an anonymous token file even when no token is supplied.
            Files.createFile(staging.resolve("anonymous_token"));
            return workerRoot = staging;
        } finally {
            if (workerRoot == null) deleteTree(staging);
        }
    }

    @Override public synchronized void close() {
        closed = true;
        session = null;
        if (workerRoot != null) deleteTree(workerRoot);
        workerRoot = null;
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    private static MusicText.Failure invalidResponse() { return new MusicText.Failure("emotecraft_music.netease.unavailable"); }
}
