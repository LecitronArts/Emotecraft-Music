package dev.emotecraftmusic;

import java.nio.file.Files;
import java.util.Comparator;

/** Release JAR smoke; live service checks are opt-in and do not affect offline builds. */
public final class NeteaseSmoke {
    public static void main(String[] args) throws Exception {
        verifyArtwork();
        verifyConfirmedLoginRetry();
        if (!NeteaseMusic.supported()) {
            System.out.println("SKIP: built-in NetEase source currently requires Windows x64");
            return;
        }
        var dir = Files.createTempDirectory("emusic-netease-smoke-");
        var sources = new AudioSources(new MusicTracks(dir));
        try (var provider = sources.netease()) {
            require(!Files.exists(dir.resolve("runtime")), "runtime must be lazy");
            require(provider.verifyRuntime(), "packaged worker and dependencies must load with discovered Node.js");
            var lxHistory = new SearchHistory(dir.resolve("search-history.txt"));
            var neteaseHistory = new SearchHistory(dir.resolve("search-history-netease.txt"));
            lxHistory.record("custom example");
            neteaseHistory.record("网易云");
            var reopened = new SearchHistory(dir.resolve("search-history-netease.txt"));
            reopened.load();
            require(reopened.matching("").equals(java.util.List.of("网易云")), "provider history must persist independently");
            require(lxHistory.matching("").equals(java.util.List.of("custom example")), "custom history must remain unchanged");
            try {
                provider.playlists(0);
                throw new AssertionError("Playlists must require a signed-in account");
            } catch (MusicText.Failure expected) {
                require(expected.getMessage().endsWith(".expired"), "account gate");
            }
            verifyPersistentSession(dir, provider);
            System.out.println("PASS: packaged Windows worker with discovered Node.js, independent search histories and DPAPI login lifecycle");
            if (args.length == 0) return;
            var qr = provider.startQr();
            require(provider.poll(new NeteaseMusic.LoginAttempt(qr)).code() == 801, "unscanned QR should report waiting");
            require(provider.account() == null, "unscanned QR must not establish a session");
            System.out.println("PASS: live NetEase QR generation and pre-scan polling");
            var hits = provider.search("情非得已 童声版");
            var hit = hits.stream().filter(track -> track.value().contains("\"33894312\"")).findFirst()
                    .orElseThrow(() -> new AssertionError("Expected live test track was not returned; got " + hits.size() + " results"));
            var metadata = OnlineTrackDetails.track(hit);
            require(metadata.builtIn() && "33894312".equals(OnlineTrackDetails.field(metadata.info(), "songmid")), "provider metadata");
            require(!provider.lyrics("186016").empty(), "live upstream lyrics");
            require(OnlineTrackDetails.cover(metadata) != null, "live cover download and decode");
            require(MusicTracks.sound(sources.load(hit)).playable() > 0, "live media download and Emotecraft audio conversion");
            var unavailable = new TrackSource(TrackSource.Kind.NETEASE_ONLINE, "{\"songId\":\"0\"}", "Unavailable");
            try {
                provider.resolve(unavailable);
                throw new AssertionError("Unexpected URL for unavailable track");
            } catch (MusicText.Failure expected) {
                require(expected.getMessage().endsWith(".unplayable"), "unavailable track should be classified: " + expected.getMessage());
            }
            System.out.println("PASS: live search, lyrics, cover, full audio conversion and no-playable-link classification");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void verifyArtwork() throws Exception {
        for (String good : java.util.List.of("https://p1.music.126.net/cover.jpg", "https://p2.music.126.net:443/avatar.jpg")) {
            require(OnlineTrackDetails.isNeteaseArtwork(java.net.URI.create(good)), "trusted artwork host");
        }
        for (String bad : java.util.List.of("http://p1.music.126.net/a", "https://p1.music.126.net.evil.test/a",
                "https://p1.music.126.net:8000/a", "https://cookie@p1.music.126.net/a", "https://127.0.0.1/a")) {
            require(!OnlineTrackDetails.isNeteaseArtwork(java.net.URI.create(bad)), "reject unexpected artwork origin");
        }
        var fixture = new java.awt.image.BufferedImage(80, 40, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 40; y++) for (int x = 0; x < 80; x++) fixture.setRGB(x, y, x < 18 || x >= 62 ? 0xff0000 : 0x116699);
        var bytes = new java.io.ByteArrayOutputStream();
        require(javax.imageio.ImageIO.write(fixture, "png", bytes), "encode image fixture");
        var cover = OnlineTrackDetails.decodeImage(bytes.toByteArray());
        var avatar = OnlineTrackDetails.decodeImage(bytes.toByteArray(), true);
        int edge = OnlineTrackDetails.COVER_SIZE, center = edge / 2;
        require(avatar[center * edge + center] == 0xff116699 && cover[center * edge] == 0xff116699, "center crop and color");
        int nearCorner = edge / 8 * (edge + 1);
        require(avatar[nearCorner] >>> 24 == 0 && cover[nearCorner] >>> 24 == 255, "round avatar, soft-square cover");
        System.out.println("PASS: NetEase artwork host validation, center crop and avatar mask");
    }

    private static void verifyConfirmedLoginRetry() throws Exception {
        var attempt = new NeteaseMusic.LoginAttempt(new NeteaseMusic.Qr("fixture-key", 21, ""));
        int[] calls = {0, 0};
        String fixture = "MUSIC_U=fixture==;__csrf=fixture";
        NeteaseMusic.LoginRequest request = (action, value, cookie, offset) -> {
            var answer = new com.google.gson.JsonObject();
            if (action.equals("qr-check")) {
                require(++calls[0] == 1, "QR key must not be queried after phone confirmation");
                answer.addProperty("code", 803);
                answer.addProperty("token", fixture);
            } else {
                require(action.equals("account") && fixture.equals(cookie), "profile must receive the confirmed credential");
                if (++calls[1] == 1) throw new java.io.IOException("simulated profile timeout");
                answer.addProperty("uid", "123");
                answer.addProperty("name", "Fixture");
            }
            return answer;
        };
        try {
            NeteaseMusic.poll(attempt, request);
            throw new AssertionError("first profile call must fail");
        } catch (java.io.IOException expected) {
            require(attempt.confirmed(), "profile failure must not discard phone confirmation");
        }
        var retry = NeteaseMusic.poll(attempt, request);
        require(retry.code() == 803 && retry.session() != null && calls[1] == 2, "profile retry must complete sign-in");
        System.out.println("PASS: account lookup retries without polling a confirmed QR again");
    }

    private static void verifyPersistentSession(java.nio.file.Path dir, NeteaseMusic provider) throws Exception {
        var file = dir.resolve("netease-session.dat");
        provider.restoreSession();
        require(provider.account() == null, "missing file must not sign in");
        String cookie = "MUSIC_U=fixture-token;__csrf=fixture-csrf";
        var account = new NeteaseMusic.Account("123", "Test account", "https://p1.music.126.net/fixture.jpg");
        var fixture = new NeteaseMusic.Session(account, cookie);
        provider.signIn(fixture);
        require(account.equals(provider.account()), "account accepted after sign-in");
        require(!new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1).contains(cookie),
                "saved login must not contain plaintext credentials");
        try (var reopened = new NeteaseMusic(dir)) {
            reopened.restoreSession();
            require(account.equals(reopened.account()), "fresh provider must restore account without a network request");
            var restored = reopened.signOut();
            require(restored != null && reopened.account() == null && !Files.exists(file), "logout must remove saved login");
        }
        try (var reopened = new NeteaseMusic(dir)) {
            reopened.restoreSession();
            require(reopened.account() == null, "signed-out login must not return on restart");
        }
        provider.signIn(fixture);
        var replacement = new NeteaseMusic.Session(new NeteaseMusic.Account("456", "New account", ""), "MUSIC_U=replacement");
        provider.signIn(replacement);
        provider.invalidateSession(fixture);
        require(Files.exists(file) && "456".equals(provider.account().id()), "stale failure must not expire a newer login");
        provider.invalidateSession(replacement);
        require(!Files.exists(file) && provider.account() == null, "confirmed expiry must clear saved login");
        Files.writeString(file, "damaged fixture");
        try (var reopened = new NeteaseMusic(dir)) {
            try {
                reopened.restoreSession();
                throw new AssertionError("Damaged login must not be restored");
            } catch (java.io.IOException expected) {
                require(reopened.account() == null, "a damaged login must leave the client signed out");
            }
        }
        provider.signIn(fixture);
        require(provider.signOut() == fixture && !Files.exists(file), "sign-in must replace a damaged file");
        try (var closing = new NeteaseMusic(dir)) { closing.signIn(fixture); }
        require(Files.exists(file), "closing the provider must not delete saved login");
        provider.signOut();
    }

    private static void require(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
}
