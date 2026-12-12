package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.common.opus.OpusFormatException;
import io.github.kosmx.emotes.common.opus.OpusSound;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class AudioSources {
    private static final int MAX_INPUT = 35 * 1024 * 1024;
    private static final int MAX_SECONDS = 360;
    private static final byte[] OGG_CAPTURE_PATTERN = {'O', 'g', 'g', 'S'};
    private static final int MIN_OPUS_BITRATE = 6_000;
    // Emotecraft limits actual Opus bitrate. libopus VBR can undershoot its requested bitrate,
    // so search above that limit only when the output still passes the upstream reader.
    static final int MAX_OPUS_STREAM_RATE = 96_000;
    private static final int MAX_OPUS_TARGET = 128_000;
    // Ogg pages and tags aren't sent on the wire. This estimate guides the search;
    // the upstream reader and both packet serializers make the final decision.
    private static final int OGG_OVERHEAD_ESTIMATE = 200;
    // The file is fully encoded before playback; fewer pages leave more room for Opus packets.
    private static final String OGG_PAGE_DURATION_MICROS = "4000000";
    // Keep PCM in float through the Opus handoff and improve alias rejection when the source needs resampling.
    static final String OPUS_PCM_FILTER = "aresample=48000:ochl=mono:osf=flt:filter_size=96";
    private static final int VBR_ATTEMPTS = 6;
    private static final Consumer<Component> IGNORE_PROGRESS = message -> {};
    private final HttpClient downloads = HttpBytes.client(HttpClient.Redirect.NORMAL);
    // Script-resolved URLs must not redirect around the host checks done by the runtime.
    private final HttpClient customDownloads = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(java.time.Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final MusicTracks tracks;
    private final CustomMusicSources custom;
    private final NeteaseMusic netease;

    NeteaseMusic netease() { return netease; }

    CustomMusicSources custom() { return custom; }

    private final FfmpegRuntime ffmpeg;

    AudioSources(MusicTracks tracks) { this(tracks, new RuntimeSetup(tracks.directory().resolve("runtime"))); }

    AudioSources(MusicTracks tracks, RuntimeSetup runtime) {
        this(tracks, new FfmpegRuntime(runtime), runtime);
    }

    AudioSources(MusicTracks tracks, FfmpegRuntime ffmpeg) {
        this(tracks, ffmpeg, new RuntimeSetup(tracks.directory().resolve("runtime")));
    }

    private AudioSources(MusicTracks tracks, FfmpegRuntime ffmpeg, RuntimeSetup runtime) {
        this.tracks = tracks;
        this.ffmpeg = ffmpeg;
        this.custom = new CustomMusicSources(tracks.directory().resolve("sources"), runtime);
        this.netease = new NeteaseMusic(tracks.directory(), runtime);
    }

    static TrackSource link(String input) throws MusicText.Failure {
        URI uri = httpUri(input.strip());
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        String normalized = uri.toASCIIString();
        if (normalized.length() > TrackSource.MAX_VALUE_LENGTH) {
            throw new MusicText.Failure("emotecraft_music.error.invalid_link");
        }
        return new TrackSource(TrackSource.Kind.URL, normalized,
                name.isBlank() ? host : URLDecoder.decode(name.replace("+", "%2B"), StandardCharsets.UTF_8));
    }

    List<TrackSource> search(String query) throws IOException, InterruptedException {
        return custom.search(query);
    }

    List<TrackSource> search(String query, String expectedSourceId) throws IOException, InterruptedException {
        return custom.search(query, expectedSourceId);
    }

    Animation load(TrackSource source) throws IOException, InterruptedException {
        return load(source, null, IGNORE_PROGRESS);
    }

    Animation load(TrackSource source, AudioClip clip) throws IOException, InterruptedException {
        return load(source, clip, IGNORE_PROGRESS);
    }

    Animation load(TrackSource source, Consumer<Component> progress) throws IOException, InterruptedException {
        return load(source, null, progress);
    }

    /** Progress is reported on the loading thread. UI callers must dispatch to the client thread. */
    Animation load(TrackSource source, AudioClip clip, Consumer<Component> progress) throws IOException, InterruptedException {
        if (clip != null) {
            return switch (source.kind()) {
                case LIBRARY -> prepareAudio(tracks.sourceFile(source.value()), clip, progress).animation();
                case FILE -> prepareClip(source, clip, progress).animation();
                case URL -> online(downloads, httpUri(source.value()), clip, progress);
                case DEMO -> {
                    var temporary = Files.createTempFile("emusic-demo-", ".opus");
                    try (var input = AudioSources.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
                        if (input == null) throw new MusicText.Failure("emotecraft_music.error.demo_missing");
                        Files.copy(input, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        yield prepareAudio(temporary, clip, progress).animation();
                    } finally { Files.deleteIfExists(temporary); }
                }
                case SOURCE -> customOnline(source, clip, progress);
                case NETEASE_ONLINE -> prepareNetease(source, clip, progress).animation();
                case CHAT_SPEECH -> throw new MusicText.Failure("emotecraft_music.chat_speech.temporary");
            };
        }
        return switch (source.kind()) {
            case LIBRARY -> tracks.load(source.value());
            case DEMO -> tracks.demo();
            case FILE -> file(Path.of(source.value()), progress);
            case URL -> online(downloads, httpUri(source.value()), null, progress);
            case SOURCE -> customOnline(source, null, progress);
            case NETEASE_ONLINE -> prepareNetease(source, null, progress).animation();
            case CHAT_SPEECH -> throw new MusicText.Failure("emotecraft_music.chat_speech.temporary");
        };
    }

    /** Returns null if the voice produced no audible speech. */
    Animation synthesizeChat(ChatSpeechSettings settings, String message, Consumer<Component> progress)
            throws IOException, InterruptedException {
        Path wave = Files.createTempFile("emusic-speech-", ".wav");
        try {
            if (!ChatSpeechService.DEFAULT.render(settings, message, wave)) return null;
            return prepareAudio(wave, null, progress).animation();
        } finally {
            Files.deleteIfExists(wave);
        }
    }

    private static void stage(Consumer<Component> report, String stage, String fallback) {
        report.accept(Component.translatableWithFallback("emotecraft_music.playback.stage." + stage, fallback));
    }

    private Animation customOnline(TrackSource source, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        stage(report, "resolve", "Resolving the custom source…");
        try {
            return custom.play(source.value(), uri -> online(customDownloads, uri, clip, report));
        } catch (MusicText.Failure e) {
            throw e;
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.error.source_resolve");
        }
    }

    private Animation online(HttpClient client, URI uri, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        return prepareOnline(client, uri, clip, report).animation();
    }

    private MusicClipScreen.PreparedClip prepareNetease(TrackSource source, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        stage(report, "resolve", "Resolving the music source…");
        return prepareOnline(customDownloads, netease.resolve(source), clip, report);
    }

    private MusicClipScreen.PreparedClip prepareOnline(HttpClient client, URI uri, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        stage(report, "download", "Downloading audio…");
        Path input = Files.createTempFile("emusic-download-", ".audio");
        try {
            try {
                if (client == customDownloads) downloadCustomMedia(client, uri, input, LxScriptRuntime::mediaUri);
                else HttpBytes.download(client, uri, input, MAX_INPUT, 30, AudioSources::isErrorDocument);
            } catch (HttpTimeoutException e) {
                throw new MusicText.Failure(e, "emotecraft_music.error.request_timeout");
            } catch (MusicText.Failure e) {
                throw e;
            } catch (IOException e) {
                throw new MusicText.Failure(e, "emotecraft_music.error.download");
            }
            return prepareAudio(input, clip, report);
        } finally {
            Files.deleteIfExists(input);
        }
    }

    @FunctionalInterface
    interface MediaDestination {
        URI check(String location) throws IOException, InterruptedException;
    }

    static void downloadCustomMedia(HttpClient client, URI uri, Path target, MediaDestination destination)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        var visited = new java.util.HashSet<URI>();
        for (int hop = 0; ; hop++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new MusicText.Failure("emotecraft_music.error.request_timeout");
            int seconds = (int) Math.ceil(remaining / 1_000_000_000.0);
            visited.add(uri);
            try {
                HttpBytes.download(client, uri, target, MAX_INPUT, seconds, AudioSources::isErrorDocument);
                return;
            } catch (HttpBytes.Redirect redirect) {
                if (hop == 4 || redirect.location.isBlank() || redirect.location.length() > 8192) throw redirect;
                URI next;
                try { next = uri.resolve(redirect.location); }
                catch (IllegalArgumentException e) { throw redirect; }
                if (visited.contains(next)) throw redirect;
                uri = destination.check(next.toASCIIString());
            }
        }
    }

    private static boolean isErrorDocument(java.net.http.HttpHeaders headers) {
        String type = headers.firstValue("Content-Type").orElse("").split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "text/html", "text/plain", "application/json", "application/xml", "text/xml", "application/xhtml+xml" -> true;
            default -> type.endsWith("+json") || type.endsWith("+xml");
        };
    }

    private Animation file(Path file, Consumer<Component> report) throws IOException, InterruptedException {
        validateFile(file);
        // Preserve historical loop playback only for explicitly opened local .opus files.
        boolean allowLoop = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".opus");
        var original = originalOpus(file, null, allowLoop);
        return original != null ? original.animation() : encodeToBudget(file, null, report).animation();
    }

    private static void validateFile(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new MusicText.Failure("emotecraft_music.error.file_missing");
        if (Files.size(file) > MAX_INPUT) throw new MusicText.Failure("emotecraft_music.error.file_size");
    }

    long clipDuration(TrackSource source) throws IOException, InterruptedException {
        if (source.kind() == TrackSource.Kind.NETEASE_ONLINE) {
            String duration = OnlineTrackDetails.field(NeteaseMusic.trackInfo(source), "duration");
            if (duration.matches("[1-9][0-9]{0,8}")) return Long.parseLong(duration);
            throw new MusicText.Failure("emotecraft_music.error.audio_invalid");
        }
        Path file = Path.of(source.value());
        validateFile(file);
        Path diagnostic = Files.createTempFile("emusic-probe-", ".log");
        Process process = null;
        try {
            process = new ProcessBuilder(ffmpeg.executable(), "-nostdin", "-hide_banner", "-protocol_whitelist", "file,pipe",
                    "-format_whitelist", INPUT_FORMATS, "-i", file.toAbsolutePath().toString(),
                    "-map", "0:a:0", "-t", "0.05", "-f", "null", "-")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(diagnostic.toFile()).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new MusicText.Failure("emotecraft_music.error.convert_timeout");
            if (process.exitValue() != 0) throw new MusicText.Failure("emotecraft_music.error.audio_invalid");
            String text;
            try (var input = Files.newInputStream(diagnostic)) {
                text = new String(input.readNBytes(65536), StandardCharsets.UTF_8);
            }
            var duration = java.util.regex.Pattern.compile("Duration: (\\d+):(\\d+):(\\d+)\\.(\\d+)").matcher(text);
            if (!duration.find()) throw new MusicText.Failure("emotecraft_music.error.audio_invalid");
            return Long.parseLong(duration.group(1)) * 3_600_000L + Long.parseLong(duration.group(2)) * 60_000L
                    + Long.parseLong(duration.group(3)) * 1_000L + Integer.parseInt((duration.group(4) + "000").substring(0, 3));
        } finally {
            terminate(process);
            Files.deleteIfExists(diagnostic);
        }
    }

    MusicClipScreen.PreparedClip prepareClip(TrackSource source, AudioClip clip) throws IOException, InterruptedException {
        return source.kind() == TrackSource.Kind.NETEASE_ONLINE ? prepareNetease(source, clip, IGNORE_PROGRESS)
                : prepareClip(source, clip, IGNORE_PROGRESS);
    }

    private MusicClipScreen.PreparedClip prepareClip(TrackSource source, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        Path file = Path.of(source.value());
        validateFile(file);
        return prepareAudio(file, clip, report);
    }

    private static final String INPUT_FORMATS = "mp3,flac,wav,ogg,mov,aac,aiff,matroska,webm,wv,ape,asf";

    static int initialBitrate(AudioClip clip) {
        if (clip == null) return MAX_OPUS_STREAM_RATE;
        // Reserve 5% for Ogg framing and VBR variation. Later passes still use the measured output.
        long target = (long) MusicTracks.MAX_FILE_BYTES * 8_000 * 95 / (clip.durationMillis() * 100);
        return (int) Math.clamp(target, MIN_OPUS_BITRATE, MAX_OPUS_STREAM_RATE);
    }

    static final class ConversionTimeout extends MusicText.Failure {
        ConversionTimeout() { super("emotecraft_music.error.convert_timeout"); }
    }

    private MusicClipScreen.PreparedClip prepareAudio(Path input, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        var original = originalOpus(input, clip, false);
        return original != null ? original : encodeToBudget(input, clip, report);
    }

    private MusicClipScreen.PreparedClip originalOpus(Path input, AudioClip clip, boolean allowLoop)
            throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        if (clip != null && (clip.fadeInMillis() != 0 || clip.fadeOutMillis() != 0)) return null;
        try {
            long bytes = Files.size(input);
            if (bytes < OGG_CAPTURE_PATTERN.length || bytes > MusicTracks.MAX_FILE_BYTES) return null;
            try (var stream = Files.newInputStream(input)) {
                if (!java.util.Arrays.equals(stream.readNBytes(OGG_CAPTURE_PATTERN.length), OGG_CAPTURE_PATTERN)) return null;
            }
            // Same reader and bidirectional wire validation as a newly encoded track.
            var animation = tracks.external(input, MAX_SECONDS);
            var sound = MusicTracks.sound(animation);
            if (!allowLoop && sound.loopStart() != OpusSound.NO_LOOP) return null;
            if (clip == null || (clip.startMillis() == 0 && clip.durationMillis() * 48 >= sound.playable())) {
                return new MusicClipScreen.PreparedClip(animation, bytes);
            }
            var sliced = MusicOpusCrop.slice(sound, clip);
            if (sliced == null) return null;
            Path staging = Files.createTempFile("emusic-opus-crop-", ".opus");
            try {
                sliced.write(staging);
                var validated = tracks.external(staging, MAX_SECONDS);
                if (MusicTracks.sound(validated).playable() != sliced.playable()) return null;
                return new MusicClipScreen.PreparedClip(validated, Files.size(staging));
            } finally {
                Files.deleteIfExists(staging);
            }
        } catch (IOException incompatible) {
            return null;
        } finally {
            if (Thread.interrupted()) throw new InterruptedException();
        }
    }

    private MusicClipScreen.PreparedClip encodeToBudget(Path input, AudioClip clip, Consumer<Component> report)
            throws IOException, InterruptedException {
        stage(report, "ffmpeg", "Preparing FFmpeg…");
        String executable = ffmpeg.executable();
        stage(report, "encode", "Converting audio…");
        Path output = Files.createTempFile("emusic-", ".opus");
        Path progress = output.resolveSibling(output.getFileName() + ".progress");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        try {
            return fitOpus(output, clip, (bitrate, vbr) -> encode(executable, input, output, progress, bitrate, vbr, deadline, clip));
        } finally {
            try {
                Files.deleteIfExists(progress);
            } finally {
                Files.deleteIfExists(output);
            }
        }
    }

    @FunctionalInterface
    interface OpusEncoder {
        long encode(int bitrate, String vbr) throws IOException, InterruptedException;
    }

    MusicClipScreen.PreparedClip fitOpus(Path output, AudioClip clip, OpusEncoder encoder)
            throws IOException, InterruptedException {
        int bitrate = initialBitrate(clip);
        int highestUntried = MAX_OPUS_TARGET;
        int bestBitrate = 0;
        MusicClipScreen.PreparedClip best = null;
        long budget = 0;
        long durationMicros = 0;
        for (int attempt = 0; attempt < VBR_ATTEMPTS; attempt++) {
            try {
                durationMicros = encoder.encode(bitrate, "on");
            } catch (ConversionTimeout timeout) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (best != null) return best;
                throw timeout;
            }
            if (Thread.interrupted()) throw new InterruptedException();
            // FFmpeg's packet timestamps can include encoder padding. MusicTracks checks the exact playable length.
            if (durationMicros > TimeUnit.SECONDS.toMicros(MAX_SECONDS) + 100_000) {
                throw new MusicText.Failure("emotecraft_music.error.track_duration", MAX_SECONDS);
            }
            budget = Math.min(MusicTracks.MAX_FILE_BYTES,
                    durationMicros * MAX_OPUS_STREAM_RATE / 8_000_000L + OGG_OVERHEAD_ESTIMATE);
            long bytes = Files.size(output);
            MusicClipScreen.PreparedClip candidate = null;
            if (bytes > 0 && bytes <= MusicTracks.MAX_FILE_BYTES) {
                try {
                    candidate = new MusicClipScreen.PreparedClip(tracks.external(output, MAX_SECONDS), bytes);
                } catch (OpusFormatException | MusicTracks.PacketBudgetExceeded rejected) {
                    // A generated stream can fit the Ogg budget but exceed the upstream wire rate or size.
                }
            }
            if (candidate != null) {
                best = candidate;
                bestBitrate = bitrate;
                if (bytes * 100 >= budget * 99 || bitrate == MAX_OPUS_TARGET) return best;
            } else {
                highestUntried = bitrate - 1;
            }

            int lowestUntried = Math.max(MIN_OPUS_BITRATE, bestBitrate + 1);
            if (lowestUntried > highestUntried || highestUntried - bestBitrate < 100) break;
            // Estimate the next target from the encoder's actual output. Bisect when the estimate stalls.
            int estimate = (int) (bitrate * budget * 995 / (Math.max(1, bytes) * 1000));
            if (candidate == null && bytes <= MusicTracks.MAX_FILE_BYTES) {
                estimate = Math.min(estimate, bitrate * 96 / 100);
            }
            estimate = Math.clamp(estimate, lowestUntried, highestUntried);
            if (Math.abs(estimate - bitrate) < 100) {
                estimate = (lowestUntried + highestUntried) / 2;
            }
            bitrate = estimate;
        }
        if (best != null) return best;

        // A bounded CBR retry handles material whose VBR output does not converge within the search.
        int fallback = (int) (Math.min(MAX_OPUS_STREAM_RATE,
                (long) MusicTracks.MAX_FILE_BYTES * 8_000_000L / durationMicros) * 93 / 100);
        encoder.encode(Math.clamp(fallback, MIN_OPUS_BITRATE, MAX_OPUS_TARGET), "off");
        if (Thread.interrupted()) throw new InterruptedException();
        return new MusicClipScreen.PreparedClip(tracks.external(output, MAX_SECONDS), Files.size(output));
    }

    private static long encode(String executable, Path input, Path output, Path progress, int bitrate, String vbr, long deadline, AudioClip clip)
            throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        if (deadline - System.nanoTime() <= 0) throw new ConversionTimeout();
        Process process;
        try {
            var command = new ArrayList<>(List.of(executable, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-progress", "pipe:1", "-protocol_whitelist", "file,pipe", "-format_whitelist", INPUT_FORMATS));
            if (clip != null) command.addAll(List.of("-ss", seconds(clip.startMillis())));
            command.addAll(List.of("-i", input.toAbsolutePath().toString(), "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-ac", "1", "-ar", "48000",
                    "-t", clip == null ? Integer.toString(MAX_SECONDS + 1) : seconds(clip.durationMillis())));
            var filters = new ArrayList<String>();
            if (clip != null && clip.fadeInMillis() > 0) filters.add("afade=t=in:d=" + seconds(clip.fadeInMillis()));
            if (clip != null && clip.fadeOutMillis() > 0) filters.add("afade=t=out:st="
                    + seconds(clip.durationMillis() - clip.fadeOutMillis()) + ":d=" + seconds(clip.fadeOutMillis()));
            filters.add(OPUS_PCM_FILTER);
            command.addAll(List.of("-af", String.join(",", filters)));
            command.addAll(List.of("-c:a", "libopus", "-application", "audio", "-compression_level", "10",
                    "-frame_duration", "40", "-b:a", Integer.toString(bitrate), "-vbr", vbr,
                    "-page_duration", OGG_PAGE_DURATION_MICROS, "-f", "opus", output.toString()));
            process = new ProcessBuilder(command)
                    .redirectOutput(progress.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.error.ffmpeg_launch");
        }
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !process.waitFor(remaining, TimeUnit.NANOSECONDS)) throw new ConversionTimeout();
            if (process.exitValue() != 0) throw new MusicText.Failure("emotecraft_music.error.audio_invalid");
            return encodedDuration(progress);
        } finally {
            terminate(process);
        }
    }

    private static void terminate(Process process) {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            process.onExit().join();
        }
    }

    private static String seconds(long millis) {
        return String.format(Locale.ROOT, "%d.%03d", millis / 1000, millis % 1000);
    }

    private static long encodedDuration(Path progress) throws IOException {
        long duration = 0;
        for (String line : Files.readAllLines(progress)) {
            if (!line.startsWith("out_time_us=")) continue;
            try {
                duration = Math.max(duration, Long.parseLong(line.substring("out_time_us=".length())));
            } catch (NumberFormatException ignored) {
                // FFmpeg reports N/A until it has emitted a timestamp.
            }
        }
        if (duration <= 0) throw new MusicText.Failure("emotecraft_music.error.empty_track");
        return duration;
    }


    private static URI httpUri(String value) throws MusicText.Failure {
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException e) { throw new MusicText.Failure(e, "emotecraft_music.error.invalid_link"); }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) throw new MusicText.Failure("emotecraft_music.error.http_link");
        return uri;
    }
}
