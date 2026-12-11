package dev.emotecraftmusic;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;

/** Public song metadata, independent of the custom script's audio resolver. */
final class OnlineTrackDetails {
    static final int COVER_SIZE = 128;
    private static final int MAX_TEXT = 256 * 1024, MAX_IMAGE = 2 * 1024 * 1024;
    private static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
    record Track(String platform, JsonObject info, boolean builtIn) {
        Track(String platform, JsonObject info) { this(platform, info, false); }
    }

    private OnlineTrackDetails() {}

    static Track track(TrackSource source) throws IOException {
        if (source.kind() == TrackSource.Kind.NETEASE_ONLINE) return new Track("wy", NeteaseMusic.trackInfo(source), true);
        var payload = CustomMusicSources.payload(source.value());
        return new Track(payload.platform(), LxPlaylist.playbackInfo(payload.platform(), payload.musicInfo()));
    }

    record Lyrics(TimedLyrics timed, List<String> plain) {
        boolean empty() { return timed.lines().isEmpty() && plain.isEmpty(); }
    }

    static TimedLyrics lyrics(Track track, NeteaseMusic netease) throws InterruptedException {
        try { return loadLyrics(track, netease).timed(); }
        catch (IOException | IllegalArgumentException e) { return TimedLyrics.parse(""); }
    }

    static Lyrics loadLyrics(Track track, NeteaseMusic netease) throws IOException, InterruptedException {
        if (track.builtIn()) return netease.lyrics(field(track.info(), "songmid"));
        var embedded = lyricText(field(track.info(), "lyric"), field(track.info(), "tlyric"));
        if (!embedded.empty()) return embedded;
        String lyricUrl = field(track.info(), "lrcUrl");
        IOException linkFailure = null;
        if (!lyricUrl.isBlank()) {
            try {
                var linked = lyricText(text(lyricUrl), "");
                if (!linked.empty()) return linked;
            } catch (IOException e) { linkFailure = e; }
        }
        if (track.platform().equals("wy")) return neteaseLyrics(track);
        var timed = switch (track.platform()) {
            case "kw" -> kuwoLyrics(track);
            case "tx" -> qqLyrics(track);
            case "kg" -> kugouLyrics(track);
            default -> TimedLyrics.parse("");
        };
        if (timed.lines().isEmpty() && linkFailure != null) throw linkFailure;
        return new Lyrics(timed, List.of());
    }

    static Lyrics loadLyrics(TrackSource source, Track track, AudioSources sources) throws IOException, InterruptedException {
        if (source.kind() == TrackSource.Kind.SOURCE && track.platform().equals("local")) {
            var result = sources.custom().localLyrics(source.value());
            if (result != null) return lyricText(field(result, "lyric"), field(result, "tlyric"));
        }
        return loadLyrics(track, sources.netease());
    }

    static TimedLyrics lyrics(TrackSource source, Track track, AudioSources sources) throws InterruptedException {
        try { return loadLyrics(source, track, sources).timed(); }
        catch (IOException | IllegalArgumentException e) { return TimedLyrics.parse(""); }
    }

    private static Lyrics lyricText(String lrc, String translation) {
        var timed = TimedLyrics.parse(lrc, translation);
        if (!timed.lines().isEmpty()) return new Lyrics(timed, List.of());
        var plain = lrc.lines().limit(600)
                .map(line -> line.replaceFirst("^(?:\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?])+", "")
                        .replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip())
                .filter(line -> !line.isBlank() && !line.matches("\\[[a-zA-Z]+:.*]"))
                .map(line -> line.substring(0, line.offsetByCodePoints(0, Math.min(300, line.codePointCount(0, line.length())))))
                .toList();
        return new Lyrics(timed, plain);
    }

    private static Lyrics neteaseLyrics(Track track) throws IOException, InterruptedException {
        String id = field(track.info(), "songmid");
        if (!id.matches("[0-9]{1,24}")) return lyricText("", "");
        return neteaseLyrics(json("https://music.163.com/api/song/lyric?id=" + id + "&lv=-1&tv=-1"));
    }

    static Lyrics neteaseLyrics(JsonObject response) throws IOException {
        if (!"200".equals(field(response, "code"))) throw new IOException("Lyrics service returned an error");
        return lyricText(field(object(response, "lrc"), "lyric"), field(object(response, "tlyric"), "lyric"));
    }

    /** Fill legacy LX payloads that contain a song ID but omit display metadata. */
    static Track presentation(Track track) throws InterruptedException {
        if (track.builtIn() || !track.platform().equals("wy")) return track;
        var info = track.info();
        String id = field(info, "songmid");
        if (!id.matches("[0-9]{1,24}")) return track;
        if (!field(info, "name").isBlank() && !field(info, "singer").isBlank()
                && List.of("img", "picUrl", "coverUrl").stream().anyMatch(key -> !field(info, key).isBlank())) return track;
        try {
            var response = json("https://music.163.com/api/song/detail/?id=" + id + "&ids=%5B" + id + "%5D");
            return new Track(track.platform(), mergeNetEasePresentation(info, id, response));
        } catch (IOException | IllegalArgumentException e) {
            return track;
        }
    }

    static JsonObject mergeNetEasePresentation(JsonObject original, String id, JsonObject response) {
        if (!field(response, "code").equals("200")) return original;
        var songs = array(response, "songs");
        if (songs.isEmpty() || !(songs.get(0) instanceof JsonObject song) || !id.equals(field(song, "id"))) return original;
        var info = original.deepCopy();
        addMissing(info, "name", field(song, "name"));
        var artists = new ArrayList<String>();
        for (var row : array(song, "artists")) {
            if (row instanceof JsonObject artist) {
                String name = field(artist, "name").strip();
                if (!name.isEmpty()) artists.add(name);
                if (artists.size() == 12) break;
            }
        }
        addMissing(info, "singer", String.join(" / ", artists));
        var album = object(song, "album");
        addMissing(info, "albumName", field(album, "name"));
        addMissing(info, "coverUrl", field(album, "picUrl"));
        return info;
    }

    private static void addMissing(JsonObject info, String key, String value) {
        if (field(info, key).isBlank() && !value.isBlank()) info.addProperty(key, value);
    }

    static int[] cover(Track track) throws InterruptedException {
        return coverPrepared(presentation(track));
    }

    static int[] coverPrepared(TrackSource source, Track track, AudioSources sources) throws InterruptedException {
        if (source.kind() == TrackSource.Kind.SOURCE && track.platform().equals("local")) {
            try {
                var picture = sources.custom().localPicture(source.value());
                if (picture != null) {
                    var pixels = image(picture.toASCIIString());
                    if (pixels != null) return pixels;
                }
            } catch (IOException ignored) { }
        }
        return coverPrepared(track);
    }

    static int[] coverPrepared(Track track) throws InterruptedException {
        var info = track.info();
        for (String field : new String[]{"img", "picUrl", "coverUrl"}) {
            int[] pixels = image(field(info, field).replace("{size}", "240"));
            if (pixels != null) return pixels;
        }
        try {
            if (track.platform().equals("kw")) return kuwoCover(track);
            if (track.platform().equals("tx")) return qqCover(info);
            if (track.platform().equals("kg")) {
                try {
                    int[] pixels = kugouCover(info);
                    if (pixels != null) return pixels;
                } catch (IOException ignored) { }
                String query = LxCatalog.matchQuery(info);
                if (query == null) return null;
                for (var candidate : LxCatalog.searchAlternatives(Set.of("tx"), query)) {
                    if (LxCatalog.sameRecording(info, candidate.info())) {
                        int[] pixels = qqCover(LxPlaylist.playbackInfo("tx", candidate.info()));
                        if (pixels != null) return pixels;
                    }
                }
            }
        } catch (IOException ignored) { }
        return null;
    }

    private static int[] kugouCover(JsonObject info) throws IOException, InterruptedException {
        String hash = field(info, "hash");
        if (!hash.matches("(?i)[0-9a-f]{32}")) return null;
        String albumAudioId = field(info, "albumAudioId");
        if (!albumAudioId.matches("[0-9]+")) albumAudioId = field(info, "songmid").split("_", 2)[0];
        if (!albumAudioId.matches("[0-9]+") || albumAudioId.equalsIgnoreCase(hash)) return null;

        var resource = new JsonObject();
        resource.addProperty("album_audio_id", albumAudioId);
        resource.addProperty("album_id", field(info, "albumId"));
        resource.addProperty("hash", hash);
        resource.addProperty("id", 0);
        resource.addProperty("name", field(info, "singer") + " - " + field(info, "name") + ".mp3");
        resource.addProperty("type", "audio");
        var resources = new JsonArray();
        resources.add(resource);
        var body = new JsonObject();
        body.addProperty("appid", 1001);
        body.addProperty("area_code", "1");
        body.addProperty("behavior", "play");
        body.addProperty("clientver", "9020");
        body.addProperty("need_hash_offset", 1);
        body.addProperty("relate", 1);
        body.addProperty("token", "");
        body.addProperty("userid", 0);
        body.add("resource", resources);
        var request = HttpRequest.newBuilder(LxScriptRuntime.mediaUri("https://media.store.kugou.com/v1/get_res_privilege"))
                .timeout(Duration.ofSeconds(6)).header("Content-Type", "application/json")
                .header("KG-RC", "1").header("KG-THash", "expand_search_manager.cpp:852736169:451")
                .header("User-Agent", "KuGou2012-9020-ExpandSearchManager")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var result = parse(HttpBytes.read(HTTP, request, MAX_TEXT, 6));
        if (!field(result, "error_code").equals("0")) return null;
        var rows = array(result, "data");
        if (rows.isEmpty() || !(rows.get(0) instanceof JsonObject row)) return null;
        return image(field(object(row, "info"), "image").replace("{size}", "240"));
    }

    private static int[] qqCover(JsonObject info) throws InterruptedException {
        String album = field(info, "albumMid");
        if (!album.matches("[a-zA-Z0-9]{1,64}")) album = field(info, "albumId");
        return album.matches("[a-zA-Z0-9]{1,64}")
                ? image("https://y.gtimg.cn/music/photo_new/T002R300x300M000" + album + ".jpg") : null;
    }

    private static int[] kuwoCover(Track track) throws IOException, InterruptedException {
        String id = field(track.info(), "songmid");
        if (!id.matches("[0-9]{1,24}")) return null;
        String url = text("https://artistpicserver.kuwo.cn/pic.web?corp=kuwo&type=rid_pic&pictype=500&size=500&rid=" + id);
        return image(url.strip());
    }

    private static TimedLyrics kuwoLyrics(Track track) throws IOException, InterruptedException {
        String id = field(track.info(), "songmid");
        if (!id.matches("[0-9]{1,24}")) return TimedLyrics.parse("");
        TimedLyrics web = TimedLyrics.parse("");
        String mobile = "https://mlyric.kuwo.cn/mobi.s?f=web&type=lyric&rid=" + id + "&encode=utf8&lrcx=";
        try {
            var response = json("https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" + id + "&format=json");
            web = kuwoLyrics(object(response, "data"));
            if (hasTranslation(web)) return web;
        } catch (IOException ignored) { }
        try {
            var enhanced = decodeKuwoLyrics(get(mobile + "1", MAX_TEXT));
            if (hasTranslation(enhanced) || (web.lines().isEmpty() && !enhanced.lines().isEmpty())) return enhanced;
        } catch (IOException ignored) { }
        return web.lines().isEmpty() ? decodeKuwoLyrics(get(mobile + "0", MAX_TEXT)) : web;
    }

    private static final Pattern WORD_TAG = Pattern.compile("<-?\\d+,-?\\d+(?:,-?\\d+)?>");
    private static final Pattern KUWO_ROW = Pattern.compile("^(\\[\\d{1,3}:[0-5]\\d(?:[.:]\\d{1,3})?])(.*)$");

    static TimedLyrics decodeKuwoLyrics(byte[] packet) throws IOException {
        String header = new String(packet, 0, Math.min(128, packet.length), StandardCharsets.US_ASCII);
        int separator = header.indexOf("\r\n\r\n");
        if (!header.regionMatches(true, 0, "TP=content", 0, 10) || separator < 0) return TimedLyrics.parse("");
        byte[] lyric = inflate(packet, separator + 4);
        if (header.substring(0, separator).contains("\r\nlrcx=1")) {
            lyric = decodeBase64(new String(lyric, StandardCharsets.US_ASCII).strip());
            xor(lyric, 0, "yeelion".getBytes(StandardCharsets.US_ASCII));
        }
        return parseKuwoPacket(unescape(CustomMusicSources.decode(lyric)));
    }

    private static TimedLyrics parseKuwoPacket(String lyric) {
        var original = new StringBuilder();
        var translated = new StringBuilder();
        var rows = lyric.lines().limit(2400).toList();
        String previousTag = "", offset = "";
        for (int i = 0; i < rows.size(); i++) {
            String row = rows.get(i).strip();
            var parsed = KUWO_ROW.matcher(row);
            if (!parsed.matches()) {
                if (row.matches("(?i)\\[offset:[+-]?\\d{1,7}]")) offset = row + "\n";
                continue;
            }
            String tag = parsed.group(1), body = parsed.group(2);
            String text = WORD_TAG.matcher(body).replaceAll("").strip();
            var words = WORD_TAG.matcher(body);
            boolean hasWordTiming = words.find();
            boolean zeroTiming = hasWordTiming && body.contains("<0,0>")
                    && !WORD_TAG.matcher(body.replace("<0,0>", "")).find();
            var next = i + 1 < rows.size() ? KUWO_ROW.matcher(rows.get(i + 1).strip()) : null;
            // In bilingual LRCX the zero-timed row immediately before a new original belongs to the previous line.
            if (zeroTiming && !previousTag.isEmpty() && next != null && next.matches() && tag.equals(next.group(1))) {
                translated.append(previousTag).append(text).append('\n');
            } else if (tag.equals(previousTag) && !text.isEmpty()) {
                translated.append(tag).append(text).append('\n');
            } else {
                original.append(tag).append(text).append('\n');
                previousTag = tag;
            }
        }
        return TimedLyrics.parse(offset + original, offset + translated);
    }

    static TimedLyrics kuwoLyrics(JsonObject data) {
        var originals = new StringBuilder();
        var translations = new StringBuilder();
        var seen = new java.util.HashSet<Long>();
        for (var row : array(data, "lrclist")) {
            if (seen.size() >= 1200) break;
            if (!(row instanceof JsonObject line)) continue;
            try {
                double seconds = Double.parseDouble(field(line, "time"));
                if (!Double.isFinite(seconds) || seconds < 0 || seconds >= 60_000) continue;
                long millis = Math.round(seconds * 1000);
                String tag = String.format(Locale.ROOT, "[%02d:%02d.%03d]", millis / 60_000, millis / 1000 % 60, millis % 1000);
                (seen.add(millis) ? originals : translations).append(tag)
                        .append(unescape(field(line, "lineLyric")).replaceAll("[\\r\\n]", " ")).append('\n');
            } catch (NumberFormatException ignored) { }
        }
        return TimedLyrics.parse(originals.toString(), translations.toString());
    }

    private static TimedLyrics qqLyrics(Track track) throws IOException, InterruptedException {
        String mid = field(track.info(), "songmid");
        String id = field(track.info(), "songId");
        if (!id.matches("[1-9][0-9]{0,11}")) id = field(object(track.info(), "meta"), "id");
        if (!id.matches("[1-9][0-9]{0,11}") && mid.matches("[1-9][0-9]{0,11}")) id = mid;
        if (!id.matches("[1-9][0-9]{0,11}") && mid.matches("[a-zA-Z0-9]{1,64}")) {
            try {
                var request = HttpRequest.newBuilder(URI.create("https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg?songmid="
                        + mid + "&format=json")).timeout(Duration.ofSeconds(6)).header("Referer", "https://y.qq.com").GET().build();
                for (var value : array(parse(HttpBytes.read(HTTP, request, MAX_TEXT, 6)), "data")) {
                    if (value instanceof JsonObject song && mid.equals(field(song, "mid"))) {
                        id = field(song, "id");
                        break;
                    }
                }
            } catch (IOException ignored) { }
        }
        if (id.matches("[1-9][0-9]{0,11}")) {
            try {
                var timed = qqMusicu(id);
                if (!timed.lines().isEmpty()) return timed;
            } catch (IOException ignored) { }
        }
        if (!mid.matches("[a-zA-Z0-9]{1,64}")) return TimedLyrics.parse("");
        String url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=" + mid
                + "&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&platform=yqq";
        var request = HttpRequest.newBuilder(LxScriptRuntime.mediaUri(url)).timeout(Duration.ofSeconds(6))
                .header("Referer", "https://y.qq.com/portal/player.html").GET().build();
        return qqTimeline(parse(HttpBytes.read(HTTP, request, MAX_TEXT, 6)));
    }

    private static TimedLyrics qqMusicu(String id) throws IOException, InterruptedException {
        String body = """
                {"comm":{"ct":19,"cv":1859,"uin":"0"},"req":{"method":"GetPlayLyricInfo",
                "module":"music.musichallSong.PlayLyricInfo","param":{"crypt":0,"ct":19,"cv":1873,
                "qrc":0,"songID":%s,"trans":1,"type":-1}}}
                """.formatted(id);
        var request = HttpRequest.newBuilder(URI.create("https://u.y.qq.com/cgi-bin/musicu.fcg"))
                .timeout(Duration.ofSeconds(6)).header("Referer", "https://y.qq.com")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var result = parse(HttpBytes.read(HTTP, request, MAX_TEXT, 6));
        return qqTimeline(object(object(result, "req"), "data"));
    }

    static TimedLyrics qqTimeline(JsonObject result) throws IOException {
        String original = base64(field(result, "lyric"));
        String translated;
        try { translated = base64(field(result, "trans")); }
        catch (IOException e) { translated = ""; }
        return TimedLyrics.parse(original, translated);
    }

    private static TimedLyrics kugouLyrics(Track track) throws IOException, InterruptedException {
        var info = track.info();
        String hash = field(info, "hash");
        if (!hash.matches("(?i)[0-9a-f]{32}")) return TimedLyrics.parse("");
        String name = field(info, "name");
        String search = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=" + encode(name)
                + "&hash=" + hash + "&lrctxt=1";
        String interval = field(info, "interval");
        if (interval.matches("[0-9]{1,4}:[0-5][0-9]")) {
            String[] parts = interval.split(":");
            search += "&timelength=" + ((Long.parseLong(parts[0]) * 60 + Long.parseLong(parts[1])) * 1000);
        }
        IOException failure = null;
        int attempts = 0;
        for (var value : array(json(search), "candidates")) {
            if (!(value instanceof JsonObject candidate)) continue;
            String duration = field(candidate, "duration");
            if (!duration.matches("[0-9]{1,8}")) continue;
            long seconds = Long.parseLong(duration) / 1000;
            var metadata = new JsonObject();
            metadata.addProperty("name", field(candidate, "song"));
            metadata.addProperty("singer", field(candidate, "singer"));
            metadata.addProperty("interval", String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60));
            if (!LxCatalog.sameRecording(info, metadata)) continue;
            String id = field(candidate, "id"), key = field(candidate, "accesskey");
            if (id.isBlank() || key.isBlank()) continue;
            if (++attempts > 2) break;
            String url = "https://lyrics.kugou.com/download?ver=1&client=pc&id=" + encode(id)
                    + "&accesskey=" + encode(key) + "&charset=utf8&fmt=";
            if ("1".equals(field(candidate, "krctype")) && !"1".equals(field(candidate, "contenttype"))) {
                try {
                    var timed = kugouTimeline(json(url + "krc"));
                    if (!timed.lines().isEmpty()) return timed;
                } catch (IOException e) { failure = e; }
            }
            try {
                var timed = kugouTimeline(json(url + "lrc"));
                if (!timed.lines().isEmpty()) return timed;
            } catch (IOException e) { failure = e; }
        }
        if (failure != null) throw failure;
        return TimedLyrics.parse("");
    }

    private static final Pattern KUGOU_ROW = Pattern.compile("^\\[(\\d{1,8}),\\d+]\\s*(.*)$");
    private static final byte[] KUGOU_KEY = java.util.HexFormat.of().parseHex("404761775e3274475136312dced26e69");

    static TimedLyrics kugouTimeline(JsonObject result) throws IOException {
        String content = field(result, "content");
        if (!"krc".equalsIgnoreCase(field(result, "fmt"))) return TimedLyrics.parse(base64(content));
        byte[] packet = decodeBase64(content);
        if (packet.length < 4 || !new String(packet, 0, 4, StandardCharsets.US_ASCII).equals("krc1")) {
            throw new IOException("Invalid KRC header");
        }
        xor(packet, 4, KUGOU_KEY);
        String lyric = unescape(CustomMusicSources.decode(inflate(packet, 4)));
        JsonArray translation = new JsonArray();
        var language = Pattern.compile("(?m)^\\[language:([^\\]\\r\\n]+)]").matcher(lyric);
        if (language.find()) {
            try {
                var data = parse(decodeBase64(language.group(1)));
                for (var entry : array(data, "content")) {
                    if (entry instanceof JsonObject item && "1".equals(field(item, "type"))) {
                        translation = array(item, "lyricContent");
                        break;
                    }
                }
            } catch (IOException ignored) { }
        }
        var original = new StringBuilder();
        var translated = new StringBuilder();
        int index = 0;
        for (String row : lyric.lines().limit(2400).toList()) {
            var parsed = KUGOU_ROW.matcher(row.strip());
            if (!parsed.matches()) continue;
            long ms = Long.parseLong(parsed.group(1));
            String tag = String.format(Locale.ROOT, "[%02d:%02d.%03d]", ms / 60_000, ms / 1000 % 60, ms % 1000);
            original.append(tag).append(WORD_TAG.matcher(parsed.group(2)).replaceAll("")).append('\n');
            if (index < translation.size() && translation.get(index) instanceof JsonArray parts) {
                translated.append(tag);
                for (var part : parts) {
                    if (part.isJsonPrimitive() && part.getAsJsonPrimitive().isString()) {
                        translated.append(part.getAsString().replace('\n', ' ').replace('\r', ' '));
                    }
                }
                translated.append('\n');
            }
            index++;
        }
        return TimedLyrics.parse(original.toString(), translated.toString());
    }

    private static boolean hasTranslation(TimedLyrics lyrics) {
        return lyrics.lines().stream().anyMatch(line -> !line.translation().isEmpty());
    }

    private static void xor(byte[] data, int offset, byte[] key) {
        for (int i = offset; i < data.length; i++) data[i] ^= key[(i - offset) % key.length];
    }

    private static byte[] inflate(byte[] packet, int offset) throws IOException {
        try (var inflater = new InflaterInputStream(new ByteArrayInputStream(packet, offset, packet.length - offset))) {
            byte[] result = inflater.readNBytes(MAX_TEXT + 1);
            if (result.length > MAX_TEXT) throw new IOException("Lyric payload too large");
            return result;
        }
    }

    private static int[] image(String address) throws InterruptedException {
        if (address.isBlank()) return null;
        if (address.startsWith("//")) address = "https:" + address;
        try { return decodeImage(get(address, MAX_IMAGE)); }
        catch (IOException | IllegalArgumentException ignored) { return null; }
    }

    static boolean isNeteaseArtwork(URI uri) {
        String host = uri.getHost();
        return "https".equalsIgnoreCase(uri.getScheme()) && host != null
                && host.toLowerCase(java.util.Locale.ROOT).endsWith(".music.126.net")
                && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getRawUserInfo() == null && uri.getRawFragment() == null;
    }

    static int[] neteaseArtwork(String address, boolean avatar) throws IOException, InterruptedException {
        return decodeImage(get(address, MAX_IMAGE, true), avatar);
    }

    static int[] decodeImage(byte[] bytes) throws IOException { return decodeImage(bytes, false); }

    static int[] decodeImage(byte[] bytes, boolean avatar) throws IOException {
        if (bytes.length > MAX_IMAGE) throw new IOException("Cover too large");
        try (var stream = new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 2048 || height > 2048) return null;
                var input = reader.read(0);
                int side = Math.min(width, height), x = (width - side) / 2, y = (height - side) / 2;
                var square = new BufferedImage(COVER_SIZE, COVER_SIZE, BufferedImage.TYPE_INT_ARGB);
                var graphics = square.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(input, 0, 0, COVER_SIZE, COVER_SIZE, x, y, x + side, y + side, null);
                } finally { graphics.dispose(); }
                int[] pixels = square.getRGB(0, 0, COVER_SIZE, COVER_SIZE, null, 0, COVER_SIZE);
                if (avatar) cropAvatar(pixels);
                else softenCoverCorners(pixels);
                return pixels;
            } finally { reader.dispose(); }
        }
    }

    private static void cropAvatar(int[] pixels) {
        double radius = COVER_SIZE / 2.0;
        for (int y = 0; y < COVER_SIZE; y++) for (int x = 0; x < COVER_SIZE; x++) {
            double edge = Math.clamp(radius + .5 - Math.hypot(x + .5 - radius, y + .5 - radius), 0, 1);
            int i = y * COVER_SIZE + x, pixel = pixels[i];
            pixels[i] = ((int) Math.round((pixel >>> 24) * edge) << 24) | (pixel & 0xffffff);
        }
    }

    private static void softenCoverCorners(int[] pixels) {
        // Match the superellipse profile of the original HUD. Retain RGB for linear sampling at the edge.
        int radius = (int) (COVER_SIZE * .13);
        double exponent = 3.6;
        for (int y = 0; y < radius; y++) {
            double dy = Math.pow(radius - y - .5, exponent);
            for (int x = 0; x < radius; x++) {
                double dx = Math.pow(radius - x - .5, exponent);
                double coverage = Math.clamp(radius + .5 - Math.pow(dx + dy, 1 / exponent), 0, 1);
                if (coverage == 1) continue;
                for (int row : new int[]{y, COVER_SIZE - 1 - y}) {
                    for (int column : new int[]{x, COVER_SIZE - 1 - x}) {
                        int index = row * COVER_SIZE + column;
                        int pixel = pixels[index];
                        int alpha = (int) Math.round((pixel >>> 24) * coverage);
                        pixels[index] = (alpha << 24) | (pixel & 0xffffff);
                    }
                }
            }
        }
    }

    private static byte[] get(String address, int limit) throws IOException, InterruptedException {
        return get(address, limit, false);
    }

    private static byte[] get(String address, int limit, boolean neteaseArtwork) throws IOException, InterruptedException {
        for (int hop = 0; ; hop++) {
            if (neteaseArtwork && !isNeteaseArtwork(URI.create(address))) throw new IOException("Invalid NetEase image host");
            URI uri = LxScriptRuntime.mediaUri(address);
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(6)).GET().build();
            try { return HttpBytes.read(HTTP, request, limit, 6); }
            catch (HttpBytes.Redirect redirect) {
                if (hop == 2 || redirect.location.length() > 4096) throw redirect;
                address = uri.resolve(redirect.location).toASCIIString();
            }
        }
    }

    private static String text(String url) throws IOException, InterruptedException {
        return CustomMusicSources.decode(get(url, MAX_TEXT));
    }

    private static JsonObject json(String url) throws IOException, InterruptedException { return parse(get(url, MAX_TEXT)); }
    private static JsonObject parse(byte[] bytes) throws IOException {
        return CustomMusicSources.object(CustomMusicSources.parse(CustomMusicSources.decode(bytes), 36000));
    }
    private static JsonObject object(JsonObject json, String key) {
        return json.get(key) instanceof JsonObject object ? object : new JsonObject();
    }
    private static JsonArray array(JsonObject json, String key) {
        return json.get(key) instanceof JsonArray array ? array : new JsonArray();
    }
    static String field(JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || value.isJsonNull()) value = object(json, "meta").get(key);
        return value instanceof com.google.gson.JsonPrimitive p && (p.isNumber() || p.isString()) ? p.getAsString() : "";
    }
    private static String base64(String value) throws IOException {
        return unescape(CustomMusicSources.decode(decodeBase64(value)));
    }
    private static byte[] decodeBase64(String value) throws IOException {
        try { return Base64.getDecoder().decode(value); }
        catch (IllegalArgumentException e) { throw new IOException("Invalid lyric encoding", e); }
    }
    private static String unescape(String value) {
        return value.replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }
    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }
}
