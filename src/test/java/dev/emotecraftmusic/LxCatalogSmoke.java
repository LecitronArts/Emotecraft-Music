package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/** Covers public response contracts, platform filtering and partial service failures. */
final class LxCatalogSmoke {
    private LxCatalogSmoke() {}

    static void run() throws Exception {
        String kuwo = """
                {"abslist":[{"MUSICRID":"MUSIC_123","SONGNAME":"<em>夜曲</em>","ARTIST":"A &amp; B","DURATION":"75","ISRC":"us-abc-24-00001"}]}
                """;
        String kugou = """
                {"status":1,"data":{"lists":[{"Audioid":42,"MixSongID":"123","SongName":"夜曲",
                    "SingerName":"Singer","FileHash":"0123456789abcdef0123456789abcdef",
                    "HQFileHash":"abcdef0123456789abcdef0123456789"}]}}
                """;
        String qq = """
                {"code":0,"data":{"song":{"list":[{"songmid":"mid123","songid":42,"songname":"夜曲",
                    "media_mid":"media123","isrc":"USABC2400001","interval":75,"singer":[{"name":"A"},{"name":"B"}],"size128":100}]}}}
                """;
        var first = LxCatalog.decode("kw", kuwo).getFirst();
        check(first.title().equals("夜曲 — A & B · Kuwo"));
        check(first.info().get("interval").getAsString().equals("01:15"));
        check(first.info().getAsJsonObject("meta").get("songId").getAsString().equals("123"));
        var second = LxCatalog.decode("kg", kugou).getFirst().info().getAsJsonObject("meta");
        check(second.get("albumAudioId").getAsString().equals("123"));
        check(second.getAsJsonObject("_qualitys").getAsJsonObject("320k").get("hash").getAsString().startsWith("abcdef"));
        var third = LxCatalog.decode("tx", qq).getFirst();
        check(third.title().contains("A / B"));
        check(third.info().getAsJsonObject("meta").get("strMediaMid").getAsString().equals("media123"));
        check(LxCatalog.samePlaybackRecording(first.info(), third.info()));
        var mixed = LxCatalog.search(Set.of("kw", "kg", "tx", "wy"), "夜曲 & #", uri -> {
            check(uri.getRawQuery().contains("%E5%A4%9C%E6%9B%B2+%26+%23"));
            return switch (uri.getHost()) {
                case "search.kuwo.cn" -> kuwo.getBytes(StandardCharsets.UTF_8);
                case "songsearch.kugou.com" -> throw new IOException("fixture timeout");
                case "c.y.qq.com" -> qq.getBytes(StandardCharsets.UTF_8);
                default -> throw new AssertionError("Unrequested provider");
            };
        });
        check(mixed.stream().map(LxCatalog.Song::platform).toList().equals(List.of("kw", "tx")));
        var secondPage = LxCatalog.search(Set.of("kw", "kg", "tx"), "test", 1, 10, uri -> {
            String params = uri.getRawQuery();
            return switch (uri.getHost()) {
                case "search.kuwo.cn" -> { check(params.contains("pn=1&rn=10")); yield kuwo.getBytes(StandardCharsets.UTF_8); }
                case "songsearch.kugou.com" -> { check(params.contains("page=2&pagesize=10")); yield kugou.getBytes(StandardCharsets.UTF_8); }
                case "c.y.qq.com" -> { check(params.contains("p=2&n=10")); yield qq.getBytes(StandardCharsets.UTF_8); }
                default -> throw new AssertionError("Unrequested provider");
            };
        });
        check(secondPage.size() == 3);
        check(LxCatalog.decode("kw", "{\"TOTAL\":\"0\"}").isEmpty());
        try {
            LxCatalog.search(Set.of("kw"), "test", uri -> "{\"bad\":true}".getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("Provider error must not look like empty results");
        } catch (MusicText.Failure e) { check(e.getMessage().endsWith("catalog_unavailable")); }
        try {
            LxCatalog.search(Set.of("wy", "mg"), "test", uri -> { throw new AssertionError("Unsupported platform sent traffic"); });
            throw new AssertionError("Expected unsupported search error");
        } catch (MusicText.Failure e) { check(e.getMessage().endsWith("catalog_unsupported")); }
    }

    private static void check(boolean predicate) { if (!predicate) throw new AssertionError("LX catalog smoke"); }
}
