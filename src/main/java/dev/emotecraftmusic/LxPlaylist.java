package dev.emotecraftmusic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

import static dev.emotecraftmusic.CustomMusicSources.string;

/** Reads LX Music Desktop exports without loading any settings, opening media or invoking scripts. */
final class LxPlaylist {
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ROWS = 5000;
    private static final int MAX_JSON_NODES = 500_000;

    private LxPlaylist() {}

    static List<JsonElement> read(Path path) throws IOException {
        String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean compressed = filename.endsWith(".lxmc");
        if (!compressed && !filename.endsWith(".json")) throw invalid();
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
            byte[] bytes;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            }
            if (bytes.length > MAX_FILE_BYTES) throw tooLarge();
            if (compressed) {
                try (var input = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                    bytes = input.readNBytes(MAX_JSON_BYTES + 1);
                }
                if (bytes.length > MAX_JSON_BYTES) throw tooLarge();
            }
            JsonElement root = CustomMusicSources.parse(CustomMusicSources.decode(bytes), MAX_JSON_NODES);
            String serialized = string(root); // Some LX 1.14.0 exports serialized the document twice.
            if (serialized != null) root = CustomMusicSources.parse(serialized, MAX_JSON_NODES);
            if (!root.isJsonObject()) throw invalid();
            var export = root.getAsJsonObject();
            String type = string(export.get("type"));
            if (type == null) throw invalid();
            var rows = new ArrayList<JsonElement>();
            switch (type) {
                case "playListPart", "playListPart_v2", "defautlList" -> append(rows, export.get("data"));
                case "playList", "playList_v2" -> appendAll(rows, export.get("data"));
                case "allData_v2" -> appendAll(rows, export.get("playList"));
                case "allData" -> {
                    if (export.has("defaultList")) append(rows, export.get("defaultList"));
                    else appendAll(rows, export.get("playList"));
                }
                default -> throw invalid();
            }
            return rows;
        } catch (MusicText.Failure failure) {
            throw failure;
        } catch (IOException | IllegalStateException e) {
            throw invalid();
        }
    }

    private static void appendAll(List<JsonElement> rows, JsonElement lists) throws IOException {
        if (lists == null || !lists.isJsonArray()) throw invalid();
        for (var list : lists.getAsJsonArray()) append(rows, list);
    }

    private static void append(List<JsonElement> rows, JsonElement list) throws IOException {
        if (list == null || !list.isJsonObject()) throw invalid();
        var songs = list.getAsJsonObject().get("list");
        if (!(songs instanceof JsonArray array)) throw invalid();
        if (array.size() > MAX_ROWS - rows.size()) throw tooLarge();
        for (var song : array) rows.add(song);
    }

    static JsonObject musicInfo(JsonElement element) {
        if (!(element instanceof JsonObject row)) return null;
        String source = string(row.get("source"));
        if (source == null || string(row.get("name")) == null) return null;
        if (row.get("meta") instanceof JsonObject meta) return identity(meta.get("songId")) ? row : null;
        // Older exports use songmid/types at the top level. LX delivers the modern shape to scripts.
        var songId = row.get("songmid");
        if ("local".equals(source) && !identity(songId)) songId = row.get("filePath");
        if (!identity(songId)) return null;
        var music = new JsonObject();
        copy(row, music, "name", "singer", "source", "interval", "isrc", "ISRC");
        var meta = new JsonObject();
        meta.add("songId", songId);
        copy(row, meta, "albumName", "albumId");
        copyAs(row, meta, "img", "picUrl");
        copyAs(row, meta, "types", "qualitys");
        copyAs(row, meta, "_types", "_qualitys");
        String id = source + "_" + songId.getAsString();
        switch (source) {
            case "local" -> {
                copy(row, meta, "filePath", "ext");
                if (!meta.has("filePath")) meta.add("filePath", songId);
            }
            case "kg" -> {
                copy(row, meta, "hash", "albumAudioId");
                String hash = string(row.get("hash"));
                if (hash != null) id = songId.getAsString() + "_" + hash;
            }
            case "tx" -> {
                copy(row, meta, "strMediaMid", "albumMid");
                copyAs(row, meta, "songId", "id");
            }
            case "mg" -> copy(row, meta, "copyrightId", "lrcUrl", "mrcUrl");
        }
        music.addProperty("id", id);
        music.add("meta", meta);
        return music;
    }

    /** LX passes the legacy SDK fields to musicUrl. Preserve modern fields for existing scripts. */
    static JsonObject playbackInfo(String platform, JsonObject music) {
        if (!(music.get("meta") instanceof JsonObject meta) || !identity(meta.get("songId"))) return music;
        var result = music.deepCopy();
        alias(meta, result, "songId", "songmid");
        alias(meta, result, "albumName", "albumName");
        alias(meta, result, "albumId", "albumId");
        alias(meta, result, "picUrl", "img");
        alias(meta, result, "qualitys", "types");
        alias(meta, result, "_qualitys", "_types");
        if (!result.has("img")) result.addProperty("img", "");
        if (!result.has("typeUrl")) result.add("typeUrl", new JsonObject());
        if (!result.has("types")) result.add("types", new JsonArray());
        if (!result.has("_types")) result.add("_types", new JsonObject());
        switch (platform) {
            case "local" -> {
                alias(meta, result, "filePath", "filePath");
                alias(meta, result, "ext", "ext");
                result.addProperty("albumId", "");
                result.add("types", new JsonArray());
                result.add("_types", new JsonObject());
            }
            case "kg" -> {
                alias(meta, result, "hash", "hash");
                alias(meta, result, "albumAudioId", "albumAudioId");
            }
            case "tx" -> {
                alias(meta, result, "id", "songId");
                alias(meta, result, "strMediaMid", "strMediaMid");
                alias(meta, result, "albumMid", "albumMid");
            }
            case "mg" -> {
                for (String key : List.of("copyrightId", "lrcUrl", "mrcUrl", "trcUrl")) alias(meta, result, key, key);
            }
        }
        return result;
    }

    private static void alias(JsonObject from, JsonObject to, String field, String alias) {
        if (!to.has(alias) && from.has(field)) to.add(alias, from.get(field).deepCopy());
    }

    private static boolean identity(JsonElement value) {
        return value instanceof JsonPrimitive p && (p.isString() || p.isNumber())
                && !p.getAsString().isBlank() && p.getAsString().length() <= 256;
    }

    private static void copy(JsonObject from, JsonObject to, String... keys) {
        for (String key : keys) copyAs(from, to, key, key);
    }

    private static void copyAs(JsonObject from, JsonObject to, String sourceKey, String targetKey) {
        if (from.has(sourceKey)) to.add(targetKey, from.get(sourceKey));
    }

    private static MusicText.Failure invalid() { return new MusicText.Failure("emotecraft_music.source.playlist_invalid"); }
    private static MusicText.Failure tooLarge() { return new MusicText.Failure("emotecraft_music.source.playlist_too_large"); }
}
