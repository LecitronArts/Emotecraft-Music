package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.api.events.client.ClientEmoteAPI;
import io.github.kosmx.emotes.api.events.client.ClientEmoteEvents;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static dev.emotecraftmusic.MusicText.tr;

/** Owns SSTV playback and exposes transfer state exclusively on the client thread. */
final class SstvTransfer {
    static final int WIDTH = SstvRobot36.WIDTH;
    static final int HEIGHT = SstvRobot36.HEIGHT;
    enum Mode { DIGITAL, ROBOT36 }
    enum Phase { PREPARING, SENDING, COMPLETE, INTERRUPTED, FAILED }
    /** The frozen image is shared read-only by the encoder and HUD. */
    record Transmission(long id, String name, int[] argb, Phase phase, float progress, int lines, int width, int height, boolean digital) {
        boolean active() { return phase == Phase.PREPARING || phase == Phase.SENDING; }

        Transmission withProgress(Phase next, float fraction, int rows) {
            return new Transmission(id, name, argb, next, fraction, rows, width, height, digital);
        }

    }
    /** Pixel array is read-only to consumers. Only rows below lines are ready for display. */
    record Reception(long id, String sender, int[] argb, int lines, boolean complete, boolean interrupted,
                     int width, int height, float progress, boolean digital, boolean local) {
        Reception(long id, String sender, int[] argb, int lines, boolean complete, boolean interrupted) {
            this(id, sender, argb, lines, complete, interrupted, WIDTH, HEIGHT, lines / (float) HEIGHT, false, false);
        }
    }
    record Snapshot(Transmission send, Reception receive) {}
    record DetectedImage(SstvRobot36.Image robot, SstvDigitalImage.Result digital) {}
    /** Retains the exact encoded audio that produced the displayed effect. */
    record Preview(PreparedMusic audio, int[] pixels, int startSample, SstvDigitalImage.Result digital) {
        int width() { return digital == null ? WIDTH : digital.image().width(); }
        int height() { return digital == null ? HEIGHT : digital.image().height(); }
    }

    private static final int[] EMPTY = new int[0];

    private static final System.Logger LOG = System.getLogger(SstvTransfer.class.getName());
    private static final String KEY = "emotecraft_music.sstv.";
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final int DOWNLOAD_TIMEOUT_SECONDS = 15;
    private static final long MAX_PIXELS = 40_000_000;
    private static final java.util.concurrent.ExecutorService ENCODER = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("emotecraft-sstv-encode").factory());
    private static final ThreadPoolExecutor DETECTOR = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), Thread.ofVirtual().name("emotecraft-sstv-detect").factory(),
            new ThreadPoolExecutor.DiscardPolicy());
    private static Level world;
    private static long receiveId;
    private static long sendId;
    private static Receive incoming;
    private static Reception received;
    private static Reception localReceived;
    private static Send outgoing;
    private static Transmission transmission;

    private static final class Send {
        final LocalPlayer player;
        final Level world;
        final int startSample;
        final SstvDigitalImage.Result digital;
        Future<?> task;
        PreparedMusic prepared;
        DetectedImage localImage;
        long deadline;
        boolean started;

        Send(LocalPlayer player, Level world, Preview preview) {
            this.player = player;
            this.world = world;
            this.startSample = preview.startSample();
            this.digital = preview.digital();
        }
    }

    private static final class Receive {
        final RemotePlayer player;
        final Animation animation;
        final DetectedImage image;

        Receive(RemotePlayer player, Animation animation, DetectedImage image) {
            this.player = player;
            this.animation = animation;
            this.image = image;
        }
    }

    static void register() { ClientEmoteEvents.EMOTE_PLAY.register(SstvTransfer::observe); }

    static Snapshot snapshot() {
        // Keep the local result next to its sending preview while the transfer plays.
        if (localReceived != null && outgoing != null && outgoing.localImage != null) {
            return new Snapshot(transmission, localReceived);
        }
        if (localReceived == null || incoming != null || (received != null && received.id() > localReceived.id())) {
            return new Snapshot(transmission, received);
        }
        return new Snapshot(transmission, localReceived);
    }
    static boolean busy() { return outgoing != null; }

    static boolean owns(Object player) {
        return outgoing != null && outgoing.player == player && outgoing.prepared != null;
    }

    static int send(MusicMod mod, Minecraft client, String name, Preview preview, BiConsumer<Component, Boolean> report) {
        if (!(client.player instanceof IPlayerEntity emotes) || client.level == null) {
            report.accept(tr("emotecraft_music.playback.world_required"), true);
            return 0;
        }
        if (mod.busy() || mod.playing(client) != null || emotes.isPlayingEmote()) {
            report.accept(tr(KEY + "send_busy"), true);
            return 0;
        }
        var request = new Send(client.player, client.level, preview);
        outgoing = request;
        boolean digital = preview.digital() != null;
        transmission = new Transmission(++sendId, name, preview.pixels(),
                Phase.PREPARING, 0, 0, preview.width(), preview.height(), digital);
        request.task = ENCODER.submit(() -> {
            try {
                var animation = MusicTracks.externalReplay(MusicTracks.sound(preview.audio().animation()));
                var prepared = new PreparedMusic(animation, preview.audio().pcm());
                var detected = detectImage(prepared.pcm().samples());
                if (detected == null) throw new IOException("Unable to recognize outgoing image audio");
                client.execute(() -> start(client, request, prepared, detected, report));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Unable to prepare SSTV", e);
                client.execute(() -> {
                    if (outgoing == request) {
                        finishSend(Phase.FAILED);
                        report.accept(MusicText.failure(e, tr(KEY + "send_failed")), true);
                    }
                });
            }
        });
        return 1;
    }

    private static void start(Minecraft client, Send request, PreparedMusic prepared, DetectedImage detected,
                              BiConsumer<Component, Boolean> report) {
        if (outgoing != request || client.level != request.world || client.player != request.player) return;
        if (((IPlayerEntity) request.player).isPlayingEmote()) {
            finishSend(Phase.INTERRUPTED);
            report.accept(tr(KEY + "send_busy"), true);
            return;
        }
        request.prepared = prepared;
        request.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        if (!MusicMod.playLocalAudio(request.player, prepared.animation(), 0)) {
            finishSend(Phase.FAILED);
            report.accept(tr("emotecraft_music.playback.start_refused"), true);
            return;
        }
        request.localImage = detected;
        localReceived = beginReception(++receiveId, request.player.getDisplayName().getString(), detected, true);
        transmission = transmission.withProgress(Phase.SENDING, 0, 0);
    }

    static int cancelSend(Minecraft client, BiConsumer<Component, Boolean> report) {
        var request = outgoing;
        if (request == null || request.player != client.player) return 0;
        if (request.prepared != null && ((IPlayerEntity) request.player).emotecraft$getEmote()
                .getCurrentAnimationInstance() == request.prepared.animation() && !ClientEmoteAPI.stopEmote()) {
            report.accept(tr("emotecraft_music.playback.stop_refused"), true);
            return 0;
        }
        request.task.cancel(true);
        finishSend(Phase.INTERRUPTED);
        return 1;
    }

    private static void finishSend(Phase phase) {
        float progress = phase == Phase.COMPLETE ? 1 : transmission.progress();
        int lines = phase == Phase.COMPLETE ? transmission.height() : transmission.lines();
        transmission = transmission.withProgress(phase, progress, lines);
        if (outgoing.localImage != null && localReceived != null) {
            localReceived = advanceReception(localReceived, outgoing.localImage, 0, true);
        }
        outgoing = null;
    }

    private static void tickSend(Minecraft client) {
        var request = outgoing;
        if (request == null) return;
        if (request.player != client.player || request.world != client.level) {
            request.task.cancel(true);
            outgoing = null;
            transmission = null;
            return;
        }
        if (request.prepared == null) return;
        var controller = ((IPlayerEntity) request.player).emotecraft$getEmote();
        if (controller.getCurrentAnimationInstance() == request.prepared.animation()) {
            request.started = true;
            var sound = (OpusSound) request.prepared.animation().data().getRaw(SongPacket.OPUS_KEY);
            float played = controller.getAnimationTime() * SstvRobot36.RATE;
            if (localReceived != null && request.localImage != null) {
                localReceived = advanceReception(localReceived, request.localImage, (long) played, false);
            }
            float fraction = played / sound.playable();
            if (fraction >= 1) finishSend(Phase.COMPLETE);
            else if (request.digital != null) {
                int rows = Math.max(transmission.lines(), request.digital.visibleRows((long) played));
                transmission = transmission.withProgress(Phase.SENDING, Math.max(transmission.progress(), fraction), rows);
            } else {
                int lines = playedLines((long) played, request.startSample, transmission.lines(), HEIGHT);
                transmission = transmission.withProgress(Phase.SENDING, Math.clamp(fraction, transmission.progress(), 1), lines);
            }
        } else if (request.started || System.nanoTime() - request.deadline >= 0) {
            finishSend(Phase.INTERRUPTED);
        }
    }

    static Preview preview(Path file, FfmpegRuntime ffmpeg, MusicTracks tracks, Mode mode)
            throws IOException, InterruptedException {
        if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) throw new IOException("Image too large or unavailable");
        try (var input = Files.newInputStream(file)) {
            return preview(input, ffmpeg, tracks, mode);
        }
    }

    private static Preview preview(InputStream input, FfmpegRuntime ffmpeg, MusicTracks tracks, Mode mode)
            throws IOException, InterruptedException {
        var source = readSource(input);
        if (mode == Mode.ROBOT36) return effect(encode(ffmpeg, tracks, wave -> SstvRobot36.writeWave(robotPixels(source), wave)));
        var encoded = SstvDigitalImage.encode(source);
        return digitalEffect(encode(ffmpeg, tracks, wave -> SstvOfdm.writeWave(encoded, wave)));
    }

    static Preview digitalEffect(Animation animation) throws IOException, InterruptedException {
        var audio = PreparedMusic.decode(animation);
        var frame = SstvOfdm.decode(audio.pcm().samples());
        if (frame == null) throw new IOException("Digital image frame could not be decoded");
        var result = SstvDigitalImage.decode(frame);
        if (!result.complete()) throw new IOException("Digital image checksum failed");
        return new Preview(audio, result.image().argb(), 0, result);
    }

    static URI imageLink(String address) {
        try {
            URI uri = URI.create(address.strip());
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null ? uri : null;
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    static Preview preview(URI uri, FfmpegRuntime ffmpeg, MusicTracks tracks, Mode mode)
            throws IOException, InterruptedException {
        byte[] bytes = HttpBytes.get(OnlineImages.HTTP, uri, MAX_BYTES, DOWNLOAD_TIMEOUT_SECONDS);
        return preview(new ByteArrayInputStream(bytes), ffmpeg, tracks, mode);
    }

    static int[] readOnlineImage(URI uri) throws IOException, InterruptedException {
        byte[] bytes = HttpBytes.get(OnlineImages.HTTP, uri, MAX_BYTES, DOWNLOAD_TIMEOUT_SECONDS);
        return robotPixels(readSource(new ByteArrayInputStream(bytes)));
    }

    private static final class OnlineImages {
        private static final HttpClient HTTP = HttpBytes.client(HttpClient.Redirect.NORMAL);
    }

    static Preview effect(Animation animation) throws IOException, InterruptedException {
        var audio = PreparedMusic.decode(animation);
        var image = SstvRobot36.decode(audio.pcm().samples());
        if (image == null || image.lines() != HEIGHT) throw new IOException("Incomplete SSTV preview");
        return new Preview(audio, image.pixels(), image.startSample(), null);
    }

    static Path saveReceived(Path directory, Reception reception) throws IOException {
        if (!reception.complete()) throw new IOException("SSTV image is incomplete");
        int width = reception.width(), height = reception.height();
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, width, height, reception.argb(), 0, width);
        Files.createDirectories(directory);
        Path output = Files.createTempFile(directory, "sstv-", ".png");
        boolean saved = false;
        try {
            try (var stream = Files.newOutputStream(output)) {
                if (!ImageIO.write(image, "png", stream)) throw new IOException("PNG writer unavailable");
            }
            saved = true;
            return output;
        } finally {
            if (!saved) Files.deleteIfExists(output);
        }
    }

    private static BufferedImage readSource(InputStream input) throws IOException {
        try (var stream = new javax.imageio.stream.MemoryCacheImageInputStream(input)) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("Unsupported image");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int originalWidth = reader.getWidth(0);
                int originalHeight = reader.getHeight(0);
                if (originalWidth <= 0 || originalHeight <= 0 || (long) originalWidth * originalHeight > MAX_PIXELS) {
                    throw new IOException("Image dimensions exceed limit");
                }
                var parameters = reader.getDefaultReadParam();
                int subsampling = Math.max(1, Math.max(originalWidth, originalHeight) / SstvDigitalImage.MAX_EDGE);
                parameters.setSourceSubsampling(subsampling, subsampling, 0, 0);
                return reader.read(0, parameters);
            } finally { reader.dispose(); }
        }
    }

    private static int[] robotPixels(BufferedImage source) {
        var result = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        double scale = Math.min((double) WIDTH / source.getWidth(), (double) HEIGHT / source.getHeight());
        int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
        var graphics = result.createGraphics();
        try {
            graphics.setColor(Color.BLACK);
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(source, (WIDTH - width) / 2, (HEIGHT - height) / 2, width, height, null);
        } finally { graphics.dispose(); }
        return result.getRGB(0, 0, WIDTH, HEIGHT, null, 0, WIDTH);
    }

    @FunctionalInterface
    private interface WaveWriter {
        void write(Path wave) throws IOException, InterruptedException;
    }

    private static Animation encode(FfmpegRuntime ffmpeg, MusicTracks tracks, WaveWriter writer)
            throws IOException, InterruptedException {
        String executable = ffmpeg.executable();
        Path wave = Files.createTempFile("emusic-sstv-", ".wav");
        try {
            Path opus = Files.createTempFile("emusic-sstv-", ".opus");
            try {
                writer.write(wave);
                encodeOpus(executable, wave, opus);
                return tracks.external(opus, 40);
            } finally { Files.deleteIfExists(opus); }
        } finally { Files.deleteIfExists(wave); }
    }

    static void encodeOpus(String executable, Path wave, Path opus) throws IOException, InterruptedException {
        var process = new ProcessBuilder(executable, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                "-i", wave.toString(), "-map_metadata", "-1", "-c:a", "libopus", "-application", "audio", "-frame_duration", "20",
                "-b:a", "92k", "-vbr", "off", "-f", "opus", opus.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IOException("SSTV Opus encode failed");
        } finally {
            if (process.isAlive()) process.destroyForcibly().onExit().join();
        }
    }

    static DetectedImage detectImage(short[] pcm) throws IOException, InterruptedException {
        var frame = SstvOfdm.decode(pcm);
        if (frame != null) return new DetectedImage(null, SstvDigitalImage.decode(frame));
        var robot = SstvRobot36.decode(pcm);
        return robot == null ? null : new DetectedImage(robot, null);
    }

    /** Inspect the received Opus signal before volume/attenuation, even if game audio is muted. */
    private static void observe(Animation animation, float initialTick, UUID sender) {
        if (!(animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound)
                || sound.loopStart() != OpusSound.NO_LOOP || sound.playable() < SstvRobot36.RATE / 10) return;
        var client = Minecraft.getInstance();
        // The Emotecraft event also fires for the local sender and before the new animation is installed.
        client.execute(() -> {
            if (client.level == null || !(client.level.getPlayerByUUID(sender) instanceof RemotePlayer player)
                    || incoming != null) return;
            // A queued emote may start late. Avoid decoding audio that has already fully elapsed.
            if (initialTick * (SstvRobot36.RATE / 20) >= sound.playable()) return;
            DETECTOR.execute(() -> {
                try {
                    var pcm = PreparedMusic.awaitDecoded(sound::decoded).samples();
                    var detected = detectImage(pcm);
                    if (detected == null) return;
                    client.execute(() -> {
                        if (client.level != player.level() || player.isRemoved() || incoming != null) return;
                        var controller = ((IPlayerEntity) player).emotecraft$getEmote();
                        if (controller.getCurrentAnimationInstance() != animation) return;
                        incoming = new Receive(player, animation, detected);
                        received = beginReception(++receiveId, player.getDisplayName().getString(), detected, false);
                        tickReceive();
                    });
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.DEBUG, "Unable to inspect emote audio for SSTV", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        });
    }

    static void tick(Minecraft client) {
        if (client.level != world) {
            world = client.level;
            if (outgoing == null) transmission = null;
            if (incoming == null || incoming.player.level() != world) {
                incoming = null;
                received = null;
            }
            if (outgoing == null || outgoing.world != world) localReceived = null;
        }
        tickSend(client);
        tickReceive();
    }

    private static void tickReceive() {
        if (incoming == null) return;
        var controller = ((IPlayerEntity) incoming.player).emotecraft$getEmote();
        boolean stopped = incoming.player.isRemoved() || controller.getCurrentAnimationInstance() != incoming.animation;
        long played = (long) (controller.getAnimationTime() * SstvRobot36.RATE);
        received = advanceReception(received, incoming.image, played, stopped);
        if (received.complete() || received.interrupted()) incoming = null;
    }

    static Reception beginReception(long id, String sender, DetectedImage image, boolean local) {
        boolean digital = image.digital() != null;
        var pixels = digital ? image.digital().image() : null;
        return new Reception(id, sender, !digital ? image.robot().pixels() : pixels == null ? EMPTY : pixels.argb(), 0,
                false, false, pixels == null ? WIDTH : pixels.width(), pixels == null ? HEIGHT : pixels.height(), 0, digital, local);
    }

    static Reception advanceReception(Reception reception, DetectedImage image, long played, boolean stopped) {
        if (reception.complete() || reception.interrupted()) return reception;
        if (image.digital() != null) return advanceDigitalReception(reception, image.digital(), played, stopped);
        var robot = image.robot();
        int lines = reception.lines();
        if (!stopped) lines = playedLines(played, robot.startSample(), lines, robot.lines());
        boolean complete = lines == HEIGHT;
        boolean interrupted = !complete && (stopped || lines == robot.lines());
        if (lines == reception.lines() && !complete && !interrupted) return reception;
        return new Reception(reception.id(), reception.sender(), reception.argb(), lines, complete, interrupted,
                WIDTH, HEIGHT, lines / (float) HEIGHT, false, reception.local());
    }

    private static Reception advanceDigitalReception(Reception reception, SstvDigitalImage.Result digital,
                                                      long played, boolean stopped) {
        boolean atEnd = !stopped && played >= digital.endSample();
        boolean complete = atEnd && digital.complete();
        boolean interrupted = stopped || (atEnd && !complete);
        float progress = stopped ? reception.progress()
                : Math.max(reception.progress(), Math.clamp(played / (float) digital.endSample(), 0, 1));
        int lines = stopped ? reception.lines() : Math.max(reception.lines(), digital.visibleRows(played));
        return new Reception(reception.id(), reception.sender(), reception.argb(), lines, complete, interrupted,
                reception.width(), reception.height(), progress, true, reception.local());
    }

    static int playedLines(long played, int startSample, int current, int maximum) {
        // Robot 36 shares chroma across pairs, and the VIS header contains no pixels.
        long pairs = (played - startSample) / (2 * SstvRobot36.LINE);
        return (int) Math.clamp(pairs * 2, current, maximum);
    }

    static void clearReceived() {
        var visible = snapshot().receive();
        if (visible == null) return;
        if (visible.local()) localReceived = null;
        else {
            incoming = null;
            received = null;
        }
    }

    static void shutdown() {
        DETECTOR.shutdownNow();
        ENCODER.shutdownNow();
        outgoing = null;
        transmission = null;
        incoming = null;
        received = null;
        localReceived = null;
    }

    private SstvTransfer() {}
}
