package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;

import com.zigythebird.playeranimcore.animation.Animation;

import io.github.kosmx.emotes.common.CommonData;
import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.netty.buffer.Unpooled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Tests the demo and the pinned upstream Emotecraft packet codecs without launching Minecraft. */
public final class MusicSmoke {
    private static void verifySearchAppend() {
        var playlists = java.util.stream.IntStream.range(0, 60)
                .mapToObj(i -> new NeteaseMusic.Playlist(Integer.toString(i), "Playlist " + i, 1, ""))
                .toList();
        var first = new NeteaseMusic.Page(playlists.subList(0, 30), true);
        var appended = first.append(new NeteaseMusic.Page(playlists.subList(25, 60), true));
        require(appended.rows().equals(playlists) && appended.more(),
                "Playlist search appends in order and removes overlapping results");
        require(!appended.append(first).more(), "Repeated playlist pages stop loading");
        require(!appended.append(new NeteaseMusic.Page(List.of(), false)).more(),
                "Empty playlist page preserves results and ends pagination");
        var songs = playlists.stream().map(row -> TrackSource.library(row.id())).toList();
        var songPage = new SongPage(songs.subList(0, 30), 30)
                .append(new SongPage(songs.subList(25, 60), 60));
        require(songPage.rows().equals(songs), "Song search preserves appended result order");
        for (int visible = 1; visible <= 15; visible++) {
            for (int offset = 0; offset <= 30 - visible; offset++) {
                require(Math.clamp(offset, 0, StudioLayout.maxOffset(appended.rows().size(), visible)) == offset,
                        "Playlist append preserves every existing viewport including a mid-request scroll");
                require(Math.clamp(offset, 0, StudioLayout.maxOffset(songPage.rows().size(), visible)) == offset,
                        "Song append preserves every existing viewport including a mid-request scroll");
            }
        }
        System.out.println("PASS: search append order, overlap, repeated pages and retained viewport bounds");
    }

    public static void main(String[] args) throws Exception {
        verifyDisplaySpacing();
        verifyTrackLabels();
        verifyStudioLayout();
        verifyPanelNavigation();
        verifySearchAppend();
        verifyStudioCaps();
        verifyLyricTimeline();
        verifyPlatformLyrics();
        verifyOnlineArtwork();
        verifyHudLyricTopFade();
        verifyLyricViewportMotion();
        verifyPlaybackTimeline();
        verifyBackgroundMusicDucking();
        verifyDirectLinkLength();
        verifyMicrophoneGain();
        var dir = Files.createTempDirectory("emotecraft-music-test-");
        var file = dir.resolve("custom.opus");
        var bad = dir.resolve("bad.opus");
        var big = dir.resolve("big.opus");
        try {
            try (var demo = MusicSmoke.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
                Files.copy(demo, file);
            }
            Files.writeString(bad, "this is not Ogg Opus");
            Files.write(big, new byte[MusicTracks.MAX_FILE_BYTES + 1]);
            var tracks = new MusicTracks(dir);
            require(tracks.list(20).equals(List.of("bad", "big", "custom")), "listing");
            var animation = tracks.load("custom");
            require(animation.length() == 26 && animation.boneAnimations().isEmpty(), "no transform tracks, length 26 ticks");
            require(!animation.uuid().equals(tracks.demo().uuid()), "distinct emote play UUIDs");
            var audio = (OpusSound) animation.data().getRaw(SongPacket.OPUS_KEY);
            // Emotecraft reads the moving animation offset when this future completes.
            // A cold decode here can therefore discard the intro before the stream exists.
            var prepared = PreparedMusic.decode(animation);
            var atStart = audio.decoded(() -> false).resultNow();
            require(atStart == prepared.pcm(), "startup reuses the retained PCM without decoding again");
            require(atStart.samples().length == audio.playable(), "all playable samples are ready at startup");
            verifyDecodeBackpressure(atStart);
            verifyRemotePlaybackRepeats(prepared);
            reject(tracks, "../custom");
            reject(tracks, "missing");
            reject(tracks, "bad");
            reject(tracks, "big");
            var fromClient = new EmotePacket.Builder().configureToStreamEmote(animation).build();
            var atServer = roundTrip(fromClient, PacketBound.SERVER);
            verifyAudio(atServer, animation.uuid());
            var fromServer = new EmotePacket.Builder().configureToStreamEmote(atServer.data.emoteData, UUID.randomUUID()).build();
            var atListener = roundTrip(fromServer, PacketBound.CLIENT);
            verifyAudio(atListener, animation.uuid());
            verifyLocalPlaybackEcho(atServer.data.emoteData, animation.uuid(), tracks.demo().uuid());
            System.out.println("PASS: local import, rejection of invalid files, empty-bone animation and Opus in both Emotecraft packet directions");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(bad);
            Files.deleteIfExists(big);
            Files.deleteIfExists(dir);
        }
        String cache = System.getenv("EMUSIC_TEST_FFMPEG_CACHE");
        if (cache != null) verifyTranscode(cache);
        String voiceCache = System.getenv("EMUSIC_TEST_VOICE_FFMPEG_CACHE");
        if (voiceCache != null) verifyVoiceEmote(voiceCache);
    }

    private static void verifyMicrophoneGain() throws IOException {
        var configDir = Files.createTempDirectory("voice-settings-test-");
        var config = configDir.resolve("voice.properties");
        try {
            Files.writeString(config, "enabled=false\nmicrophone=Test mic\n");
            require(VoiceSettings.load(config).equals(new VoiceSettings(false, "Test mic", 100)), "legacy gain defaults to 100%");
            var changed = new VoiceSettings(true, "Test mic", 300);
            changed.save(config);
            require(VoiceSettings.load(config).equals(changed), "gain persists with device selection");
            Files.writeString(config, "microphoneGain=bad\n");
            require(VoiceSettings.load(config).microphoneGain() == 100, "invalid gain defaults safely");
        } finally {
            Files.deleteIfExists(config);
            Files.deleteIfExists(configDir);
        }
        short[] pcm = {123, 20_000, -20_000, 1_000, -432};
        require(VoiceAudio.applyGain(pcm, 1, 3, 300) == 32_768, "meter reflects amplified and saturated peak");
        require(pcm[0] == 123 && pcm[1] == Short.MAX_VALUE && pcm[2] == Short.MIN_VALUE && pcm[3] == 3_000
                && pcm[4] == -432, "gain saturates without advancing outside the capture batch");
        require(VoiceAudio.applyGain(pcm, 3, 1, 50) == 1_500 && pcm[3] == 1_500, "gain attenuates");
        require(VoiceAudio.applyGain(pcm, 3, 1, 0) == 0 && pcm[3] == 0, "zero gain silences the clip");
        System.out.println("PASS: microphone gain defaults, persistence, saturation, attenuation and mute");
    }

    private static void verifyVoiceEmote(String cache) throws Exception {
        short[] pcm = new short[VoiceEmote.MAX_SAMPLES];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (8_000 * Math.sin(i * .17));
        var prepared = VoiceEmote.prepare(pcm, new FfmpegRuntime(Path.of(cache)));
        var voice = prepared.animation();
        require(voice.boneAnimations().isEmpty() && VoiceEmote.matches(voice), "voice marker and no pose tracks");
        require(!voice.uuid().equals(VoiceEmote.newId()), "distinct voice IDs");
        require(prepared.pcm().samples().length >= 480_000, "full 10-second Opus clip decoded");
        var upload = roundTrip(new EmotePacket.Builder().configureToStreamEmote(voice).build(), PacketBound.SERVER);
        var download = roundTrip(new EmotePacket.Builder().configureToStreamEmote(upload.data.emoteData,
                UUID.randomUUID()).build(), PacketBound.CLIENT);
        require(download.data.emoteData.uuid().equals(voice.uuid()), "voice UUID survives relay");
        var received = download.data.emoteData;
        require(VoiceEmote.matches(received), "voice marker survives the Emotecraft relay");
        require(PreparedMusic.decode(received).pcm().samples().length >= 480_000, "relayed clip decodes");
        require(Math.abs(VoiceEmote.progress(received, 5) - .5f) < .005f, "voice HUD playback clock");
        System.out.println("PASS: 10-second FFmpeg voice encode, decode, and Emotecraft packet round trip");
    }

    private static void verifyRemotePlaybackRepeats(PreparedMusic prepared) throws Exception {
        var original = prepared.animation();
        var originalId = original.uuid();
        require(MusicPlayback.matches(original), "ordinary music carries a playback marker");
        var sender = UUID.randomUUID();
        var server = roundTrip(new EmotePacket.Builder().configureToStreamEmote(original).build(), PacketBound.SERVER);
        for (int repeat = 0; repeat < 100; repeat++) {
            var packet = new EmotePacket.Builder().configureToStreamEmote(server.data.emoteData, sender).build();
            packet.data.tick = repeat / 10f;
            var received = roundTrip(packet, PacketBound.CLIENT).data;
            require(received.player.equals(sender), "relay preserves the player used to select the active animation");
            require(MusicPlayback.isDuplicate(received.emoteData, original, received.isForced),
                    "repeated tracking/relay packets at different offsets keep the current playback");
            require(!MusicPlayback.isDuplicate(received.emoteData, null, false),
                    "a stopped or newly tracked player can start the same playback");
            require(!MusicPlayback.isDuplicate(received.emoteData, original, true),
                    "forced playback can restart the current animation");
        }
        var current = prepared;
        for (String operation : List.of("seek", "resume", "loop")) {
            var restarted = current.restart();
            require(!restarted.animation().uuid().equals(current.animation().uuid()), operation + " gets a new playback ID");
            require(restarted.pcm() == prepared.pcm(), operation + " retains decoded PCM");
            require(restarted.animation().data().getRaw(SongPacket.OPUS_KEY)
                    == original.data().getRaw(SongPacket.OPUS_KEY), operation + " reuses the Opus sound");
            require(original.uuid().equals(originalId), "restart preserves the original animation ID");
            var upload = roundTrip(new EmotePacket.Builder().configureToStreamEmote(restarted.animation()).build(), PacketBound.SERVER);
            var received = roundTrip(new EmotePacket.Builder().configureToStreamEmote(upload.data.emoteData, sender).build(),
                    PacketBound.CLIENT).data.emoteData;
            require(MusicPlayback.matches(received), operation + " marker survives both packet directions");
            require(!MusicPlayback.isDuplicate(received, current.animation(), false), operation + " reaches the listener");
            require(MusicPlayback.isDuplicate(received, restarted.animation(), false), operation + " repeat is ignored");
            current = restarted;
        }
        var metadata = original.data().copy();
        for (UUID id : List.of(UUID.randomUUID(), VoiceEmote.newId(), SstvEmote.newId())) {
            metadata.put(com.zigythebird.playeranimcore.animation.ExtraAnimationData.UUID_KEY, id);
            var other = new Animation(metadata.copy(), original.length(), original.loopType(), original.boneAnimations(),
                    original.keyFrames(), original.bones(), original.parents());
            require(!MusicPlayback.isDuplicate(other, other, false), "other audio protocols keep their replay behavior");
        }
        System.out.println("PASS: repeated remote music packets, playback restart IDs, forced starts and retained PCM");
    }

    private static void verifyLocalPlaybackEcho(Animation serverAnimation, UUID played, UUID otherAnimation) {
        var echoes = new LocalPlaybackEchoes();
        var local = UUID.randomUUID();
        var remote = UUID.randomUUID();
        var packet = new EmotePacket.Builder().configureToStreamEmote(serverAnimation, local).build();
        var returned = roundTrip(packet, PacketBound.CLIENT).data;
        require(!echoes.isEcho(returned.player, returned.emoteData.uuid(), returned.isForced),
                "an unissued play still reaches Emotecraft");
        echoes.remember(local, played);
        require(echoes.isEcho(returned.player, returned.emoteData.uuid(), returned.isForced),
                "a relayed copy of an already started play must not start audio again");
        require(echoes.isEcho(local, played, false), "a second relay copy is still an echo");
        require(!echoes.isEcho(remote, played, false), "another player's playback is independent");
        require(!echoes.isEcho(local, otherAnimation, false), "another animation is independent");
        require(!echoes.isEcho(local, played, true), "server-forced playback is independent");
        echoes.clear();
        require(!echoes.isEcho(local, played, false), "the next connection starts without old plays");
        System.out.println("PASS: reject a relayed local play after an Emotecraft packet round trip");
    }

    private static void verifyBackgroundMusicDucking() {
        var envelope = new MusicDucking();
        require(!envelope.update(false, 1000) && envelope.gain() == 1f, "idle vanilla gain");
        require(!envelope.update(true, 1100) && envelope.gain() == 1f, "attack starts continuously");
        require(envelope.update(true, 1325) && Math.abs(envelope.gain() - 0.5f) < 1e-6f, "attack midpoint");
        require(envelope.update(true, 1550) && envelope.gain() == 0f, "attack settles at exact silence");
        require(!envelope.update(true, 1600), "steady duck does not refresh the mixer");
        require(!envelope.update(false, 1600), "release starts continuously");
        require(envelope.update(false, 2050) && Math.abs(envelope.gain() - 0.5f) < 1e-6f, "release midpoint");
        float gain = envelope.gain();
        require(!envelope.update(true, 2050) && envelope.gain() == gain, "resume does not jump");
        require(envelope.update(true, 2250) && envelope.gain() < gain && envelope.gain() > MusicDucking.DUCKED_GAIN,
                "resume reverses the fade");
        gain = envelope.gain();
        require(!envelope.update(false, 2250) && envelope.gain() == gain, "stop during attack does not jump");
        require(envelope.update(false, 3150) && envelope.gain() == 1f, "release restores unity exactly");
        require(!envelope.update(false, 3200), "steady idle does not refresh the mixer");
        System.out.println("PASS: background music fade-out, fade-in, endpoints and continuous reversal");
    }

    private static void verifyTrackLabels() {
        String netease = "emotecraft_music.hud.source.netease_online";
        for (String fee : List.of("", ",\"fee\":0", ",\"fee\":1", ",\"fee\":4", ",\"fee\":8")) {
            var song = new TrackSource(TrackSource.Kind.NETEASE_ONLINE, "{\"songId\":\"123\"" + fee + "}", "Song");
            var metadata = MusicText.trackMetadata(song);
            boolean vip = fee.endsWith(":1");
            require(vip == metadata.getString().startsWith("VIP · "), "only a VIP fee gets a VIP badge: " + fee);
            require(vip ? metadata.getSiblings().contains(MusicText.tr(netease)) : metadata.equals(MusicText.tr(netease)),
                    "NetEase songs declare their origin");
            require(MusicText.listTitle(song).getString().endsWith(" | Song"), "list labels preserve the track title");
        }
        var custom = new TrackSource(TrackSource.Kind.SOURCE,
                "{\"v\":1,\"scriptId\":\"" + "a".repeat(64) + "\",\"platform\":\"tx\",\"musicInfo\":{}}", "Song · QQ Music");
        require(MusicText.trackMetadata(custom).equals(MusicText.tr("emotecraft_music.track.platform.tx")),
                "custom songs display the catalog provider, not the resolver script");
        require(MusicText.listTitle(custom).getString().endsWith(" | Song"), "legacy catalog suffix is not duplicated");
        require(MusicText.trackCaption(custom).title().getString().equals("Song"),
                "legacy platform suffix is omitted from the title line");
        var structured = new TrackSource(TrackSource.Kind.SOURCE,
                custom.value().replace("{}", "{\"name\":\"Song \u2014 Part II\",\"singer\":\"Artist\"}"), "Combined label");
        var caption = MusicText.trackCaption(structured);
        require(caption.title().getString().equals("Song \u2014 Part II") && caption.subtitle().getString().startsWith("Artist"),
                "song title and artist come from separate metadata fields, not punctuation splitting");
        require(MusicText.trackMetadata(TrackSource.library("demo")).equals(MusicText.tr("emotecraft_music.hud.source.library")),
                "local library songs have a local origin");
        System.out.println("PASS: track origin labels, explicit NetEase VIP and legacy metadata fallback");
    }

    private static void verifyShortTrackQuality(String ffmpeg, Path input, Path library, AudioSources sources,
                                                TrackSource source) throws Exception {
        Path baseline = library.resolve("baseline.opus");
        Path repaged = library.resolve("repaged.opus");
        try {
            var before = encodeQualityFixture(ffmpeg, input, baseline, "1000000");
            var sameRate = encodeQualityFixture(ffmpeg, input, repaged, "4000000");
            require(before.playable() == sameRate.playable() && before.preSkip() == sameRate.preSkip()
                            && before.endTrim() == sameRate.endTrim() && before.packetCount() == sameRate.packetCount()
                            && java.util.Arrays.equals(before.data(), sameRate.data()),
                    "larger Ogg pages preserve Opus packets and trim");
            for (int i = 0; i < before.packetCount(); i++) {
                require(before.offset(i) == sameRate.offset(i), "larger Ogg pages preserve Opus packet boundaries");
            }
            require(Files.size(repaged) < Files.size(baseline), "larger Ogg pages reduce container overhead");

            var prepared = sources.prepareClip(source, new AudioClip(0, 30_000, 0, 0));
            var after = MusicTracks.sound(prepared.animation());
            require(after.playable() == before.playable() && after.data().length > before.data().length
                            && prepared.compressedBytes() <= MusicTracks.MAX_FILE_BYTES,
                    "short VBR track uses more of its allowed Opus bitrate without losing samples");
            System.out.printf(java.util.Locale.ROOT, "PASS: short track VBR payload %.2f -> %.2f kbps%n",
                    before.data().length * 8.0 / 30_000, after.data().length * 8.0 / 30_000);
        } finally {
            Files.deleteIfExists(repaged);
            Files.deleteIfExists(baseline);
        }
    }

    private static OpusSound encodeQualityFixture(String ffmpeg, Path input, Path output, String pageDuration)
            throws Exception {
        var process = new ProcessBuilder(ffmpeg, "-nostdin", "-loglevel", "error", "-y",
                "-i", input.toString(), "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-ac", "1", "-ar", "48000",
                "-af", AudioSources.OPUS_PCM_FILTER,
                "-c:a", "libopus", "-application", "audio", "-compression_level", "10", "-frame_duration", "40",
                "-b:a", "96000", "-vbr", "on", "-page_duration", pageDuration, "-f", "opus", output.toString())
                .inheritIO().start();
        try {
            require(process.waitFor(45, TimeUnit.SECONDS) && process.exitValue() == 0, "encode Ogg comparison");
        } finally {
            if (process.isAlive()) process.destroyForcibly().onExit().join();
        }
        try (var stream = Files.newInputStream(output)) {
            return OpusSound.read(stream);
        }
    }

    private static void verifyResampling(String ffmpeg, Path directory) throws Exception {
        String baseline = "aresample=48000:ochl=mono:osf=flt:filter_size=32";
        Path pcm = directory.resolve("resampling.f32");
        try {
            double oldAlias = resampledToneRms(ffmpeg, pcm, 25_000, baseline);
            double newAlias = resampledToneRms(ffmpeg, pcm, 25_000, AudioSources.OPUS_PCM_FILTER);
            double passband = resampledToneRms(ffmpeg, pcm, 20_000, AudioSources.OPUS_PCM_FILTER);
            require(newAlias < oldAlias / 100, "96-to-48 kHz conversion suppresses the folded 25 kHz tone by at least 40 dB");
            require(Math.abs(passband - 0.5 / Math.sqrt(2)) < 0.002, "resampling retains the audible 20 kHz test tone");
            System.out.printf(java.util.Locale.ROOT, "PASS: resampler alias %.1f -> %.1f dBFS; 20 kHz passband retained%n",
                    20 * Math.log10(oldAlias), 20 * Math.log10(newAlias));
        } finally {
            Files.deleteIfExists(pcm);
        }
    }

    private static double resampledToneRms(String ffmpeg, Path pcm, int frequency, String filter) throws Exception {
        var process = new ProcessBuilder(ffmpeg, "-nostdin", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "aevalsrc=0.5*sin(2*PI*" + frequency + "*t):s=96000:d=1", "-af", filter,
                "-c:a", "pcm_f32le", "-f", "f32le", pcm.toString()).inheritIO().start();
        try {
            require(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0, "resample test tone");
        } finally {
            if (process.isAlive()) process.destroyForcibly().onExit().join();
        }
        var samples = java.nio.ByteBuffer.wrap(Files.readAllBytes(pcm)).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        require(samples.remaining() == 48_000, "resampling keeps exact duration");
        // Measure the middle half-second to exclude start/end filter transients.
        double sumSquares = 0;
        for (int i = 12_000; i < 36_000; i++) {
            double sample = samples.get(i);
            sumSquares += sample * sample;
        }
        return Math.sqrt(sumSquares / 24_000);
    }

    // Opt in with the local runtime cache to exercise real FFmpeg without downloading it during check.
    private static void verifyTranscode(String cache) throws Exception {
        var runtime = new FfmpegRuntime(Path.of(cache));
        String ffmpeg = runtime.executable();
        var input = Files.createTempFile("emusic-transcode-test-", ".flac");
        var library = Files.createTempDirectory("emusic-quality-library-");
        var tracks = new MusicTracks(library);
        var sources = new AudioSources(tracks, runtime);
        var source = new TrackSource(TrackSource.Kind.FILE, input.toString(), "Synthetic stereo fixture");
        try {
            verifyResampling(ffmpeg, library);
            for (int seconds : new int[]{1, 30, 80, 180, 360, 361}) {
                var process = new ProcessBuilder(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                        "-f", "lavfi", "-i", "anoisesrc=color=pink:amplitude=0.15:seed=17",
                        "-af", "aecho=0.8:0.8:60:0.25,pan=stereo|c0=c0|c1=0.8*c0",
                        "-t", Integer.toString(seconds), "-ar", "24000", "-sample_fmt", "s16", "-c:a", "flac", input.toString()).inheritIO().start();
                try {
                    require(process.waitFor(45, TimeUnit.SECONDS) && process.exitValue() == 0, "stereo fixture generation");
                } finally {
                    if (process.isAlive()) process.destroyForcibly().onExit().join();
                }
                if (seconds == 361) {
                    try {
                        sources.load(source);
                        throw new AssertionError("accepted a track over six minutes");
                    } catch (MusicText.Failure expected) {
                        require(expected.getMessage().equals("emotecraft_music.error.track_duration"), "correct duration error");
                    }
                    continue;
                }
                if (seconds == 30) verifyShortTrackQuality(ffmpeg, input, library, sources, source);
                var animation = sources.load(source);
                var toServer = new EmotePacket.Builder().configureToStreamEmote(animation).build();
                var atServer = roundTrip(toServer, PacketBound.SERVER);
                var toListener = new EmotePacket.Builder().configureToStreamEmote(atServer.data.emoteData, UUID.randomUUID()).build();
                var atListener = roundTrip(toListener, PacketBound.CLIENT);
                var sound = (OpusSound) atListener.data.emoteData.data().getRaw(SongPacket.OPUS_KEY);
                require(sound != null && sound.playable() == seconds * 48_000, "complete mono track through both packet directions");
                int bytes = packetBytes(toListener, PacketBound.CLIENT);
                double kbps = bytes * 8.0 / seconds / 1000;
                require(sound.packetCount() == seconds * 25 + 1, "40 ms Opus packets including encoder padding");
                if (seconds == 1) {
                    var samples = sound.decoded().get(15, TimeUnit.SECONDS).samples();
                    require(samples.length == 48_000, "upstream decoder returns the full 40 ms packet stream");
                    var shortClip = sources.prepareClip(source, new AudioClip(0, 65, 0, 0));
                    require(MusicTracks.sound(shortClip.animation()).decoded().get(15, TimeUnit.SECONDS).samples().length == 3_120,
                            "65 ms clip retains its exact sample count through decode");
                }
                if (seconds == 80) {
                    var fitted = sources.prepareClip(source, new AudioClip(0, 80_000, 0, 0));
                    require(fitted.compressedBytes() <= MusicTracks.MAX_FILE_BYTES
                                    && MusicTracks.sound(fitted.animation()).playable() == 80 * 48_000,
                            "track beyond the high-quality window fits without losing samples");
                }
                if (seconds >= 180) {
                    require(bytes > 900 * 1024, "budget-limited music uses space beyond the old file ceiling");
                }
                if (seconds == 360) {
                    var saved = tracks.saveClip(source, animation);
                    var restored = MusicTracks.sound(tracks.load(saved.value()));
                    require(restored.playable() == sound.playable() && java.util.Arrays.equals(restored.data(), sound.data()),
                            "near-budget library save and reload preserves Opus packets and playback duration");
                }
                System.out.printf(java.util.Locale.ROOT, "PASS: %ds stereo source, mono Opus, listener packet %d bytes (%.2f kbps including headers)%n",
                        seconds, bytes, kbps);
            }
            System.out.println("PASS: tracks beyond six minutes are rejected");
        } finally {
            Files.deleteIfExists(input);
            try (var files = Files.newDirectoryStream(library)) {
                for (Path file : files) Files.delete(file);
            }
            Files.delete(library);
        }
    }

    private static int packetBytes(EmotePacket packet, PacketBound side) {
        var buf = Unpooled.buffer();
        try {
            packet.write(buf, side);
            require(packet.data.skippedPackets.isEmpty() && buf.readableBytes() <= CommonData.MAX_PACKET_SIZE, "packet budget");
            return buf.readableBytes();
        } finally {
            buf.release();
        }
    }

    private static void verifyPlaybackTimeline() {
        require(MusicTimeline.progress(-1, 1000) == 0, "HUD progress clamps at start");
        require(MusicTimeline.progress(250, 1000) == .25f, "HUD progress follows playback fraction");
        require(MusicTimeline.progress(1100, 1000) == 1, "HUD progress clamps at end");
        require(MusicTimeline.progress(250, -1) == 0, "HUD progress does not fabricate a loop duration");
        require(MusicTimeline.animateProgress(0, .5f, 0) == 0, "progress animation holds without elapsed time");
        require(MusicTimeline.animateProgress(0, .5f, 180_000_000L) > .3f, "progress animation advances smoothly");
        require(MusicTimeline.animateProgress(.5f, .5f, 180_000_000L) == .5f, "progress animation settles at target");
        require(MusicTimeline.seekPosition(-500, 10_000) == 0, "seek before the start clamps to zero");
        require(MusicTimeline.seekPosition(1275, 10_000) == 1275, "seek preserves precise milliseconds");
        require(MusicTimeline.seekPosition(Long.MAX_VALUE, 10_000) == 9700, "seek to end leaves headroom for sound startup");
        require(MusicTimeline.seekPosition(17, 18) == 0, "short stream has no negative seek offset");
        require(MusicTimeline.time(-1).equals("--:--") && MusicTimeline.time(0).equals("0:00"), "unknown and zero are distinct");
        require(MusicTimeline.time(69_999).equals("1:09"), "time formatting has padded seconds");
        System.out.println("PASS: playback time formatting and seek bounds");
    }

    private static void verifyHudLyricTopFade() {
        float top = MusicHud.ARTWORK_TOP;
        float feather = MusicHud.LYRIC_TOP_FEATHER;
        var mask = new StudioNanoVG.TopFade(top * 2, feather * 2);
        require(mask.opacity((top - 1) * 2) == 0 && mask.opacity(top * 2) == 0,
                "lyrics are clipped at the artwork's top edge");
        require(mask.opacity((top + feather / 2) * 2) == .5f && mask.opacity((top + feather) * 2) == 1,
                "the vertical mask feathers the glyph below the artwork's top edge");
        float previousBlur = MusicHud.lyricBlur(top, 65);
        for (float y = top + 1; y <= 65; y++) {
            float blur = MusicHud.lyricBlur(y, 65);
            require(blur < previousBlur, "lyrics get progressively blurrier as y approaches the artwork top");
            previousBlur = blur;
        }
        require(previousBlur == 0, "the active lyric stays sharp");
    }

    private static void verifyLyricViewportMotion() {
        long ms = 1_000_000L;
        var motion = new LyricViewportMotion(0, 200);
        require(motion.browse(2.9, 0, false), "fractional wheel input handled");
        require(motion.position(0, false) == 0, "wheel input does not jump");
        float before = motion.position(45 * ms, false);
        require(before > 0 && before < 2.9f, "wheel is in flight mid animation");
        float previousDelta = before - motion.position(44 * ms, false);
        motion.browse(29, 45 * ms, false);
        require(Math.abs(motion.target() - 31.9f) < .001f, "wheel events accumulate against pending destination");
        require(motion.position(45 * ms, false) == before, "retargeting preserves position");
        require(Math.abs((motion.position(46 * ms, false) - before) - previousDelta) < .01f,
                "same-direction wheel input preserves velocity");
        require(motion.position(225 * ms, false) == motion.target(), "wheel settles exactly");

        motion.follow(180, 300 * ms, false);
        float following = motion.position(410 * ms, false);
        require(following > 31.9f && following < 180, "auto follow eases into view");
        motion.follow(200, 410 * ms, false);
        require(motion.position(410 * ms, false) == following, "rapid lyric change does not jump");
        motion.browse(-250, 410 * ms, false);
        float last = following;
        for (int i = 411; i <= 590; i++) {
            float next = motion.position(i * ms, false);
            require(next >= 0 && next <= last, "reversal does not drift or overshoot");
            last = next;
        }
        require(last == 0, "reverse wheel motion stops at top boundary");
        motion.browse(1_000, 700 * ms, true);
        require(motion.position(700 * ms, false) == 200, "reduced motion jumps to the clamped target");
        motion.follow(75, 800 * ms, false);
        require(motion.position(850 * ms, true) == 75 && motion.position(850 * ms, false) == 75,
                "enabling reduced motion mid-flight cancels animation");
        require(!new LyricViewportMotion(0, 0).browse(29, 0, false), "non-scrollable lyrics pass through wheel input");
        System.out.println("PASS: lyric viewport smoothing, accumulation, reversal, bounds and reduced motion");
    }

    private static void verifyOnlineArtwork() throws IOException {
        var image = new java.awt.image.BufferedImage(6, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 6; x++) image.setRGB(x, y, x >= 2 && x < 4 ? 0xff3366cc : 0xffdd5511);
        }
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", png);
        int[] pixels = OnlineTrackDetails.decodeImage(png.toByteArray());
        int size = OnlineTrackDetails.COVER_SIZE;
        require(pixels != null && pixels.length == size * size && pixels[size * size / 2] == 0xff3366cc,
                "center crop and RGB channel order");
        require((pixels[0] >>> 24) == 0 && (pixels[size - 1] >>> 24) == 0
                && (pixels[size * (size - 1)] >>> 24) == 0 && (pixels[pixels.length - 1] >>> 24) == 0,
                "album artwork has four transparent corners");
        require(java.util.Arrays.stream(pixels).anyMatch(pixel -> (pixel >>> 24) > 0 && (pixel >>> 24) < 255),
                "album artwork corners have an antialiased transition");
        require(OnlineTrackDetails.decodeImage(new byte[]{1, 2, 3}) == null, "invalid artwork fallback");
        var info = new com.google.gson.JsonObject();
        info.addProperty("singer", "Saved artist");
        var response = com.google.gson.JsonParser.parseString("""
                {"code":200,"songs":[{"id":42,"name":"Title","artists":[{"name":"Artist"}],
                  "album":{"picUrl":"https://example.com/cover.jpg"}}]}
                """).getAsJsonObject();
        var display = OnlineTrackDetails.mergeNetEasePresentation(info, "42", response);
        require(OnlineTrackDetails.field(display, "name").equals("Title")
                        && OnlineTrackDetails.field(display, "singer").equals("Saved artist")
                        && OnlineTrackDetails.field(display, "coverUrl").endsWith("/cover.jpg")
                        && !info.has("coverUrl"), "hydrate missing presentation metadata without overwriting saved values");
        require(OnlineTrackDetails.mergeNetEasePresentation(info, "43", response) == info, "ignore another song's artwork");

    }

    private static void verifyPlatformLyrics() throws IOException {
        var qq = new com.google.gson.JsonObject();
        qq.addProperty("lyric", lyricBase64("[00:02]Second line"));
        qq.addProperty("trans", lyricBase64("[00:02]第二句"));
        require(OnlineTrackDetails.qqTimeline(qq).lines().getFirst().translation().equals("第二句"),
                "QQ translation is decoded separately");
        qq.addProperty("trans", "bad!");
        require(OnlineTrackDetails.qqTimeline(qq).lines().getFirst().text().equals("Second line"),
                "malformed QQ translation preserves the original");

        String kw = "[00:02.100]<5,8>First\n[00:04.100]<0,0>第一句\n[00:04.100]<5,8>Second";
        var packet = new java.io.ByteArrayOutputStream();
        packet.write("TP=content\r\nlrcx=1\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        byte[] encoded = kw.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] kuwoKey = "yeelion".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int i = 0; i < encoded.length; i++) encoded[i] ^= kuwoKey[i % kuwoKey.length];
        packet.write(compressLyrics(java.util.Base64.getEncoder().encode(encoded)));
        var kuwo = OnlineTrackDetails.decodeKuwoLyrics(packet.toByteArray()).lines();
        require(kuwo.size() == 2 && kuwo.getFirst().translation().equals("第一句") && kuwo.get(1).text().equals("Second"),
                "zero-timed Kuwo translation at the next timestamp belongs to the previous line");

        var kg = new com.google.gson.JsonObject();
        kg.addProperty("fmt", "krc");
        String language = lyricBase64("{\"content\":[{\"type\":0,\"lyricContent\":[[\"romanization\"]]},"
                + "{\"type\":1,\"lyricContent\":[[],[\"第二\",\"句\"]]}]}");
        byte[] body = compressLyrics(("[language:" + language + "]\n[1000,200]<0,200,0>First\n[2000,200]<0,200,0>Second")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] key = java.util.HexFormat.of().parseHex("404761775e3274475136312dced26e69");
        for (int i = 0; i < body.length; i++) body[i] ^= key[i % key.length];
        packet.reset();
        packet.write(new byte[]{'k', 'r', 'c', '1'});
        packet.write(body);
        kg.addProperty("content", java.util.Base64.getEncoder().encodeToString(packet.toByteArray()));
        var kugou = OnlineTrackDetails.kugouTimeline(kg).lines();
        require(kugou.size() == 2 && kugou.getFirst().translation().isEmpty()
                        && kugou.get(1).millis() == 2000 && kugou.get(1).text().equals("Second")
                        && kugou.get(1).translation().equals("第二句"),
                "KRC translation stays aligned through empty rows and ignores romanization");
    }

    private static byte[] compressLyrics(byte[] bytes) throws IOException {
        var output = new java.io.ByteArrayOutputStream();
        try (var compressed = new java.util.zip.DeflaterOutputStream(output)) { compressed.write(bytes); }
        return output.toByteArray();
    }

    private static String lyricBase64(String value) {
        return java.util.Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void verifyLyricTimeline() throws Exception {
        var netease = new com.google.gson.JsonObject();
        netease.addProperty("code", 200);
        var original = new com.google.gson.JsonObject();
        var translation = new com.google.gson.JsonObject();
        netease.add("lrc", original);
        netease.add("tlyric", translation);
        original.addProperty("lyric", "[00:03]Original");
        translation.addProperty("lyric", "[00:03]Translation");
        var words = OnlineTrackDetails.neteaseLyrics(netease);
        require(words.timed().lines().getFirst().translation().equals("Translation") && words.plain().isEmpty(),
                "public NetEase lyric response preserves both timed tracks");
        original.addProperty("lyric", "[ar:artist]\nRead without timestamps");
        words = OnlineTrackDetails.neteaseLyrics(netease);
        require(words.timed().lines().isEmpty() && words.plain().equals(java.util.List.of("Read without timestamps")),
                "untimed lyrics are readable without interpreting metadata headers");
        var lyrics = TimedLyrics.parse("[ar:artist]\n[00:04.6][00:02.34]Refrain\n[00:03.007]歌词\n"
                + "[00:05]\n[00:08]Outro\n[offset:-100]");
        require(lyrics.indexAt(2239) == -1 && lyrics.indexAt(2240) == 0, "hundredths and offset");
        require(lyrics.indexAt(2907) == 1 && lyrics.lines().get(1).text().equals("歌词"), "milliseconds and Unicode");
        require(lyrics.indexAt(4500) == 2 && lyrics.lines().get(2).text().equals("Refrain"), "repeated timestamp tags");
        require(lyrics.indexAt(4900) == 3 && lyrics.lines().get(3).text().isEmpty(), "instrumental gap");
        require(lyrics.indexAt(10000) == 4, "last line");
        require(TimedLyrics.parse("[ar:artist]\nNo timed lyrics").lines().isEmpty(), "missing lyrics fallback");
        var bilingual = TimedLyrics.parse("[00:02]First\n[00:02.20]Second\n[00:04]Third\n[00:06]\n[00:08]Outro",
                "[00:02.20]第二句\n[00:04.15]第三句\n[00:06]Should not appear\n[00:08]Outro");
        require(bilingual.lines().get(0).translation().isEmpty(), "approximate lookup cannot steal an exact match");
        require(bilingual.lines().get(1).translation().equals("第二句"), "exact translation");
        require(bilingual.lines().get(2).translation().equals("第三句"), "nearby translation timestamp");
        require(bilingual.lines().get(3).translation().isEmpty(), "no translation in instrumental gap");
        require(bilingual.lines().get(4).translation().isEmpty(), "duplicate translation suppressed");
        require(LyricScroll.offset(225, 200, 4000) == 0, "hold at start");
        float middle = LyricScroll.offset(225, 2000, 4000);
        require(middle > 0 && middle < 225, "in-progress lyric pan");
        require(LyricScroll.offset(225, 4000, 4000) == 225, "tail visible before line changes");
        require(LyricScroll.offset(225, 7000, Long.MAX_VALUE) == 225, "last lyric holds at tail");
        System.out.println("PASS: bilingual timeline matching and lyric scroll start, movement and end");
        System.out.println("PASS: timestamped HUD lyrics, offset, repeated tags and instrumental gaps");
    }

    private static void verifyPanelNavigation() {
        int up = InputConstants.KEY_PAGEUP, down = InputConstants.KEY_PAGEDOWN;
        for (int visible = 1; visible <= 20; visible++) {
            for (int size = 0; size <= 60; size++) {
                int last = StudioLayout.maxOffset(size, visible);
                for (int row = 0; row <= last; row++) {
                    require(StudioNavigation.target(up, row, visible, last, false) == Math.max(0, row - visible), "page up bounds");
                    require(StudioNavigation.target(down, row, visible, last, false) == Math.min(last, row + visible), "page down bounds");
                    require(StudioNavigation.remoteStep(up, row, last, true, true) == (row == 0 ? -1 : 0), "previous remote page only at top");
                    require(StudioNavigation.remoteStep(down, row, last, true, true) == (row == last ? 1 : 0), "next remote page only at bottom");
                }
            }
        }
        require(StudioNavigation.remoteStep(up, 0, 0, false, false) == 0
                && StudioNavigation.remoteStep(down, 0, 0, false, false) == 0, "no remote page outside range");
        require(StudioNavigation.target(InputConstants.KEY_HOME, 4, 3, 7, true) == -1
                && StudioNavigation.target(InputConstants.KEY_END, 4, 3, 7, true) == -1, "caret navigation has priority");
        require(StudioNavigation.target(InputConstants.KEY_HOME, 4, 3, 7, false) == 0
                && StudioNavigation.target(InputConstants.KEY_END, 4, 3, 7, false) == 7, "list endpoints");
        require(StudioNavigation.sliderPercent(InputConstants.KEY_LEFT, 3, 100, false) == 0
                && StudioNavigation.sliderPercent(InputConstants.KEY_RIGHT, 299, 300, false) == 300
                && StudioNavigation.sliderPercent(InputConstants.KEY_RIGHT, 50, 100, true) == 51,
                "volume and microphone slider steps and limits");
        var bar = new StudioNavigation.Scrollbar();
        bar.press(44, 40, 20);
        require(bar.dragging() && bar.position(44, 100, 20, 40) == 20, "thumb grip does not jump");
        require(bar.position(-10, 100, 20, 40) == 0 && bar.position(150, 100, 20, 40) == 40, "drag outside track clamps");
        bar.release();
        require(!bar.dragging(), "release ends drag");
        bar.press(50, 0, 20);
        require(bar.position(50, 100, 20, 40) == 20 && bar.position(50, 20, 20, 0) == 0, "track click and empty list");
        System.out.println("PASS: panel navigation, remote boundaries, input priority and scrollbar dragging");
    }

    private static void verifyStudioLayout() {
        int navCount = MusicScreen.navigationCount();
        require(navCount == 5, "both providers share one navigation slot and SSTV opens from Tools");
        for (int width : new int[]{240, 320, 441, 442, 640, 960}) {
            for (int height = 180; height <= 480; height++) {
                var layout = StudioLayout.fit(width, height);
                require(layout.width() <= width - 12 && layout.height() <= height - 12, "studio fits viewport");
                require(layout.bodyX() + layout.bodyWidth() == layout.width() - layout.inset(), "body and player share the right inset");
                if (layout.rail()) {
                    require(layout.playerY() + StudioLayout.PLAYER_HEIGHT < layout.headingY(), "toolbar player clears the heading");
                    require(layout.navY(navCount - 2, navCount) + StudioLayout.CONTROL_HEIGHT <= layout.navY(navCount - 1, navCount),
                            "sidebar tabs remain separate");
                    require(layout.navY(navCount - 1, navCount) + StudioLayout.CONTROL_HEIGHT < layout.railToolsY(),
                            "last sidebar tab clears Tools even at the minimum sidebar height");
                }
                if (layout.compactHeight()) require(layout.pagerY() + StudioLayout.CONTROL_HEIGHT / 2
                        == StudioLayout.HEADER_CENTER_Y, "compact pager shares the header center");
                if (!layout.rail()) require(layout.navY(0, navCount) + StudioLayout.CONTROL_HEIGHT <=
                        (layout.compactHeight() ? layout.toolbarY() : layout.headingY()), "tab strip fits before content");
                require(layout.toolbarY() + StudioLayout.CONTROL_HEIGHT <= layout.listY(), "toolbar fits before rows");
                require(layout.rowCount() > 0, "tracks remain reachable in compact mode");
                for (int listStart : new int[]{layout.listY(), MusicQueuePanel.listY(layout), layout.sourceListY()}) {
                    int listEnd = layout.listBottom();
                    int stride = layout.trackStride(listStart, listEnd);
                    require(stride <= StudioLayout.TRACK_STRIDE, "song lists share a compact maximum stride");
                    int visible = StudioLayout.rowsBetween(listStart, listEnd, stride);
                    require(visible > 0, "song lists retain a visible row in short viewports");
                    require(listStart + visible * stride <= listEnd - 3, "song rows clear the bottom controls");
                }
                require(layout.sourceActionsY() >= layout.toolbarY() + StudioLayout.CONTROL_HEIGHT, "source actions clear search");
                require(layout.sourceListY() >= layout.sourceActionsY() + layout.sourceActionsHeight(), "source actions clear rows");
                require(StudioLayout.rowsBetween(layout.sourceListY(), layout.listBottom(), layout.rowHeight()) > 0,
                        "source results remain reachable in short viewports");
                int listEnd = layout.listBottom();
                require(layout.listY() + layout.rowHeight() * layout.rowCount() <= listEnd, "rows do not overlap controls");
            }
        }
        var wide = StudioLayout.fit(640, 360);
        require(StudioLayout.rowsBetween(wide.listY(), wide.listBottom(), wide.trackStride(wide.listY(), wide.listBottom())) == 5,
                "wide playback history shows five tracks per page");
        require(wide.rail() && !StudioLayout.fit(320, 360).rail(), "responsive navigation");
        require(StudioLayout.maxOffset(9, 4) == 5 && StudioLayout.maxOffset(2, 4) == 0
                && StudioLayout.maxOffset(9, 0) == 0, "scroll clamps without blank final rows");
        System.out.println("PASS: studio layout for 1,806 viewport sizes and scroll bounds");
    }

    private static void verifyStudioCaps() throws Exception {
        String root = "/assets/emotecraft_music/textures/gui/sprites/material/";
        for (String name : new String[]{"search", "search_focus", "nav_selected", "action", "outline", "disabled", "emphasis", "focus_ring"}) {
            try (var data = MusicSmoke.class.getResourceAsStream(root + name + ".png");
                 var meta = new java.io.InputStreamReader(MusicSmoke.class.getResourceAsStream(root + name + ".png.mcmeta"),
                         java.nio.charset.StandardCharsets.UTF_8)) {
                var image = javax.imageio.ImageIO.read(data);
                var slicing = com.google.gson.JsonParser.parseReader(meta).getAsJsonObject()
                        .getAsJsonObject("gui").getAsJsonObject("scaling");
                var border = slicing.getAsJsonObject("border");
                int height = slicing.get("height").getAsInt();
                int density = image.getHeight() / height;
                int cap = border.get("left").getAsInt();
                require(height >= StudioLayout.CONTROL_HEIGHT && cap == border.get("right").getAsInt()
                        && cap * 2 <= StudioLayout.CONTROL_HEIGHT, name + " keeps both corners on compact controls");
                // A complete rounded cap has reached the flat top and bottom before the slice.
                // Every source column in the stretch zone must have that same alpha profile.
                for (int x = cap * density - 1; x <= image.getWidth() - cap * density; x++) {
                    for (int y = 0; y < image.getHeight(); y++) {
                        int alpha = image.getRGB(x, y) >>> 24;
                        int middle = image.getRGB(image.getWidth() / 2, y) >>> 24;
                        require(Math.abs(alpha - middle) <= 1, name + " cuts only through the flat middle");
                    }
                }
                require(image.getRGB(0, 0) >>> 24 == 0 &&
                        image.getRGB(density, image.getHeight() / 2) >>> 24 > 0, name + " has rounded ends");
            }
        }
        System.out.println("PASS: studio continuous-corner raster and slice boundaries");
    }

    private static void verifyDisplaySpacing() {
        require(StudioTypography.separateScripts("贝多芬Sonata月光第27号").equals("贝多芬 Sonata 月光第 27 号"),
                "spaces around Latin text and numerals in Chinese titles");
        require(StudioTypography.separateScripts("ABC 中文 · 吉他／Jazz").equals("ABC 中文 · 吉他／Jazz"),
                "existing whitespace and punctuation unchanged");
        require(StudioTypography.separateScripts("𠀀Inter").equals("𠀀 Inter"), "supplementary Han glyph");
    }

    static EmotePacket roundTrip(EmotePacket packet, PacketBound side) {
        var buf = Unpooled.buffer();
        try {
            packet.write(buf, side);
            require(packet.data.skippedPackets.isEmpty() && buf.readableBytes() <= CommonData.MAX_PACKET_SIZE, "packet budget");
            return new EmotePacket(buf, side);
        } finally {
            buf.release();
        }
    }

    private static void verifyAudio(EmotePacket packet, UUID uuid) {
        var animation = packet.data.emoteData;
        require(animation != null && animation.uuid().equals(uuid), "decoded animation UUID");
        require(animation.boneAnimations().isEmpty(), "decoded empty bone tracks");
        require(animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound && sound.playable() == 57_600,
                "decoded 1.2-second Opus track");
    }

    private static void reject(MusicTracks tracks, String id) throws IOException {
        try {
            tracks.load(id);
            throw new AssertionError("unexpected acceptance: " + id);
        } catch (IOException expected) {
            // Rejected before triggering an emote.
        }
    }

    private static void verifyDirectLinkLength() throws IOException {
        String link = "https://example.com/" + "\u97f3".repeat(1_000);
        try {
            AudioSources.link(link);
            throw new AssertionError("oversized normalized URL accepted");
        } catch (MusicText.Failure expected) {
            require(expected.message().getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents,
                    "oversized normalized URL produces a localized validation error");
        }

        String limit = "https://example.com/";
        limit += "a".repeat(TrackSource.MAX_VALUE_LENGTH - limit.length());
        require(AudioSources.link(limit).value().equals(limit), "normalized link at the limit remains valid");
    }

    private static void verifyDecodeBackpressure(OpusSound.DecodedSound pcm) throws Exception {
        var attempts = new AtomicInteger();
        var ready = PreparedMusic.awaitDecoded(cancelled -> attempts.incrementAndGet() == 1
                ? CompletableFuture.failedFuture(new RejectedExecutionException("queue full"))
                : CompletableFuture.completedFuture(pcm));
        require(ready == pcm && attempts.get() == 2, "temporary decode saturation retries");

        attempts.set(0);
        var failure = new IOException("invalid Opus");
        try {
            PreparedMusic.awaitDecoded(cancelled -> {
                attempts.incrementAndGet();
                return CompletableFuture.failedFuture(failure);
            });
            throw new AssertionError("invalid audio should fail without retry");
        } catch (IOException e) {
            require(e.getCause() == failure && attempts.get() == 1, "decode failures other than saturation are not retried");
        }

        attempts.set(0);
        var requested = new CompletableFuture<java.util.function.BooleanSupplier>();
        var interrupted = new CompletableFuture<Void>();
        var worker = Thread.ofVirtual().start(() -> {
            try {
                PreparedMusic.awaitDecoded(cancelled -> {
                    attempts.incrementAndGet();
                    requested.complete(cancelled);
                    return CompletableFuture.failedFuture(new RejectedExecutionException("queue full"));
                });
                interrupted.completeExceptionally(new AssertionError("decode retry returned after cancellation"));
            } catch (InterruptedException e) {
                interrupted.complete(null);
            } catch (IOException e) {
                interrupted.completeExceptionally(e);
            }
        });
        try {
            var cancelled = requested.get(5, TimeUnit.SECONDS);
            worker.interrupt();
            interrupted.get(5, TimeUnit.SECONDS);
            require(cancelled.getAsBoolean(), "cancellation signals the upstream decoder");
        } finally {
            worker.interrupt();
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
