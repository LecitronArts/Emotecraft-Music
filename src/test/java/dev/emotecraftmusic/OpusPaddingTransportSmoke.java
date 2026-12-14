package dev.emotecraftmusic;

import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.netty.buffer.Unpooled;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.io.ByteArrayOutputStream;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipInputStream;
import java.util.UUID;

/** Non-conforming feasibility spike: non-zero Opus padding transport for Emotecraft. */
public final class OpusPaddingTransportSmoke {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static OpusSound withPadding(OpusSound source, byte[] payload) throws Exception {
        int count = source.packetCount();
        byte[] data = new byte[source.data().length + count * 2 + payload.length];
        int[] offsets = new int[count + 1];
        int cursor = 0, payloadOffset = 0;
        for (int i = 0; i < count; i++) {
            offsets[i] = cursor;
            int offset = source.offset(i), length = source.length(i);
            byte[] packet = Arrays.copyOfRange(source.data(), offset, offset + length);
            int chunk = Math.min(200, Math.ceilDiv(payload.length - payloadOffset, count - i));
            require((packet[0] & 3) == 0, "fixture packet framing changed; update padding adapter");
            if (chunk == 0) {
                System.arraycopy(packet, 0, data, cursor, length);
                cursor += length;
                continue;
            }
            // Convert one-frame code-0 framing into code-3 CBR and add a padding section.
            data[cursor++] = (byte) ((packet[0] & 0xfc) | 3);
            data[cursor++] = 0x41;
            data[cursor++] = (byte) chunk;
            System.arraycopy(packet, 1, data, cursor, packet.length - 1);
            cursor += packet.length - 1;
            System.arraycopy(payload, payloadOffset, data, cursor, chunk);
            cursor += chunk;
            payloadOffset += chunk;
        }
        require(payloadOffset == payload.length, "payload did not fit available Opus packets");
        offsets[count] = cursor;
        return new OpusSound(source.preSkip(), source.endTrim(), source.outputGain(), null,
                source.loopStart() == OpusSound.NO_LOOP ? null : source.loopStart(),
                Arrays.copyOf(data, cursor), offsets);
    }

    public static void main(String[] args) throws Exception {
        byte[] fixture;
        try (var input = OpusPaddingTransportSmoke.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
            require(input != null, "demo Opus fixture missing");
            fixture = input.readAllBytes();
        }
        OpusSound original = OpusSound.read(new ByteArrayInputStream(fixture));
        var archiveBytes = new ByteArrayOutputStream();
        byte[] entry = new byte[2_400];
        new Random(0x454d5553).nextBytes(entry);
        try (var zip = new ZipOutputStream(archiveBytes)) {
            zip.putNextEntry(new ZipEntry("probe.bin"));
            zip.write(entry);
            zip.closeEntry();
        }
        byte[] payload = archiveBytes.toByteArray();
        OpusSound padded = withPadding(original, payload);
        require(padded.playable() == original.playable(), "padding must not change emote audio duration");
        short[] originalPcm = original.decoded().get().samples();
        short[] paddedPcm = padded.decoded().get().samples();
        require(Arrays.equals(originalPcm, paddedPcm), "Opus decoder must ignore the file padding payload");
        var activeStatus = new OpusFileTransfer.Status("probe.bin", 2, 4, "sending", 0);
        require(activeStatus.active() && activeStatus.progress() == .5f, "HUD reports chunk progress");
        require(!new OpusFileTransfer.Status("probe.bin", 4, 4, "sent", 0).active(), "sent HUD row is terminal");
        UUID transferId = UUID.randomUUID();
        byte[] protocolPayload = Arrays.copyOf(payload, 1000);
        var protocolSound = OpusFileTransfer.encode(original, transferId, 0, 1, protocolPayload);
        var protocolChunk = OpusFileTransfer.decode(protocolSound);
        require(protocolChunk.transferId().equals(transferId) && protocolChunk.index() == 0
                        && protocolChunk.total() == 1 && Arrays.equals(protocolChunk.payload(), protocolPayload),
                "file transfer protocol must round-trip a ZIP chunk");
        var firstTransfer = new OpusFileTransfer.Assembler();
        var secondTransfer = new OpusFileTransfer.Assembler();
        require(firstTransfer.accept(new OpusFileTransfer.Chunk(transferId, 0, 2,
                Arrays.copyOfRange(protocolPayload, 0, 500))) == null,
                "incomplete transfer must remain pending");
        UUID secondId = UUID.randomUUID();
        require(secondTransfer.accept(new OpusFileTransfer.Chunk(secondId, 0, 1, protocolPayload)) != null,
                "independent transfer IDs must assemble independently");
        require(firstTransfer.accept(new OpusFileTransfer.Chunk(transferId, 1, 2,
                Arrays.copyOfRange(protocolPayload, 500, protocolPayload.length))) != null,
                "interleaved transfer chunks must assemble independently");

        var animation = MusicTracks.imageReplay(padded);
        Path transferFile = Files.createTempFile("emusic-transfer-", ".zip");
        try {
            byte[] transferBytes = new byte[300_000];
            new Random(0x514950).nextBytes(transferBytes);
            Files.write(transferFile, transferBytes);
            var tracks = new MusicTracks(transferFile.getParent());
            var carrier = OpusFileTransfer.carrier();
            System.out.println("carrier data=" + carrier.data().length + " packets=" + carrier.packetCount() + " playable=" + carrier.playable()
                    + " capacity=" + OpusFileTransfer.maxChunkBytes(carrier));
            var animations = OpusFileTransfer.prepare(transferFile, tracks);
            var assembler = new OpusFileTransfer.Assembler();
            byte[] restored = null;
            for (int i = animations.size() - 1; i >= 0; i--) {
                var transferAnimation = animations.get(i);
                require(OpusFileTransfer.matches(transferAnimation), "file chunks retain their transfer namespace");
                var received = roundTrip(transferAnimation, PacketBound.SERVER, PacketBound.CLIENT);
                var chunk = OpusFileTransfer.decode(received.sound);
                restored = assembler.accept(chunk);
                if (restored == null) require(assembler.accept(chunk) == null, "duplicates preserve pending state");
            }
            var restoredFile = OpusFileTransfer.restoreFile(restored);
            require(restoredFile.name().equals(transferFile.getFileName().toString()), "original filename survives transfer");
            require(Arrays.equals(transferBytes, restoredFile.bytes()), "original bytes survive transfer");
            byte[] damaged = restored.clone();
            damaged[damaged.length - 1] ^= 1;
            try {
                OpusFileTransfer.restoreFile(damaged);
                throw new AssertionError("corrupt whole-file hash accepted");
            } catch (java.io.IOException expected) { }
            Path saved = OpusFileTransfer.saveReceived(transferFile.getParent(), UUID.randomUUID(), restored);
            try {
                require(saved.getFileName().toString().equals(transferFile.getFileName().toString()), "saved filename is original");
                require(Arrays.equals(Files.readAllBytes(saved), transferBytes), "saved file bytes are original");
            } finally {
                Files.deleteIfExists(saved);
                Files.deleteIfExists(saved.getParent());
            }
            byte[] empty = OpusFileTransfer.packFile("empty.txt", new byte[0]);
            require(OpusFileTransfer.restoreFile(empty).bytes().length == 0, "empty files restored");
            byte[] unicode = OpusFileTransfer.packFile("original-image.png", transferBytes);
            require(OpusFileTransfer.restoreFile(unicode).name().equals("original-image.png"), "file extension retained");
            for (String unsafe : new String[]{"../escape.txt", "C:\\bad.txt", "NUL", "bad.", "bad/name"}) {
                try {
                    OpusFileTransfer.packFile(unsafe, new byte[0]);
                    throw new AssertionError("unsafe filename accepted");
                } catch (java.io.IOException expected) { }
            }
        } finally {
            Files.deleteIfExists(transferFile);
        }

        verifyCompression();
        verifySilentCarrier();
        verifySendBudget();
        require(OpusFileTransfer.MAX_FILE_BYTES == 100 * 1024 * 1024, "100 MiB file limit");
        if (Arrays.asList(args).contains("--large")) verifyLargeFile();

        var serverRelay = roundTrip(animation, PacketBound.SERVER, PacketBound.CLIENT);
        var clientUpload = roundTrip(animation, PacketBound.CLIENT, PacketBound.SERVER);
        for (var decodedSound : new OpusSound[]{serverRelay.sound, clientUpload.sound}) {
            byte[] extracted = extractPaddingPayload(decodedSound, payload.length);
            require(Arrays.equals(payload, extracted), "ZIP bytes must survive both Emotecraft directions");
            require(decodedSound.playable() == original.playable(), "wire receive must preserve sound timing");
            require(Arrays.equals(originalPcm, decodedSound.decoded().get().samples()),
                    "received padding must still be ignored by the Opus decoder");
            try (var zip = new ZipInputStream(new ByteArrayInputStream(extracted))) {
                var file = zip.getNextEntry();
                require(file != null && file.getName().equals("probe.bin"), "recovered transfer must remain a ZIP");
                require(Arrays.equals(entry, zip.readAllBytes()), "recovered ZIP entry content must be exact");
            }
        }
        System.out.printf("Current Emotecraft preserves non-zero padding: ZIP=%d B, relay-wire=%d B, upload-wire=%d B, duration=%d ms%n",
                payload.length, serverRelay.wireBytes, clientUpload.wireBytes, padded.durationMs());
    }

    private static void verifyCompression() throws Exception {
        byte[] repetitive = new byte[1024 * 1024];
        Arrays.fill(repetitive, (byte) 'A');
        byte[] envelope = OpusFileTransfer.packFile("original.txt", repetitive);
        require(java.nio.ByteBuffer.wrap(envelope).getInt() == 0x454d4643, "compressible content uses 7z envelope");
        require(envelope.length < 4096, "7z reduces repetitive file size");
        require(Arrays.equals(repetitive, OpusFileTransfer.restoreFile(envelope).bytes()), "7z restores exact original");
        var carrier = OpusFileTransfer.carrier();
        var encoded = OpusFileTransfer.encode(carrier, UUID.randomUUID(), 0, 1, envelope);
        var animation = MusicTracks.fileTransferReplay(encoded, UUID.randomUUID());
        var received = roundTrip(animation, PacketBound.CLIENT, PacketBound.SERVER);
        require(Arrays.equals(repetitive, OpusFileTransfer.restoreFile(
                OpusFileTransfer.decode(received.sound).payload()).bytes()), "7z envelope survives Emotecraft wire");
        byte[] archive = Arrays.copyOfRange(envelope, 43 + "original.txt".length(), envelope.length);
        require(archive[0] == 0x37 && archive[1] == 0x7a, "payload is a real 7z archive");
        try {
            TransferArchive.restore("other.txt", repetitive.length, archive);
            throw new AssertionError("archive filename mismatch accepted");
        } catch (java.io.IOException expected) { }
        try {
            TransferArchive.restore("original.txt", 10, archive);
            throw new AssertionError("decompressed size mismatch accepted");
        } catch (java.io.IOException expected) { }
        byte[] oversize = envelope.clone();
        java.nio.ByteBuffer.wrap(oversize).putInt(7, OpusFileTransfer.MAX_FILE_BYTES + 1);
        try {
            OpusFileTransfer.restoreFile(oversize);
            throw new AssertionError("oversized original metadata accepted");
        } catch (java.io.IOException expected) { }
        byte[] corrupt = envelope.clone();
        corrupt[11] ^= 1;
        try {
            OpusFileTransfer.restoreFile(corrupt);
            throw new AssertionError("compressed original hash mismatch accepted");
        } catch (java.io.IOException expected) { }
        byte[] random = new byte[32768];
        new Random(7).nextBytes(random);
        byte[] raw = OpusFileTransfer.packFile("random.bin", random);
        require(java.nio.ByteBuffer.wrap(raw).getInt() == 0x454d4642, "incompressible data retains legacy raw envelope");
        require(Arrays.equals(random, OpusFileTransfer.restoreFile(raw).bytes()), "raw envelope remains compatible");
        require(new OpusFileTransfer.Status("file", 50, 100, "preparing", 0).active(), "compression remains active in HUD");
        require(new OpusFileTransfer.Status("file", 1, 1, "restoring", 0).active(), "restoration remains active in HUD");
        Thread.currentThread().interrupt();
        try {
            OpusFileTransfer.packFile("cancelled.bin", random);
            throw new AssertionError("cancelled compression continued");
        } catch (java.io.InterruptedIOException expected) {
        } finally {
            Thread.interrupted();
        }
        System.out.println("7z compression, raw fallback, original hash/size/name boundaries and cancellation passed; 1 MiB -> " + envelope.length + " B");
    }

    private static void verifySilentCarrier() throws Exception {
        var carrier = OpusFileTransfer.carrier();
        require(OpusFileTransfer.maxChunkBytes(carrier) == 128 * 1024, "128 KiB carrier capacity");
        byte[] payload = new byte[128 * 1024];
        new Random(128).nextBytes(payload);
        var encoded = OpusFileTransfer.encode(carrier, UUID.randomUUID(), 0, 1, payload);
        var animation = MusicTracks.fileTransferReplay(encoded, UUID.randomUUID());
        var upload = roundTrip(animation, PacketBound.SERVER, PacketBound.CLIENT);
        var relay = roundTrip(animation, PacketBound.CLIENT, PacketBound.SERVER);
        for (var received : new WireSound[]{upload, relay}) {
            require(Arrays.equals(payload, OpusFileTransfer.decode(received.sound).payload()),
                    "full 128 KiB chunk survives Emotecraft serialization");
        }
        require(MusicTracks.streamPacketBytes(animation) == upload.wireBytes, "rate budget measures serialized upload");
        require(Arrays.equals(carrier.decoded().get().samples(), encoded.decoded().get().samples()),
                "full 128 KiB padding preserves silence decoding");
        try {
            OpusFileTransfer.encode(carrier, UUID.randomUUID(), 0, 1, new byte[128 * 1024 + 1]);
            throw new AssertionError("oversized chunk accepted");
        } catch (OpusFileTransfer.OpusFileTransferException expected) { }
        System.out.printf("128 KiB carrier passed: duration=%d ms, upload=%d B, relay=%d B%n",
                carrier.durationMs(), upload.wireBytes, relay.wireBytes);
    }

    private static void verifySendBudget() {
        var budget = new OpusFileTransfer.SendBudget(0);
        require(!budget.acquire(128 * 1024, 0), "rate budget starts without an initial burst");
        require(!budget.acquire(128 * 1024, 50_000_000L), "rate budget waits for enough bytes");
        require(budget.acquire(128 * 1024, 62_500_000L), "2 MiB/s replenishes 128 KiB in 62.5 ms");
        require(!budget.acquire(1, 62_500_000L), "consumed bytes cannot be reused");
        require(budget.acquire(128 * 1024, 10_000_000_000L), "stalled tick can resume");
        require(budget.acquire(128 * 1024, 10_000_000_000L), "catch-up burst is bounded to 256 KiB");
        require(!budget.acquire(1, 10_000_000_000L), "long stall cannot create an unlimited burst");
        var sustained = new OpusFileTransfer.SendBudget(0);
        long sent = 0;
        for (long now = 0; now <= 1_000_000_000L; now += 50_000_000L) {
            for (int i = 0; i < 4 && sustained.acquire(128 * 1024, now); i++) sent += 128 * 1024;
        }
        require(sent == OpusFileTransfer.SEND_BYTES_PER_SECOND, "20 tick/s obeys serialized byte rate");
        System.out.println("2 MiB/s serialized-byte budget and bounded catch-up passed");
    }

    private static void verifyLargeFile() throws Exception {
        Path file = Files.createTempFile("emusic-100MiB-", ".bin");
        try {
            byte[] block = new byte[1024 * 1024];
            var random = new Random(100);
            try (var output = Files.newOutputStream(file)) {
                for (int i = 0; i < 100; i++) {
                    random.nextBytes(block);
                    output.write(block);
                }
            }
            var chunks = OpusFileTransfer.prepare(file, new MusicTracks(file.getParent()));
            require(chunks.size() == 801, "100 MiB uses 801 chunks including envelope tail");
            var assembler = new OpusFileTransfer.Assembler();
            byte[] completed = null;
            for (int i = 0; i < chunks.size(); i++) {
                var animation = chunks.get(i);
                var uploaded = roundTrip(animation, PacketBound.SERVER, PacketBound.CLIENT);
                var relayed = roundTrip(animation, PacketBound.CLIENT, PacketBound.SERVER);
                require(Arrays.equals(OpusFileTransfer.decode(uploaded.sound).payload(),
                        OpusFileTransfer.decode(relayed.sound).payload()), "large transfer wire directions agree");
                completed = assembler.accept(OpusFileTransfer.decode(relayed.sound));
            }
            require(completed != null, "100 MiB transfer assembled");
            Path saved = OpusFileTransfer.saveReceived(file.getParent(), UUID.randomUUID(), completed);
            try {
                require(Files.size(saved) == 100L * 1024 * 1024, "100 MiB file size retained");
                require(Files.mismatch(file, saved) == -1, "100 MiB file bytes retained");
            } finally {
                Files.deleteIfExists(saved);
                Files.deleteIfExists(saved.getParent());
            }
            Files.write(file, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
            try {
                OpusFileTransfer.prepare(file, new MusicTracks(file.getParent()));
                throw new AssertionError("files larger than 100 MiB accepted");
            } catch (java.io.IOException expected) { }
            System.out.println("100 MiB exact recovery passed across " + chunks.size() + " chunks; oversized input rejected");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private record WireSound(OpusSound sound, int wireBytes) {}

    private static WireSound roundTrip(com.zigythebird.playeranimcore.animation.Animation animation,
                                       PacketBound outbound, PacketBound inbound) {
        var builder = new EmotePacket.Builder();
        if (outbound == PacketBound.CLIENT) builder.configureToStreamEmote(animation, UUID.randomUUID());
        else builder.configureToStreamEmote(animation);
        var buffer = Unpooled.buffer();
        try {
            builder.build().write(buffer, outbound);
            byte[] wire = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), wire);
            var input = Unpooled.wrappedBuffer(wire);
            try {
                var decoded = new EmotePacket(input, inbound);
                return new WireSound((OpusSound) decoded.data.emoteData.data().getRaw(SongPacket.OPUS_KEY), wire.length);
            } finally {
                input.release();
            }
        } finally {
            buffer.release();
        }
    }

    private static byte[] extractPaddingPayload(OpusSound sound, int length) {
        byte[] output = new byte[length];
        int cursor = 0;
        for (int i = 0; i < sound.packetCount(); i++) {
            int offset = sound.offset(i), packetLength = sound.length(i);
            byte[] data = sound.data();
            if ((data[offset] & 3) != 3 || packetLength < 3 || (data[offset + 1] & 0x40) == 0) continue;
            int padding = data[offset + 2] & 0xff;
            if (padding == 0 || padding > packetLength - 3) continue;
            int count = Math.min(padding, output.length - cursor);
            System.arraycopy(data, offset + packetLength - padding, output, cursor, count);
            cursor += count;
            if (cursor == output.length) break;
        }
        require(cursor == length, "all ZIP bytes must survive Opus packet extraction");
        return output;
    }
}
