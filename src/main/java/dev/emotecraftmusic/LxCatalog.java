package dev.emotecraftmusic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static dev.emotecraftmusic.CustomMusicSources.string;

/** Searches public song metadata only. Playback URLs are always supplied by the user's LX script. */
final class LxCatalog {
    record Song(String platform, JsonObject info, String title) {}
    @FunctionalInterface interface Fetch { byte[] get(URI uri) throws IOException, InterruptedException; }
    private static final List<String> PLATFORMS = List.of("kw", "kg", "tx");
    private static final int PAGE_SIZE = 10;
    private static final int MAX_RESPONSE = 768 * 1024;
    private static final int REQUEST_SECONDS = 7;
    private static final HttpClient HTTP = HttpBytes.client(HttpClient.Redirect.NEVER);

    private LxCatalog() {}

    static boolean supports(Set<String> platforms) { return PLATFORMS.stream().anyMatch(platforms::contains); }

    static List<Song> search(Set<String> platforms, String query) throws IOException, InterruptedException {
        return search(platforms, query, 0, PAGE_SIZE, uri -> HttpBytes.get(HTTP, uri, MAX_RESPONSE, REQUEST_SECONDS));
    }

    static List<Song> searchAlternatives(Set<String> platforms, String query) throws IOException, InterruptedException {
        return search(platforms, query, 0, 25, uri -> HttpBytes.get(HTTP, uri, MAX_RESPONSE, REQUEST_SECONDS));
    }

    static List<Song> search(Set<String> platforms, String query, Fetch fetch) throws IOException, InterruptedException {
        return search(platforms, query, 0, PAGE_SIZE, fetch);
    }

    static List<Song> searchPage(Set<String> platforms, String query, int page) throws IOException, InterruptedException {
        return search(platforms, query, page, PAGE_SIZE, uri -> HttpBytes.get(HTTP, uri, MAX_RESPONSE, REQUEST_SECONDS));
    }

    static List<Song> search(Set<String> platforms, String query, int pageIndex, int limit, Fetch fetch) throws IOException, InterruptedException {
        var enabled = PLATFORMS.stream().filter(platforms::contains).toList();
        if (enabled.isEmpty()) throw new MusicText.Failure("emotecraft_music.source.catalog_unsupported");
        String keyword = URLEncoder.encode(query, StandardCharsets.UTF_8);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<List<Song>>>();
            for (String platform : enabled) jobs.add(pool.submit(() -> {
                byte[] body = fetch.get(endpoint(platform, keyword, pageIndex, limit));
                if (body.length > MAX_RESPONSE) throw invalid();
                return decode(platform, CustomMusicSources.decode(body), limit);
            }));
            var pages = new ArrayList<List<Song>>();
            boolean failed = false;
            try {
                for (var job : jobs) {
                    try { pages.add(job.get()); }
                    catch (ExecutionException e) {
                        if (e.getCause() instanceof IOException) failed = true;
                        else if (e.getCause() instanceof InterruptedException stopped) throw stopped;
                        else throw new IOException("Catalog worker failed", e.getCause());
                    }
                }
            } finally { jobs.forEach(job -> job.cancel(true)); }
            var results = new ArrayList<Song>(enabled.size() * limit);
            for (int row = 0; row < limit; row++) {
                for (var page : pages) if (row < page.size()) results.add(page.get(row));
            }
            if (results.isEmpty() && failed) throw new MusicText.Failure("emotecraft_music.source.catalog_unavailable");
            return List.copyOf(results);
        }
    }

    static String matchQuery(JsonObject info) {
        String name = string(info.get("name"));
        String singer = string(info.get("singer"));
        if (name == null || singer == null || normalized(name).isEmpty() || singers(info).isEmpty()
                || seconds(info) < 0) return null;
        String query = name.strip() + " " + singer.strip();
        return query.length() <= 360 ? query : null;
    }

    static boolean sameRecording(JsonObject first, JsonObject second) {
        String title = normalized(string(first.get("name")));
        int firstSeconds = seconds(first);
        int secondSeconds = seconds(second);
        var artists = singers(first);
        return !title.isEmpty() && title.equals(normalized(string(second.get("name"))))
                && !artists.isEmpty() && artists.equals(singers(second))
                && firstSeconds >= 0 && secondSeconds >= 0 && Math.abs(firstSeconds - secondSeconds) <= 5;
    }

    // Text matching is useful for finding metadata, but not proof that two audio streams are the same recording.
    static boolean samePlaybackRecording(JsonObject first, JsonObject second) {
        String code = recordingCode(first);
        return code != null && code.equals(recordingCode(second)) && sameRecording(first, second);
    }

    static String recordingCode(JsonObject info) {
        String code = null;
        JsonObject meta = info.get("meta") instanceof JsonObject object ? object : new JsonObject();
        for (var fields : List.of(info, meta)) {
            for (String key : List.of("isrc", "ISRC")) {
                String raw = string(fields.get(key));
                if (raw == null || raw.isBlank()) continue;
                String value = raw.strip().toUpperCase(Locale.ROOT);
                if (value.matches("[A-Z]{2}-[A-Z0-9]{3}-[0-9]{2}-[0-9]{5}")) value = value.replace("-", "");
                if (!value.matches("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}") || (code != null && !code.equals(value))) return null;
                code = value;
            }
        }
        return code;
    }

    private static String normalized(String text) {
        return text == null ? "" : java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static Set<String> singers(JsonObject info) {
        String singer = string(info.get("singer"));
        if (singer == null) return Set.of();
        var artists = new HashSet<String>();
        for (String item : singer.split("[/、,，;＆&]")) {
            String artist = normalized(item);
            if (!artist.isEmpty()) artists.add(artist);
        }
        return artists;
    }

    private static int seconds(JsonObject info) {
        String interval = string(info.get("interval"));
        if (interval == null || !interval.matches("[0-9]{1,4}:[0-5][0-9]")) return -1;
        int colon = interval.indexOf(':');
        return Integer.parseInt(interval.substring(0, colon)) * 60 + Integer.parseInt(interval.substring(colon + 1));
    }

    private static URI endpoint(String platform, String query, int page, int limit) {
        return URI.create(switch (platform) {
            case "kw" -> "https://search.kuwo.cn/r.s?client=kt&pn=" + page + "&rn=" + limit
                    + "&ft=music&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1&all=" + query;
            case "kg" -> "https://songsearch.kugou.com/song_search_v2?platform=WebFilter&page=" + (page + 1) + "&pagesize=" + limit + "&keyword=" + query;
            case "tx" -> "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=" + (page + 1) + "&n=" + limit + "&w=" + query;
            default -> throw new IllegalArgumentException("Unknown catalog");
        });
    }

    static List<Song> decode(String platform, String body) throws IOException {
        return decode(platform, body, PAGE_SIZE);
    }

    private static List<Song> decode(String platform, String body, int limit) throws IOException {
        var root = CustomMusicSources.object(CustomMusicSources.parse(body, 60_000));
        JsonElement rows = switch (platform) {
            case "kw" -> {
                var listed = root.get("abslist");
                if (listed == null && "0".equals(scalar(root, "TOTAL"))) yield new JsonArray();
                yield listed;
            }
            case "kg" -> {
                if (!"1".equals(scalar(root, "status"))) throw invalid();
                yield child(root, "data").get("lists");
            }
            case "tx" -> {
                if (!"0".equals(scalar(root, "code"))) throw invalid();
                yield child(child(root, "data"), "song").get("list");
            }
            default -> throw invalid();
        };
        if (!(rows instanceof JsonArray array)) throw invalid();
        var results = new ArrayList<Song>();
        var seen = new HashSet<String>();
        for (var item : array) {
            if (!(item instanceof JsonObject row)) continue;
            Song song = switch (platform) {
                case "kw" -> kuwo(row);
                case "kg" -> kugou(row);
                default -> qq(row);
            };
            if (song != null && seen.add(string(song.info().get("id")))) results.add(song);
            if (results.size() == limit) break;
        }
        if (results.isEmpty() && !array.isEmpty()) throw invalid();
        return List.copyOf(results);
    }

    private static Song kuwo(JsonObject row) {
        String rid = scalar(row, "MUSICRID");
        if (rid == null || !rid.matches("MUSIC_[0-9]{1,24}")) return null;
        var meta = metadata(new JsonPrimitive(rid.substring(6)), row, "ALBUM", "ALBUMID");
        String formats = text(row, "MINFO");
        for (String format : formats.split(";")) {
            if (format.contains("bitrate:128,")) addQuality(meta, "128k", "");
            if (format.contains("bitrate:320,")) addQuality(meta, "320k", "");
            if (format.contains("format:flac,")) addQuality(meta, "flac", "");
        }
        return song("kw", meta, text(row, "SONGNAME"), text(row, "ARTIST"), scalar(row, "DURATION"), "");
    }

    private static Song kugou(JsonObject row) {
        var id = identity(row, "Audioid");
        String hash = scalar(row, "FileHash");
        if (id == null || hash == null || !hash.matches("(?i)[0-9a-f]{32}")) return null;
        var meta = metadata(id, row, "AlbumName", "AlbumID");
        meta.addProperty("hash", hash);
        copy(row, meta, "MixSongID", "albumAudioId");
        String cover = scalar(row, "AlbumImage");
        if (cover == null || cover.isBlank()) cover = scalar(row, "Image");
        if (cover != null && cover.length() <= 1024) meta.addProperty("picUrl", cover.replace("{size}", "240"));
        addQuality(meta, "128k", hash);
        hashQuality(row, meta, "HQFileHash", "320k");
        hashQuality(row, meta, "SQFileHash", "flac");
        hashQuality(row, meta, "ResFileHash", "flac24bit");
        return song("kg", meta, text(row, "SongName"), text(row, "SingerName"), scalar(row, "Duration"), hash);
    }

    private static Song qq(JsonObject row) {
        var id = identity(row, "songmid");
        if (id == null) return null;
        var meta = metadata(id, row, "albumname", "albumid");
        copy(row, meta, "songid", "id");
        copy(row, meta, "albummid", "albumMid");
        String media = scalar(row, "strMediaMid");
        if (media == null || media.isBlank()) media = scalar(row, "media_mid");
        if (media != null) meta.addProperty("strMediaMid", media);
        if (positive(row, "size128")) addQuality(meta, "128k", "");
        if (positive(row, "size320")) addQuality(meta, "320k", "");
        if (positive(row, "sizeflac")) addQuality(meta, "flac", "");
        var singers = new ArrayList<String>();
        if (row.get("singer") instanceof JsonArray array) for (var item : array) {
            if (singers.size() == 8) break;
            if (item instanceof JsonObject singer) {
                String name = text(singer, "name");
                if (!name.isBlank()) singers.add(name);
            }
        }
        return song("tx", meta, text(row, "songname"), String.join(" / ", singers), scalar(row, "interval"), "");
    }

    private static Song song(String platform, JsonObject meta, String name, String singer, String seconds, String variant) {
        if (name.isBlank()) return null;
        String songId = meta.get("songId").getAsString();
        var music = new JsonObject();
        music.addProperty("id", variant.isEmpty() ? platform + "_" + songId : songId + "_" + variant);
        music.addProperty("name", name);
        music.addProperty("singer", singer);
        music.addProperty("source", platform);
        music.addProperty("interval", interval(seconds));
        music.add("meta", meta);
        String provider = switch (platform) { case "kw" -> "Kuwo"; case "kg" -> "Kugou"; default -> "QQ Music"; };
        String title = name + (singer.isBlank() ? "" : " — " + singer) + " · " + provider;
        return new Song(platform, music, title);
    }

    private static JsonObject metadata(JsonPrimitive id, JsonObject row, String album, String albumId) {
        var meta = new JsonObject();
        meta.add("songId", id);
        meta.addProperty("albumName", text(row, album));
        copy(row, meta, albumId, "albumId");
        String code = recordingCode(row);
        if (code != null) meta.addProperty("isrc", code);
        meta.add("qualitys", new JsonArray());
        meta.add("_qualitys", new JsonObject());
        return meta;
    }

    private static void addQuality(JsonObject meta, String type, String hash) {
        var byType = meta.getAsJsonObject("_qualitys");
        if (byType.has(type)) return;
        var attributes = new JsonObject();
        if (!hash.isEmpty()) attributes.addProperty("hash", hash);
        byType.add(type, attributes);
        var quality = attributes.deepCopy();
        quality.addProperty("type", type);
        meta.getAsJsonArray("qualitys").add(quality);
    }

    private static void hashQuality(JsonObject row, JsonObject meta, String field, String type) {
        String hash = scalar(row, field);
        if (hash != null && hash.matches("(?i)[0-9a-f]{32}")) addQuality(meta, type, hash);
    }

    private static String interval(String seconds) {
        try {
            if (seconds == null) return null;
            int duration = Integer.parseInt(seconds);
            return duration < 0 ? null : String.format(Locale.ROOT, "%02d:%02d", duration / 60, duration % 60);
        } catch (NumberFormatException e) { return null; }
    }

    private static boolean positive(JsonObject row, String field) {
        try { return Long.parseLong(scalar(row, field)) > 0; }
        catch (NumberFormatException e) { return false; }
    }

    private static void copy(JsonObject from, JsonObject to, String source, String target) {
        var value = identity(from, source);
        if (value != null) to.add(target, value);
    }

    private static JsonPrimitive identity(JsonObject row, String key) {
        var value = row.get(key);
        String text = scalar(row, key);
        return text == null || text.isBlank() || text.length() > 128 ? null : value.getAsJsonPrimitive();
    }

    private static String scalar(JsonObject row, String key) {
        return row.get(key) instanceof JsonPrimitive p && (p.isString() || p.isNumber()) ? p.getAsString() : null;
    }

    private static String text(JsonObject row, String key) {
        String value = string(row.get(key));
        if (value == null) return "";
        value = value.replaceAll("(?i)</?em>", "").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&apos;", "'").replace("&amp;", "&").replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        return value.length() <= 180 ? value : value.substring(0, 180);
    }

    private static JsonObject child(JsonObject row, String key) throws IOException {
        return CustomMusicSources.object(row.get(key));
    }

    private static IOException invalid() { return new IOException("Unexpected catalog response"); }
}
