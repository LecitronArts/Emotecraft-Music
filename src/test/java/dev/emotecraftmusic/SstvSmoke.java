package dev.emotecraftmusic;

import com.sun.net.httpserver.HttpServer;
import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.opus.OpusSound;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

public final class SstvSmoke {
    private static final int[] COLORS = {0xff151515, 0xfff2f2f2, 0xffe23422, 0xff289e45, 0xff2751dc, 0xffe3ae32};

    private static void validateSendClock() {
        final int playable = 48_000;
        var stopped = new SstvTransfer.SendClock(playable);
        require(stopped.tick(true, true, false, false, 24_000, playable) == SstvTransfer.Phase.SENDING,
                "An active SSTV send keeps the playback slot");
        require(stopped.tick(true, false, false, false, 24_000, playable) == SstvTransfer.Phase.INTERRUPTED,
                "A stopped emote must free the playback slot even if its animation is still cached");

        var ending = new SstvTransfer.SendClock(playable);
        ending.tick(true, true, false, false, playable - SstvRobot36.RATE / 20, playable);
        require(ending.tick(false, false, false, false, 0, playable) == SstvTransfer.Phase.COMPLETE,
                "Clearing the animation on the final tick retains local playback progress");
        var stalled = new SstvTransfer.SendClock(playable);
        for (int tick = 0; tick < 200; tick++) {
            require(stalled.tick(true, true, true, false, 24_000, playable) == SstvTransfer.Phase.SENDING,
                    "Pausing the client must not interrupt transmission");
        }
        SstvTransfer.Phase phase = SstvTransfer.Phase.SENDING;
        for (int tick = 0; tick < 120 && phase == SstvTransfer.Phase.SENDING; tick++) {
            phase = stalled.tick(true, true, false, true, 24_000, playable);
        }
        require(stalled.needsStop(phase, true, true) && !stalled.needsStop(phase, false, true),
                "Only force-stop our own stalled animation");
        require(phase == SstvTransfer.Phase.INTERRUPTED, "A stalled emote clock must free the playback slot");
        require(new SstvTransfer.SendClock(playable).tick(true, true, false, false, playable, playable)
                == SstvTransfer.Phase.COMPLETE, "Reaching the last sample completes the send");
    }

    private static void checkImageTail(String mode, int end, int playable) {
        int tick = SstvRobot36.RATE / 20;
        System.out.printf("%s: image end %d, playable %d, tail %.2f ms%n", mode, end, playable, (playable - end) / 48.0);
        require(playable > end + tick, "Fixture includes an audio tail beyond the image");
        var sender = new SstvTransfer.SendClock(end);
        sender.tick(true, true, false, false, end - tick, playable);
        var phase = sender.tick(true, true, false, false, playable, playable);
        require(phase == SstvTransfer.Phase.COMPLETE && !sender.needsStop(phase, true, true),
                "Sender must not broadcast stop on normal completion while a remote clock can lag");
        var cached = new SstvTransfer.SendClock(end);
        cached.tick(true, true, false, false, end - 2L * tick, playable);
        require(cached.tick(true, false, false, false, end, playable) == SstvTransfer.Phase.COMPLETE,
                "Cached animation retains final sample when playback stops");
        var early = new SstvTransfer.SendClock(end);
        early.tick(true, true, false, false, end - tick - 1, playable);
        require(early.tick(false, false, false, false, playable, playable) == SstvTransfer.Phase.INTERRUPTED,
                "Do not use a replacement animation's clock");
        var clock = new SstvTransfer.SendClock(end);
        require(clock.tick(true, true, false, false, end, playable) == SstvTransfer.Phase.SENDING,
                "Keep playing the tail while the emote is active");
        require(clock.tick(false, false, false, false, 0, playable) == SstvTransfer.Phase.COMPLETE,
                "Clearing an emote during the audio tail must not interrupt a complete image");
    }

    public static void main(String[] args) throws Exception {
        validateSendClock();
        checkHudHold();
        checkConcurrentReceptions();
        checkHistory();
        checkDigital(args);
        checkDigitalPhoto(args);
        var wave = Files.createTempFile("sstv-smoke", ".wav");
        var opus = Files.createTempFile("sstv-smoke", ".opus");
        try {
            int[] pixels = new int[SstvRobot36.WIDTH * SstvRobot36.HEIGHT];
            for (int y = 0; y < SstvRobot36.HEIGHT; y++) {
                for (int x = 0; x < SstvRobot36.WIDTH; x++) pixels[y * SstvRobot36.WIDTH + x] = expected(x, y);
            }
            checkOnlineImage(pixels);
            SstvRobot36.writeWave(pixels, wave);
            byte[] bytes = Files.readAllBytes(wave);
            var payload = ByteBuffer.wrap(bytes, 44, bytes.length - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] pcm = new short[payload.remaining()];
            payload.get(pcm);
            var decoded = SstvRobot36.decode(pcm);
            checkImage(decoded, 4);
            var detectedPcm = SstvTransfer.detectImage(pcm);
            require(detectedPcm != null && detectedPcm.robot() != null && detectedPcm.digital() == null,
                    "Shared receiver selects Robot 36 for PCM");
            long endSample = decoded.startSample() + (long) decoded.lines() * SstvRobot36.LINE;
            checkImageTail("Robot PCM", (int) endSample, pcm.length);
            long lastTick = endSample - SstvRobot36.RATE / 20;
            var initial = SstvTransfer.beginReception(4, "Remote", detectedPcm, false);
            var nearEnd = SstvTransfer.advanceReception(initial, detectedPcm, lastTick, false);
            require(nearEnd.lines() == decoded.lines() - 2 && !nearEnd.complete(), "Wait for the final Robot pair");
            var finalPair = SstvTransfer.advanceReception(nearEnd, detectedPcm, lastTick, true);
            require(finalPair.complete() && finalPair.progress() == 1 && finalPair.lines() == decoded.lines(),
                    "Animation cleared on the last tick must finish Robot reception");
            require(SstvTransfer.advanceReception(nearEnd, detectedPcm, lastTick - 1, true).interrupted(),
                    "An earlier stop must not reveal the final Robot pair");
            checkPng(decoded);
            checkScanProgress(decoded.startSample());
            for (int prefix : new int[]{1, 47, 83, 137, 24_239}) {
                short[] prefixed = new short[pcm.length + prefix];
                System.arraycopy(pcm, 0, prefixed, prefix, pcm.length);
                checkImage(SstvRobot36.decode(prefixed), 5);
            }
            var partial = SstvRobot36.decode(Arrays.copyOf(pcm, 43_680 + 100 * SstvRobot36.LINE));
            require(partial != null && partial.lines() == 100, "Truncated Robot 36 must be partial");
            require(SstvTransfer.detectImage(new short[pcm.length]) == null, "Both receivers must reject silence");
            Arrays.fill(pcm, 29_280 + 12_000, 29_280 + 12_440, (short) 0);
            require(SstvRobot36.decode(pcm) == null, "Bad VIS parity must be rejected");
            if (args.length != 0) {
                SstvTransfer.encodeOpus(args[0], wave, opus);
                var tracks = new MusicTracks(wave.getParent());
                var preview = SstvTransfer.effect(tracks.external(opus, 40));
                checkScanProgress(preview.startSample());
                var animation = MusicTracks.imageReplay(MusicTracks.sound(preview.audio().animation()));
                require(SstvEmote.matches(animation), "Outgoing image is identifiable before audio playback");
                require(!VoiceEmote.matches(animation), "Image namespace does not match voice");
                require(!SstvEmote.matches(MusicTracks.externalReplay(MusicTracks.sound(animation))),
                        "Ordinary audio keeps its normal playback volume");
                require(!animation.uuid().equals(MusicTracks.imageReplay(MusicTracks.sound(animation)).uuid()),
                        "Repeated images retain independent emote IDs");
                var uplink = new EmotePacket.Builder().configureToStreamEmote(animation).build();
                var server = MusicSmoke.roundTrip(uplink, PacketBound.SERVER);
                var downlink = new EmotePacket.Builder().configureToStreamEmote(server.data.emoteData, UUID.randomUUID()).build();
                var listener = MusicSmoke.roundTrip(downlink, PacketBound.CLIENT);
                require(SstvEmote.matches(listener.data.emoteData),
                        "Image identity survives server and client packet round trips");
                OpusSound sound = MusicTracks.sound(listener.data.emoteData);
                var detected = SstvTransfer.detectImage(PreparedMusic.awaitDecoded(sound::decoded).samples());
                require(detected != null && detected.robot() != null && detected.digital() == null,
                        "Shared receiver selects Robot 36 through Emotecraft Opus");
                var received = detected.robot();
                checkImageTail("Robot Opus", received.startSample() + received.lines() * SstvRobot36.LINE, sound.playable());
                checkImage(received, 27);
                var localAudio = SstvTransfer.detectImage(preview.audio().pcm().samples());
                require(localAudio != null && localAudio.robot() != null && localAudio.digital() == null,
                        "Outgoing playback PCM selects Robot 36 in local reception");
                var local = SstvTransfer.beginReception(1, "Test", localAudio, true);
                require(local.local() && local.lines() == 0, "Local receiver starts with no visible rows");
                long played = localAudio.robot().startSample() + 2L * SstvRobot36.LINE;
                var partialLocal = SstvTransfer.advanceReception(local, localAudio, played, false);
                require(partialLocal.lines() == 2 && !partialLocal.complete(), "Local receiver reveals played rows only");
                var stopped = SstvTransfer.advanceReception(partialLocal, localAudio, 0, true);
                require(stopped.interrupted() && stopped.lines() == 2, "Stopping preserves local receive progress");
                long end = localAudio.robot().startSample() + SstvTransfer.HEIGHT * (long) SstvRobot36.LINE;
                var complete = SstvTransfer.advanceReception(partialLocal, localAudio, end, false);
                require(complete.complete() && Arrays.equals(complete.argb(), received.pixels()),
                        "Local Robot 36 pixels match the receiver after packet round trip");
                require(Arrays.equals(preview.pixels(), received.pixels()), "Preview must match the transmitted Opus effect");
                require(!Arrays.equals(pixels, preview.pixels()), "Effect must show decoded pixels");
            }
            System.out.println("Robot 36 PCM" + (args.length == 0 ? "" : " and Emotecraft Opus") + " round trip passed");
        } finally {
            Files.deleteIfExists(opus);
            Files.deleteIfExists(wave);
        }
    }

    private static void checkOnlineImage(int[] pixels) throws Exception {
        int width = SstvRobot36.WIDTH, height = SstvRobot36.HEIGHT;
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, width, height, pixels, 0, width);
        var png = new ByteArrayOutputStream();
        require(ImageIO.write(image, "png", png), "PNG writer unavailable");
        byte[] bytes = png.toByteArray();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/redirect", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Location", "/asset?signature=a%2Fb");
                    exchange.sendResponseHeaders(302, -1);
                }
            });
            server.createContext("/asset", exchange -> {
                try (exchange) {
                    if (!"signature=a%2Fb".equals(exchange.getRequestURI().getRawQuery())) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.createContext("/page.png", exchange -> {
                try (exchange) {
                    byte[] html = "<html>Not an image</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, html.length);
                    exchange.getResponseBody().write(html);
                }
            });
            server.start();
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var link = SstvTransfer.imageLink("  " + origin + "/redirect  ");
            require(link != null && Arrays.equals(pixels, SstvTransfer.readOnlineImage(link)),
                    "An extensionless image behind a signed redirect must decode correctly");
            try {
                SstvTransfer.readOnlineImage(SstvTransfer.imageLink(origin + "/page.png"));
                throw new AssertionError("An HTML response with a PNG suffix must be rejected");
            } catch (IOException expected) {
                // The decoder validates the payload itself.
            }
            require(SstvTransfer.imageLink("file:///image.png") == null, "Only HTTP and HTTPS are accepted");
        } finally {
            server.stop(0);
        }
        System.out.println("SSTV direct image URL download and validation passed");
    }

    private static void checkProgressiveImage(short[] pcm, SstvDigitalImage.Result expected) throws Exception {
        class Receiver implements SstvOfdm.StripListener {
            SstvDigitalImage.ProgressiveImage progress;
            SstvDigitalImage.Result beforeLastStrip;
            SstvTransfer.Reception reception;
            int strips;

            @Override public void decoded(SstvOfdm.StripLayout layout, int index, byte[] bytes) {
                require(index == strips++, "OFDM reports verified strips in wire order");
                if (progress == null) {
                    progress = new SstvDigitalImage.ProgressiveImage(layout);
                    reception = SstvTransfer.beginReception(1, "Remote",
                            new SstvTransfer.DetectedImage(null, progress.result()), false);
                }
                if (index == layout.endSamples().length - 1) {
                    var partial = progress.result();
                    beforeLastStrip = new SstvDigitalImage.Result(partial.image(), partial.endSamples(),
                            partial.stripRows().clone(), false);
                }
                progress.accept(index, SstvDigitalImage.readStrip(bytes));
                var result = progress.result();
                if (index == 0) {
                    var waiting = SstvTransfer.advanceDigitalReception(reception, result, layout.endSamples()[0] - 1L, false, false);
                    require(waiting.lines() == 0, "Decoded strips still respect the playback clock");
                }
                reception = SstvTransfer.advanceDigitalReception(reception, result, expected.endSample(), false, progress.finished());
                if (index == 0) require(!reception.complete() && !reception.interrupted()
                                && reception.lines() == expected.stripRows()[0],
                        "When playback is ahead, the first strip displays before later strips are decoded");
            }
        }
        var receiver = new Receiver();
        require(SstvOfdm.decode(pcm, receiver) != null && receiver.reception.complete()
                        && Arrays.equals(receiver.reception.argb(), expected.image().argb()),
                "Progressive reception reaches the same verified image as batch decoding");

        var initial = SstvTransfer.beginReception(2, "Remote", new SstvTransfer.DetectedImage(null, expected), false);
        long lastTick = expected.endSample() - SstvRobot36.RATE / 20;
        var nearEnd = SstvTransfer.advanceDigitalReception(initial, expected, lastTick, false, true);
        require(nearEnd.progress() > 0.98f && nearEnd.progress() < 1 && !nearEnd.complete(),
                "Playback is near the end but still active");
        var pending = SstvTransfer.advanceDigitalReception(nearEnd, receiver.beforeLastStrip, lastTick, true, false);
        require(!pending.interrupted() && !pending.complete(), "Wait for the last strip's decode result at the end of playback");
        var failed = SstvTransfer.advanceDigitalReception(pending, receiver.beforeLastStrip, lastTick, true, true);
        require(failed.interrupted() && !failed.complete() && failed.lines() < failed.height(),
                "A failed final strip cannot complete reception");
        var stoppedEarly = SstvTransfer.advanceDigitalReception(initial, expected, lastTick - 1, true, true);
        require(stoppedEarly.interrupted() && !stoppedEarly.complete(), "A stop before the final tick still interrupts reception");
        var finished = SstvTransfer.advanceDigitalReception(pending, expected, lastTick, true, true);
        require(finished.complete() && !finished.interrupted() && finished.progress() == 1 && finished.lines() == finished.height(),
                "A verified OFDM image must complete if the emote ends between the last client tick and the payload end");
    }

    private static void checkDigital(String[] args) throws Exception {
        Path wave = Files.createTempFile("ofdm-smoke", ".wav"), opus = Files.createTempFile("ofdm-smoke", ".opus");
        try {
            byte[][] strips = new byte[8][SstvOfdm.MAX_IMAGE / 8];
            var random = new java.util.Random(2468);
            for (byte[] strip : strips) random.nextBytes(strip);
            SstvOfdm.writeWave(new SstvDigitalImage.Encoded(64, 64, strips), wave);
            var samples = ByteBuffer.wrap(Files.readAllBytes(wave)).order(ByteOrder.LITTLE_ENDIAN);
            var wav = samples.position(44).slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] pcm = new short[wav.remaining()];
            wav.get(pcm);
            var local = SstvOfdm.decode(pcm);
            require(local != null && Arrays.deepEquals(local.strips(), strips), "OFDM PCM round trip");
            var partial = SstvOfdm.decode(Arrays.copyOf(pcm, local.endSamples()[0]));
            require(partial != null && Arrays.equals(partial.strips()[0], strips[0]) && partial.strips()[1] == null,
                    "First strip is decodable before the rest of the frame arrives");
            short[] damaged = pcm.clone();
            Arrays.fill(damaged, local.endSamples()[0], local.endSamples()[1], (short) 0);
            var afterLoss = SstvOfdm.decode(damaged);
            require(afterLoss != null && afterLoss.strips()[1] == null && Arrays.equals(afterLoss.strips()[2], strips[2]),
                    "A failed strip does not prevent the next strip from decoding");
            require(SstvOfdm.decode(new short[48_000]) == null, "Silence rejected by digital sync");
            if (args.length != 0) {
                SstvTransfer.encodeOpus(args[0], wave, opus);
                var tracks = new MusicTracks(wave.getParent());
                var animation = tracks.external(opus, 40);
                var uplink = new EmotePacket.Builder().configureToStreamEmote(animation).build();
                var server = MusicSmoke.roundTrip(uplink, PacketBound.SERVER);
                var downlink = new EmotePacket.Builder().configureToStreamEmote(server.data.emoteData, UUID.randomUUID()).build();
                var listener = MusicSmoke.roundTrip(downlink, PacketBound.CLIENT);
                OpusSound sound = MusicTracks.sound(listener.data.emoteData);
                short[] audio = PreparedMusic.awaitDecoded(sound::decoded).samples();
                for (int offset : new int[]{0, 137}) {
                    short[] prefixed = new short[audio.length + offset];
                    System.arraycopy(audio, 0, prefixed, offset, audio.length);
                    var result = SstvOfdm.decode(prefixed);
                    require(result != null, "OFDM sync through Opus, prefix " + offset);
                    require(Arrays.deepEquals(strips, result.strips()), "64 KiB OFDM CRC through Opus");
                    require((result.endSample() - offset) / 48_000f < 40, "64 KiB within 40 seconds");
                    if (offset == 0) System.out.printf("Digital image OK, full %.3fs%n", result.endSample() / 48_000f);
                }
            }
        } finally {
            Files.deleteIfExists(opus);
            Files.deleteIfExists(wave);
        }
    }

    private static void checkDigitalPhoto(String[] args) throws Exception {
        var photo = new java.awt.image.BufferedImage(2048, 1024, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < photo.getHeight(); y++) for (int x = 0; x < photo.getWidth(); x++) {
            photo.setRGB(x, y, (x / 8) << 16 | (y / 4) << 8 | (x + y) / 12);
        }
        var encoded = SstvDigitalImage.encode(photo);
        int encodedBytes = Arrays.stream(encoded.strips()).mapToInt(strip -> strip.length).sum();
        require(encodedBytes <= SstvOfdm.MAX_IMAGE, "Image strips fit a single music emote");
        Path wave = Files.createTempFile("ofdm-photo", ".wav"), opus = Files.createTempFile("ofdm-photo", ".opus");
        try {
            SstvOfdm.writeWave(encoded, wave);
            short[] pcm;
            short[] playbackPcm;
            int playable;
            if (args.length == 0) {
                var wav = ByteBuffer.wrap(Files.readAllBytes(wave), 44, (int) Files.size(wave) - 44)
                        .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                pcm = new short[wav.remaining()];
                wav.get(pcm);
                playbackPcm = pcm;
                playable = pcm.length;
            } else {
                SstvTransfer.encodeOpus(args[0], wave, opus);
                var tracks = new MusicTracks(wave.getParent());
                var animation = tracks.external(opus, 40);
                playbackPcm = PreparedMusic.decode(animation).pcm().samples();
                var uplink = new EmotePacket.Builder().configureToStreamEmote(animation).build();
                var server = MusicSmoke.roundTrip(uplink, PacketBound.SERVER);
                var downlink = new EmotePacket.Builder().configureToStreamEmote(server.data.emoteData, UUID.randomUUID()).build();
                var listener = MusicSmoke.roundTrip(downlink, PacketBound.CLIENT);
                var sound = MusicTracks.sound(listener.data.emoteData);
                pcm = PreparedMusic.awaitDecoded(sound::decoded).samples();
                playable = sound.playable();
            }
            var detected = SstvTransfer.detectImage(pcm);
            require(detected != null && detected.robot() == null && detected.digital() != null,
                    "Shared receiver selects OFDM for a digital image");
            var digital = detected.digital();
            checkProgressiveImage(pcm, digital);
            checkImageTail("OFDM", digital.endSample(), playable);
            var preview = digital.image();
            require(digital.complete(), "Shared receiver recovers every OFDM strip");
            require(preview.width() == 2048 && preview.height() == 1024, "Compressible photo keeps its 2048 px edge");
            var localAudio = playbackPcm == pcm ? detected : SstvTransfer.detectImage(playbackPcm);
            require(localAudio != null && localAudio.digital() != null, "Outgoing playback PCM selects OFDM");
            var localDigital = localAudio.digital();
            var local = SstvTransfer.beginReception(1, "Test", localAudio, true);
            int firstSample = localDigital.endSamples()[0];
            var waiting = SstvTransfer.advanceReception(local, localAudio, firstSample - 1L, false);
            require(waiting.local() && !waiting.complete() && waiting.lines() == 0,
                    "Rows stay hidden until the first strip passes its playback boundary");
            var first = SstvTransfer.advanceReception(waiting, localAudio, firstSample, false);
            require(!first.complete() && first.lines() == preview.height() / encoded.strips().length,
                    "The first strip is visible while the image is still transferring");
            var stopped = SstvTransfer.advanceReception(first, localAudio, 0, true);
            require(stopped.interrupted() && stopped.lines() == first.lines(), "Stopping preserves the visible rows");
            var complete = SstvTransfer.advanceReception(first, localAudio, localDigital.endSample(), false);
            require(complete.local() && complete.complete() && Arrays.equals(complete.argb(), preview.argb()),
                    "Local OFDM full image matches the receiver after packet round trip");
            checkPng(complete);
            System.out.printf("Digital photo OK, %dx%d, %d bytes, first strip %.3fs, full %.3fs%n",
                    preview.width(), preview.height(), encodedBytes, digital.endSamples()[0] / 48_000f, digital.endSample() / 48_000f);
        } finally {
            Files.deleteIfExists(opus);
            Files.deleteIfExists(wave);
        }
    }

    private static void checkScanProgress(int start) {
        int pair = 2 * SstvRobot36.LINE;
        int height = SstvRobot36.HEIGHT;
        require(SstvTransfer.playedLines(start - pair, start, 0, height) == 0, "Header has no visible pixels");
        require(SstvTransfer.playedLines(start + pair - 1, start, 0, height) == 0, "Incomplete pair must stay hidden");
        require(SstvTransfer.playedLines(start + pair, start, 0, height) == 2, "First completed pair is visible");
        require(SstvTransfer.playedLines(start + pair, start, 4, height) == 4, "Clock correction cannot erase rows");
        long end = start + (long) height * SstvRobot36.LINE;
        require(SstvTransfer.playedLines(end - 1, start, 0, height) == height - 2, "Last pair waits for its last sample");
        require(SstvTransfer.playedLines(end + pair, start, 0, height) == height, "Image cannot exceed its height");
    }

    @SuppressWarnings("unchecked")
    private static void checkConcurrentReceptions() throws Exception {
        var field = SstvTransfer.class.getDeclaredField("received");
        field.setAccessible(true);
        var received = (java.util.Map<UUID, SstvTransfer.Reception>) field.get(null);
        var original = new java.util.LinkedHashMap<>(received);
        received.clear();
        try {
            var first = new SstvTransfer.Reception(901, "Alice", new int[0], 10, false, false);
            var second = new SstvTransfer.Reception(902, "Bob", new int[0], SstvTransfer.HEIGHT, true, false);
            received.put(UUID.randomUUID(), first);
            received.put(UUID.randomUUID(), second);
            var snapshot = SstvTransfer.snapshot();
            require(snapshot.receptions().size() == 2 && snapshot.receive().id() == second.id(),
                    "Concurrent senders retain independent snapshots with the latest first");
            SstvTransfer.clearReceived(first.id());
            require(SstvTransfer.snapshot().receptions().size() == 2,
                    "Clearing a live reception must preserve its decoder state");
            SstvTransfer.clearReceived(second.id());
            require(SstvTransfer.snapshot().receive().id() == first.id(),
                    "Clearing one source preserves the other reception");
            require(snapshot.receptions().size() == 2,
                    "Published reception lists remain stable after clearing a source");
            var rows = java.util.List.of(new SstvHud.ReceptionFrame(first, 1), new SstvHud.ReceptionFrame(second, 1));
            var frame = new SstvHud.Frame(null, rows, 0, 2);
            require(frame.height() == 2 * SstvHud.ROW_HEIGHT + 22 && frame.fullHeight() == frame.height(),
                    "HUD reserves independent rows and overflow summary space");
            var active = new SstvHud.Hold();
            var complete = new SstvHud.Hold();
            active.update(first.id(), false, 1);
            complete.update(second.id(), true, 1);
            require(active.showing(9_000_000_001L) && !complete.showing(9_000_000_001L),
                    "One source finishing must not expire another active HUD row");
        } finally {
            received.clear();
            received.putAll(original);
        }
    }

    private static void checkHudHold() {
        long second = 1_000_000_000L;
        var hold = new SstvHud.Hold();
        hold.update(1, true, 0);
        require(hold.showing(8 * second - 1) && !hold.showing(8 * second), "Normal HUD hold is eight seconds");
        hold.update(2, false, 0);
        hold.shorten(second);
        hold.update(2, true, 2 * second);
        hold.shorten(3 * second);
        require(hold.showing(4 * second - 1) && !hold.showing(4 * second), "Stop hold is three seconds and cannot reset");
        hold.update(3, true, 4 * second);
        hold.shorten(5 * second);
        require(hold.showing(8 * second - 1) && !hold.showing(8 * second), "Stop also shortens an already completed transfer");
        hold.update(4, false, 8 * second);
        require(hold.showing(12 * second), "A new transfer gets its own hold");
    }

    private static void checkHistory() throws IOException {
        var history = new SstvHistory();
        var directory = Files.createTempDirectory("sstv-history-smoke");
        Path saved = null;
        try {
            require(SstvHistory.saved(directory.resolve("missing")).isEmpty(), "No exports on first use");
            int[] pixel = {0xff123456};
            var complete = new SstvTransfer.Reception(1, "Remote", pixel, 1, true, false, 1, 1, 1, true, false);
            history.remember(new SstvTransfer.Reception(2, "Partial", pixel, 0, false, true, 1, 1, 0, true, false));
            history.remember(new SstvTransfer.Reception(3, "Local", pixel, 1, true, false, 1, 1, 1, true, true));
            history.remember(complete);
            history.remember(complete);
            require(history.cached().size() == 1 && history.contains(1), "Only completed remote receptions are cached once");
            require(SstvHistory.saved(directory).isEmpty(), "Caching does not create a PNG");
            saved = SstvTransfer.saveReceived(directory, complete);
            history.discard(complete.id());
            for (int id = 10; id < 80; id++) {
                history.remember(new SstvTransfer.Reception(id, "Remote", pixel, 1, true, false, 1, 1, 1, true, false));
            }
            require(history.cached().size() == 64 && history.cached().getFirst().reception().id() == 79
                    && !history.contains(10), "Cache keeps the newest receptions within its limit");
            history.clear();
            var exports = SstvHistory.saved(directory);
            require(history.cached().isEmpty() && exports.size() == 1 && saved.equals(exports.getFirst().file()),
                    "Clearing cache preserves exported history");
            require(SstvTransfer.readSaved(saved).getRGB(0, 0) == pixel[0], "Saved history opens the original PNG");
            Path other = SstvTransfer.saveReceived(directory, complete);
            try {
                SstvHistory.deleteExport(directory, saved);
                require(!Files.exists(saved) && Files.exists(other) && SstvHistory.saved(directory).size() == 1,
                        "Deleting a saved entry removes only its selected PNG");
            } finally {
                Files.deleteIfExists(other);
            }
        } finally {
            if (saved != null) Files.deleteIfExists(saved);
            Files.deleteIfExists(directory);
        }
    }

    private static void checkPng(SstvRobot36.Image decoded) throws Exception {
        checkPng(new SstvTransfer.Reception(1, "Test", decoded.pixels(), decoded.lines(), true, false));
    }

    private static void checkPng(SstvTransfer.Reception reception) throws Exception {
        var directory = Files.createTempDirectory("sstv-png");
        Path first = null, second = null;
        try {
            first = SstvTransfer.saveReceived(directory, reception);
            second = SstvTransfer.saveReceived(directory, reception);
            require(!first.equals(second), "Saving twice must preserve the previous file");
            var image = javax.imageio.ImageIO.read(first.toFile());
            require(image != null && image.getWidth() == reception.width() && image.getHeight() == reception.height(),
                    "Saved PNG must have the full image dimensions");
            int[] pixels = image.getRGB(0, 0, reception.width(), reception.height(), null, 0, reception.width());
            require(Arrays.equals(reception.argb(), pixels), "Saving must preserve decoded pixels");
        } finally {
            if (first != null) Files.deleteIfExists(first);
            if (second != null) Files.deleteIfExists(second);
            Files.deleteIfExists(directory);
        }
    }

    private static void checkImage(SstvRobot36.Image image, int tolerance) {
        require(image != null && image.lines() == SstvRobot36.HEIGHT,
                "Expected full Robot 36 image, got " + (image == null ? "no VIS" : image.lines()));
        for (int y : new int[]{10, 51, 115, 153, 202, 232}) {
            for (int x = 20; x < SstvRobot36.WIDTH; x += 53) {
                int actual = image.pixels()[y * SstvRobot36.WIDTH + x];
                int target = expected(x, y);
                for (int shift : new int[]{0, 8, 16}) {
                    require(Math.abs(((actual >> shift) & 255) - ((target >> shift) & 255)) <= tolerance,
                            "Color error at " + x + ", " + y + ": " + Integer.toHexString(actual) + " vs " + Integer.toHexString(target));
                }
            }
        }
    }

    private static int expected(int x, int y) { return COLORS[(x / 54 + y / 40) % COLORS.length]; }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
