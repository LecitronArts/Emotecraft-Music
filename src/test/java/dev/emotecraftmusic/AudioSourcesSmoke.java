package dev.emotecraftmusic;

import com.sun.net.httpserver.HttpServer;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Standalone checks for streamed downloads and duration-aware clip conversion. */
public final class AudioSourcesSmoke {
    public static void main(String[] args) throws Exception {
        verifyChatSpeechWave();
        if ("1".equals(System.getenv("EMUSIC_QA_CHAT_SPEECH"))) verifyWindowsChatSpeech();
        verifyDownloads();
        verifyMediaError();
        verifyOriginalOpus();
        verifyEncoderTimeout();
        require(AudioSources.initialBitrate(null) == 96_000, "unknown duration starts at the upstream bitrate ceiling");
        require(AudioSources.initialBitrate(new AudioClip(0, 30_000, 0, 0)) == 96_000, "short clip starts at the upstream bitrate ceiling");
        require(AudioSources.initialBitrate(new AudioClip(0, 360_000, 0, 0)) == 21_617, "long clip accounts for the file budget");
        if (args.length != 0) {
            if (args[0].equals("--example-source")) verifySourceExample(Path.of(args[1]));
            else verifyClip(Path.of(args[0]));
        }
    }

    private static void verifyChatSpeechWave() throws Exception {
        Path wave = Files.createTempFile("emusic-test-speech-", ".wav");
        try {
            // PCM WAVEFORMATEX (18-byte fmt chunk): even without samples this file is 46 bytes.
            writeSpeechWave(wave, new byte[0]);
            require(!ChatSpeech.hasAudibleSamples(wave), "a WAV header is not speech");
            writeSpeechWave(wave, new byte[4096]);
            require(!ChatSpeech.hasAudibleSamples(wave), "silent PCM is not speech");
            byte[] samples = new byte[4096];
            samples[samples.length - 1] = 20;
            writeSpeechWave(wave, samples);
            require(ChatSpeech.hasAudibleSamples(wave), "an audible sample after silence is retained");
        } finally {
            Files.deleteIfExists(wave);
        }
    }

    private static void writeSpeechWave(Path wave, byte[] samples) throws Exception {
        var wav = java.nio.ByteBuffer.allocate(46 + samples.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        var ascii = java.nio.charset.StandardCharsets.US_ASCII;
        wav.put("RIFF".getBytes(ascii)).putInt(38 + samples.length).put("WAVEfmt ".getBytes(ascii));
        wav.putInt(18).putShort((short) 1).putShort((short) 1).putInt(22050).putInt(44100)
                .putShort((short) 2).putShort((short) 16).putShort((short) 0);
        wav.put("data".getBytes(ascii)).putInt(samples.length).put(samples);
        Files.write(wave, wav.array());
    }

    // Opt-in: these pronunciations depend on the installed Windows voice.
    private static void verifyWindowsChatSpeech() throws Exception {
        Path wave = Files.createTempFile("emusic-test-windows-speech-", ".wav");
        try {
            var sources = new AudioSources(new MusicTracks(wave.getParent()));
            require(sources.synthesizeChat(ChatSpeechSettings.DEFAULT, "!", progress -> { throw new AssertionError("silent speech reached encoding"); }) == null,
                    "the Windows voice did not pronounce !");
            for (String text : List.of("+", "&", "a")) {
                require(ChatSpeech.render(text, wave), "the Windows voice pronounced " + text);
            }
            System.out.println("PASS: Windows speech skips ! and pronounces +, & and a");
        } finally {
            Files.deleteIfExists(wave);
        }
    }

    /** Opt-in network smoke. Only run with the repository's public-audio example. */
    private static void verifySourceExample(Path script) throws Exception {
        Path directory = Files.createTempDirectory("emusic-source-playback-");
        var sources = new AudioSources(new MusicTracks(directory));
        try (var custom = sources.custom()) {
            var source = custom.importScript(script);
            custom.setActive(source.id());
            var found = sources.search("crowd");
            require(found.size() == 1 && found.getFirst().kind() == TrackSource.Kind.SOURCE, "source search result");
            var stages = new ArrayList<String>();
            var animation = sources.load(found.getFirst(), message ->
                    stages.add(((TranslatableContents) message.getContents()).getKey()));
            require(animation.length() > 20, "resolved and transcoded audio creates a playable animation");
            require(stages.equals(List.of("resolve", "download", "ffmpeg", "encode").stream()
                    .map(stage -> "emotecraft_music.playback.stage." + stage).toList()), "source playback pipeline stages");
            System.out.println("PASS: example script import → search → musicUrl → public audio download → Opus");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void verifyOriginalOpus() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path input = Files.createTempFile("emusic-original-", ".ogg");
        try (var demo = AudioSourcesSmoke.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
            byte[] bytes = demo.readAllBytes();
            Files.write(input, bytes);
            server.createContext("/media", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            var tracks = new MusicTracks(input.getParent());
            var sources = new AudioSources(tracks);
            var original = MusicTracks.sound(tracks.demo());
            var file = new TrackSource(TrackSource.Kind.FILE, input.toString(), "original");
            var link = AudioSources.link("http://127.0.0.1:" + server.getAddress().getPort() + "/media");
            var stages = new ArrayList<String>();
            java.util.function.Consumer<net.minecraft.network.chat.Component> report = message ->
                    stages.add(((TranslatableContents) message.getContents()).getKey());
            requireSameOpus(original, MusicTracks.sound(sources.load(link, report)));
            require(stages.equals(List.of("emotecraft_music.playback.stage.download")), "HTTP passthrough skips FFmpeg");
            stages.clear();
            requireSameOpus(original, MusicTracks.sound(sources.load(file, report)));
            require(stages.isEmpty(), "local Ogg passthrough skips FFmpeg");
            var full = sources.prepareClip(file, new AudioClip(0, Math.ceilDiv(original.playable(), 48), 0, 0));
            require(full.compressedBytes() == bytes.length, "whole-file clip reports original size");
            requireSameOpus(original, MusicTracks.sound(full.animation()));
            for (var clip : List.of(new AudioClip(0, 65, 0, 0), new AudioClip(517, 873, 0, 0),
                    new AudioClip(1_175, 1_300, 0, 0))) {
                stages.clear();
                var cropped = MusicTracks.sound(sources.load(link, clip, report));
                require(stages.equals(List.of("emotecraft_music.playback.stage.download")), "packet crop skips FFmpeg");
                requirePacketCrop(original, cropped, clip);
            }
            System.out.println("PASS: local Ogg, extensionless HTTP, whole clips and sample-accurate crops reuse original Opus packets");
        } finally {
            server.stop(0);
            Files.deleteIfExists(input);
        }
    }

    private static void requirePacketCrop(io.github.kosmx.emotes.common.opus.OpusSound source,
                                          io.github.kosmx.emotes.common.opus.OpusSound cropped, AudioClip clip) throws Exception {
        int start = source.preSkip() + (int) clip.startMillis() * 48;
        int expected = Math.min(source.playable(), (int) clip.endMillis() * 48) - (int) clip.startMillis() * 48;
        require(cropped.playable() == expected && cropped.decoded().get(15, TimeUnit.SECONDS).samples().length == expected,
                "crop decodes to the exact sample count");
        int remaining = start - cropped.preSkip();
        int packet = 0;
        while (remaining > 0) {
            remaining -= io.github.kosmx.emotes.common.opus.OpusPackets.sampleCount(source.data(), source.offset(packet),
                    source.length(packet), 48_000);
            packet++;
        }
        require(remaining == 0 && cropped.preSkip() >= Math.min(3_840, start), "crop starts at a packet with decoder pre-roll");
        for (int i = 0; i < cropped.packetCount(); i++) {
            int from = source.offset(packet + i);
            int to = cropped.offset(i);
            int length = cropped.length(i);
            require(source.length(packet + i) == length
                            && Arrays.equals(source.data(), from, from + length, cropped.data(), to, to + length),
                    "crop preserves every retained compressed packet");
        }
    }

    private static void requireSameOpus(io.github.kosmx.emotes.common.opus.OpusSound expected,
                                       io.github.kosmx.emotes.common.opus.OpusSound actual) {
        require(expected.playable() == actual.playable() && expected.preSkip() == actual.preSkip()
                        && expected.endTrim() == actual.endTrim() && expected.outputGain() == actual.outputGain()
                        && expected.packetCount() == actual.packetCount() && Arrays.equals(expected.data(), actual.data()),
                "reused Opus preserves original sound and timing");
        for (int i = 0; i < actual.packetCount(); i++) require(expected.offset(i) == actual.offset(i), "original packet boundary");
    }

    private static void verifyMediaError() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/song.mp3", exchange -> {
            try (exchange) {
                byte[] error = "Please try again".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, error.length);
                exchange.getResponseBody().write(error);
            }
        });
        try {
            server.start();
            var link = AudioSources.link("http://127.0.0.1:" + server.getAddress().getPort() + "/song.mp3");
            var audio = new AudioSources(new MusicTracks(Path.of(".")));
            var stages = new ArrayList<String>();
            expectFailure("emotecraft_music.error.media_response", () -> audio.load(link,
                    message -> stages.add(((TranslatableContents) message.getContents()).getKey())));
            require(stages.equals(List.of("emotecraft_music.playback.stage.download")), "text response rejected before FFmpeg");
        } finally { server.stop(0); }
    }

    private static void verifyDownloads() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/body", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[]{1, 2, 3, 4});
            }
        });
        server.createContext("/declared", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, 5);
                exchange.getResponseBody().write(new byte[5]);
            }
        });
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/body");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/status", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(404, -1); }
        });
        server.createContext("/stall", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, 0);
                var body = exchange.getResponseBody();
                body.write(1);
                body.flush();
                started.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Path target = Files.createTempFile("emusic-stream-test-", ".audio");
        try (var client = HttpBytes.client(HttpClient.Redirect.NORMAL)) {
            server.start();
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            try (var manualRedirects = HttpBytes.client(HttpClient.Redirect.NEVER)) {
                AudioSources.downloadCustomMedia(manualRedirects, origin.resolve("/redirect"), target,
                        next -> {
                            require(URI.create(next).equals(origin.resolve("/body")), "relative redirect is validated");
                            return origin.resolve("/body");
                        });
                require(Arrays.equals(Files.readAllBytes(target), new byte[]{1, 2, 3, 4}), "validated redirect downloaded audio bytes");
            }
            HttpBytes.download(client, origin.resolve("/body"), target, 4, 5);
            require(Arrays.equals(Files.readAllBytes(target), new byte[]{1, 2, 3, 4}), "exact input limit succeeds");
            expectFailure("emotecraft_music.error.download_size", () -> HttpBytes.download(client, origin.resolve("/body"), target, 3, 5));
            require(Files.size(target) <= 3, "chunked body cannot write over limit");
            expectFailure("emotecraft_music.error.download_size", () -> HttpBytes.download(client, origin.resolve("/declared"), target, 4, 5));
            var sources = new AudioSources(new MusicTracks(target.getParent()));
            var stages = new ArrayList<String>();
            var badUrl = AudioSources.link(origin.resolve("/status").toString());
            expectFailure("emotecraft_music.error.http_status", () -> sources.load(badUrl, message -> stages.add(((TranslatableContents) message.getContents()).getKey())));
            require(stages.equals(List.of("emotecraft_music.playback.stage.download")), "failed request reports only the download stage");
            expectFailure("emotecraft_music.error.request_timeout", () -> HttpBytes.download(client, origin.resolve("/stall"), target, 4, 2));
            require(started.getCount() == 0, "deadline covered an already-started body");
            Thread.currentThread().interrupt();
            try {
                HttpBytes.download(client, origin.resolve("/body"), target, 4, 5);
                throw new AssertionError("download accepted interruption");
            } catch (InterruptedException expected) {
                require(!Thread.currentThread().isInterrupted(), "interruption propagated to the caller");
            }
        } finally {
            release.countDown();
            server.stop(0);
            Files.deleteIfExists(target);
        }
        System.out.println("PASS: streamed byte limit, declared and chunked overflow, HTTP status, body timeout, progress, interruption");
    }

    private static void verifyEncoderTimeout() throws Exception {
        Path output = Files.createTempFile("emusic-fit-test-", ".opus");
        try (var demo = AudioSourcesSmoke.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
            byte[] validOpus = demo.readAllBytes();
            var sources = new AudioSources(new MusicTracks(output.getParent()));
            var clip = new AudioClip(0, 360_000, 0, 0);
            var attempts = new java.util.concurrent.atomic.AtomicInteger();
            var kept = sources.fitOpus(output, clip, (bitrate, vbr) -> {
                if (attempts.incrementAndGet() == 1) {
                    Files.write(output, validOpus);
                    return 360_000_000;
                }
                Files.write(output, new byte[0]); // A cancelled optimization can leave an invalid output on disk.
                throw new AudioSources.ConversionTimeout();
            });
            require(attempts.get() == 2 && kept.compressedBytes() == validOpus.length,
                    "optional timeout returns the validated first result even after the output was overwritten");
            expectFailure("emotecraft_music.error.convert_timeout", () -> sources.fitOpus(output, clip, (bitrate, vbr) -> {
                throw new AudioSources.ConversionTimeout();
            }));
            attempts.set(0);
            try {
                sources.fitOpus(output, clip, (bitrate, vbr) -> {
                    if (attempts.incrementAndGet() == 1) {
                        Files.write(output, validOpus);
                        return 360_000_000;
                    }
                    Thread.currentThread().interrupt();
                    throw new AudioSources.ConversionTimeout();
                });
                throw new AssertionError("timeout fallback ignored a racing interrupt");
            } catch (InterruptedException expected) {
                require(attempts.get() == 2, "interruption propagates after a valid result exists");
            }
        } finally {
            Files.deleteIfExists(output);
        }
        System.out.println("PASS: keeps validated Opus on optional timeout, propagates initial timeout and racing interruption");
    }

    private static void verifyClip(Path cache) throws Exception {
        var runtime = new FfmpegRuntime(cache);
        Path input = Files.createTempFile("emusic-long-clip-", ".flac");
        try {
            Process process = new ProcessBuilder(runtime.executable(), "-nostdin", "-loglevel", "error", "-y", "-f", "lavfi",
                    "-i", "anoisesrc=color=pink:amplitude=0.15:seed=17", "-t", "365", "-ar", "24000", "-c:a", "flac", input.toString())
                    .inheritIO().start();
            try {
                require(process.waitFor(45, TimeUnit.SECONDS) && process.exitValue() == 0, "generate long fixture");
            } finally {
                if (process.isAlive()) process.destroyForcibly().onExit().join();
            }
            var sources = new AudioSources(new MusicTracks(input.getParent()), runtime);
            var source = new TrackSource(TrackSource.Kind.FILE, input.toString(), "Long clip fixture");
            require(sources.clipDuration(source) == 365_000, "probe reports source duration");
            var prepared = sources.prepareClip(source, new AudioClip(2_000, 362_000, 500, 500));
            require(prepared.animation().length() == 7_202, "clip keeps full playable length");
            require(prepared.compressedBytes() > 0 && prepared.compressedBytes() <= MusicTracks.MAX_FILE_BYTES, "long clip meets the file budget");
            var demo = new TrackSource(TrackSource.Kind.DEMO, "demo", "Demo");
            var trimmed = MusicTracks.sound(sources.load(demo, new AudioClip(0, 500, 0, 0)));
            require(trimmed.playable() == 24_000, "partial Opus clip preserves exact requested duration");
            var stages = new ArrayList<String>();
            sources.load(source, new AudioClip(2_000, 3_000, 100, 100), message -> stages.add(((TranslatableContents) message.getContents()).getKey()));
            require(stages.equals(List.of("emotecraft_music.playback.stage.ffmpeg", "emotecraft_music.playback.stage.encode")), "clip progress order");
            System.out.printf("PASS: 365 s source probe, 360 s clip with fades (%d bytes), encode progress%n", prepared.compressedBytes());
        } finally {
            Files.deleteIfExists(input);
        }
    }

    private static void expectFailure(String key, CheckedAction action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected " + key);
        } catch (MusicText.Failure expected) {
            require(key.equals(expected.getMessage()), "expected " + key + ", got " + expected.getMessage());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private interface CheckedAction { void run() throws Exception; }
}
