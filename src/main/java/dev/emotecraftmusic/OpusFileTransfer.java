package dev.emotecraftmusic;

import io.github.kosmx.emotes.common.opus.OpusSound;
import com.zigythebird.playeranimcore.animation.Animation;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.UUID;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import java.util.zip.CRC32C;

/**
 * File chunks carried in non-zero Opus padding. This is deliberately a private
 * Emotecraft extension and requires the matching client mod on both ends.
 */
public final class OpusFileTransfer {
    private static final int MAGIC = 0x454d4631; // EMF1
    private static final int VERSION = 1;
    private static final int COMPRESSED_MAGIC = 0x454d4643; // EMFC
    private static final int FILE_MAGIC = 0x454d4642; // EMFB
    private static final int MAX_NAME_BYTES = 768;
    private static final int HEADER = 4 + 1 + 16 + 4 + 4 + 4 + 4;
    private static final int MAX_PADDING = 233;
    static final int MAX_CHUNK_BYTES = 128 * 1024;
    static final int SEND_BYTES_PER_SECOND = 2 * 1024 * 1024;
    private static final int MAX_TOTAL_CHUNKS = 65_536;
    private static final int CHUNKS_PER_TICK = 4;
    static final int MAX_FILE_BYTES = 100 * 1024 * 1024;
    private static final int MAX_ENVELOPE_BYTES = MAX_FILE_BYTES + MAX_NAME_BYTES + 42;
    private static final long ANIMATION_NAMESPACE = 0x656d66696c653001L;
    private static final long RECEIVE_TIMEOUT_MILLIS = 120_000;
    private static final Map<UUID, Incoming> INCOMING = new ConcurrentHashMap<>();
    private static final Set<OpusSound> TRANSFER_SOUNDS = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<OpusSound, Boolean>()));
    private static Send outgoing;
    private static java.util.concurrent.Future<?> preparation;
    private static long preparationGeneration;
    private static final java.util.concurrent.ExecutorService FILE_WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
                var thread = new Thread(task, "emusic-file-worker");
                thread.setDaemon(true);
                return thread;
            });
    record Status(String id, String name, int chunks, int total, String phase, long updated) {
        Status(String name, int chunks, int total, String phase, long updated) {
            this(name, name, chunks, total, phase, updated);
        }
        float progress() { return total == 0 ? 0 : Math.clamp(chunks / (float) total, 0, 1); }
        boolean active() { return phase.equals("preparing") || phase.equals("restoring") || phase.equals("sending") || phase.equals("receiving"); }
    }
    private static volatile Status sent;
    private static volatile Path outgoingFile;
    private static volatile long outgoingFileSize;
    private static final Map<UUID, Status> RECEPTIONS = new ConcurrentHashMap<>();
    static boolean busy() { return outgoing != null || preparation != null; }
    static List<Status> statuses() {
        long now = System.currentTimeMillis();
        var rows = new ArrayList<Status>();
        if (sent != null && (sent.active() || now - sent.updated() < 6000)) rows.add(sent);
        RECEPTIONS.values().stream().filter(row -> row.active() || now - row.updated() < 6000)
                .sorted(java.util.Comparator.comparingLong(Status::updated).reversed()).limit(3).forEach(rows::add);
        return List.copyOf(rows);
    }
    private static void sendStatus(String phase) {
        if (sent != null) sent = new Status(sent.id(), sent.name(), outgoing == null ? sent.chunks() : outgoing.index,
                sent.total(), phase, System.currentTimeMillis());
    }

    private OpusFileTransfer() {}

    private static final class Send {
        final LocalPlayer player;
        final List<Animation> animations;
        int index;
        Animation pending;
        int pendingBytes;
        final SendBudget budget = new SendBudget(System.nanoTime());

        Send(LocalPlayer player, List<Animation> animations) {
            this.player = player;
            this.animations = animations;
        }
    }

    /** Limits serialized Emotecraft bytes and bounds catch-up after a stalled client tick. */
    static final class SendBudget {
        private static final int BURST_BYTES = 256 * 1024;
        private double available;
        private long updated;

        SendBudget(long now) { updated = now; }

        boolean acquire(int bytes, long now) {
            if (bytes < 1 || bytes > BURST_BYTES) throw new IllegalArgumentException("invalid packet budget");
            long elapsed = Math.max(0, now - updated);
            updated = now;
            available = Math.min(BURST_BYTES, available + elapsed * (SEND_BYTES_PER_SECOND / 1_000_000_000d));
            if (available < bytes) return false;
            available -= bytes;
            return true;
        }
    }

    static OpusSound carrier() throws OpusFileTransferException {
        // 570 valid 20 ms mono silence frames provide 11.4 seconds of bitrate budget.
        // The actual transfer consumes compressed packet padding without playing this clock.
        int packets = 570;
        byte[] data = new byte[packets * 3];
        int[] offsets = new int[packets + 1];
        for (int i = 0; i < packets; i++) {
            offsets[i] = i * 3;
            data[i * 3] = (byte) 0xf8;
            data[i * 3 + 1] = (byte) 0xff;
            data[i * 3 + 2] = (byte) 0xfe;
        }
        offsets[packets] = data.length;
        try {
            return new OpusSound(0, 0, 0, null, null, data, offsets);
        } catch (Exception e) {
            throw new OpusFileTransferException("silent transfer carrier rejected", e);
        }
    }

    record Chunk(UUID transferId, int index, int total, byte[] payload) {}

    static int maxChunkBytes(OpusSound carrier) {
        int packets = carrier.packetCount();
        if (packets < 1) return 0;
        return Math.min(MAX_CHUNK_BYTES, packets * MAX_PADDING - HEADER);
    }

    static OpusSound encode(OpusSound carrier, UUID transferId, int index, int total, byte[] payload)
            throws OpusFileTransferException {
        if (payload.length > maxChunkBytes(carrier)) throw new OpusFileTransferException("chunk exceeds carrier capacity");
        if (index < 0 || total < 1 || index >= total) throw new OpusFileTransferException("invalid chunk coordinates");
        var header = ByteBuffer.allocate(HEADER).order(ByteOrder.BIG_ENDIAN);
        header.putInt(MAGIC).put((byte) VERSION).putLong(transferId.getMostSignificantBits())
                .putLong(transferId.getLeastSignificantBits()).putInt(index).putInt(total)
                .putInt(payload.length).putInt(crc(payload));
        byte[] framed = new byte[HEADER + payload.length];
        System.arraycopy(header.array(), 0, framed, 0, HEADER);
        System.arraycopy(payload, 0, framed, HEADER, payload.length);
        return withPadding(carrier, framed);
    }

    static Chunk decode(OpusSound sound) throws OpusFileTransferException {
        var out = new ByteArrayOutputStream();
        for (int i = 0; i < sound.packetCount(); i++) {
            int offset = sound.offset(i), length = sound.length(i);
            byte[] data = sound.data();
            if ((data[offset] & 3) != 3 || length < 3 || (data[offset + 1] & 0x40) == 0) continue;
            int padding = data[offset + 2] & 0xff;
            if (padding < 1 || padding > length - 3) continue;
            out.write(data, offset + length - padding, padding);
        }
        byte[] framed = out.toByteArray();
        if (framed.length < HEADER) throw new OpusFileTransferException("file chunk header missing");
        var header = ByteBuffer.wrap(framed).order(ByteOrder.BIG_ENDIAN);
        if (header.getInt() != MAGIC || header.get() != VERSION) throw new OpusFileTransferException("unknown file chunk");
        var id = new UUID(header.getLong(), header.getLong());
        int index = header.getInt(), total = header.getInt(), length = header.getInt(), expected = header.getInt();
        if (index < 0 || total < 1 || total > MAX_TOTAL_CHUNKS || index >= total
                || length < 1 || length > MAX_CHUNK_BYTES || length != framed.length - HEADER) {
            throw new OpusFileTransferException("invalid file chunk header");
        }
        byte[] payload = Arrays.copyOfRange(framed, HEADER, HEADER + length);
        if (crc(payload) != expected) throw new OpusFileTransferException("file chunk checksum failed");
        return new Chunk(id, index, total, payload);
    }

    public static boolean matches(Animation animation) {
        return animation != null && animation.uuid().getMostSignificantBits() == ANIMATION_NAMESPACE;
    }

    static boolean isTransferSound(Object sound) {
        return sound instanceof OpusSound opus && TRANSFER_SOUNDS.contains(opus);
    }

    static void start(Minecraft client, Path file, MusicTracks tracks) throws IOException {
        if (!(client.player instanceof LocalPlayer player) || client.level == null) throw new IOException("world required");
        if (busy()) throw new IOException("file transfer is busy");
        long generation = ++preparationGeneration;
        String name = file.getFileName().toString();
        outgoingFile = file.toAbsolutePath();
        outgoingFileSize = Files.size(file);
        sent = new Status("send:" + generation, name, 0, 100, "preparing", System.currentTimeMillis());
        var task = new java.util.concurrent.FutureTask<Void>(() -> {
            try {
                var animations = prepare(file, tracks, progress -> {
                    if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                    client.execute(() -> {
                        if (generation == preparationGeneration && preparation != null) {
                            sent = new Status("send:" + generation, name, progress, 100, "preparing", System.currentTimeMillis());
                        }
                    });
                });
                client.execute(() -> {
                    if (generation != preparationGeneration || preparation == null) return;
                    if (client.player != player || client.level == null) { cancel(); return; }
                    preparation = null;
                    outgoing = new Send(player, animations);
                    sent = new Status("send:" + generation, name, 0, animations.size(), "sending", System.currentTimeMillis());
                });
            } catch (Exception e) {
                if (!Thread.currentThread().isInterrupted()) client.execute(() -> {
                    if (generation != preparationGeneration || preparation == null) return;
                    preparation = null;
                    sent = new Status("send:" + generation, name, 0, 0, "failed", System.currentTimeMillis());
                    client.gui.chatListener().handleSystemMessage(
                            MusicText.tr("emotecraft_music.file.failed", e.getMessage()), false);
                });
            }
            return null;
        });
        preparation = task;
        FILE_WORKER.execute(task);
    }

    static void tick(Minecraft client) {
        long now = System.currentTimeMillis();
        INCOMING.entrySet().removeIf(entry -> {
            if (entry.getValue().restoring || now - entry.getValue().lastSeen() <= RECEIVE_TIMEOUT_MILLIS) return false;
            var previous = RECEPTIONS.get(entry.getKey());
            if (previous != null) RECEPTIONS.put(entry.getKey(), new Status(previous.id(), previous.name(), previous.chunks(),
                    previous.total(), "interrupted", now));
            return true;
        });
        RECEPTIONS.entrySet().removeIf(entry -> !entry.getValue().active() && now - entry.getValue().updated() > 6000);
        var send = outgoing;
        if (send == null) return;
        if (client.player != send.player || client.level == null || send.player.isRemoved()) {
            sendStatus("interrupted");
            outgoing = null;
            return;
        }
        try {
            for (int count = 0; count < CHUNKS_PER_TICK && send.index < send.animations.size(); count++) {
                if (send.pending == null) {
                    send.pending = send.animations.get(send.index);
                    send.pendingBytes = MusicTracks.streamPacketBytes(send.pending);
                }
                if (!send.budget.acquire(send.pendingBytes, System.nanoTime())) break;
                var packet = new io.github.kosmx.emotes.common.network.EmotePacket.Builder()
                        .configureToStreamEmote(send.pending);
                io.github.kosmx.emotes.main.network.ClientPacketManager.send(packet, null);
                send.index++;
                send.pending = null;
            }
            sendStatus(send.index == send.animations.size() ? "sent" : "sending");
            if (send.index == send.animations.size()) {
                outgoing = null;
                Path file = outgoingFile;
                if (file != null && sent != null) {
                    TransferHistory.record(TransferHistory.Entry.Direction.SENT, sent.name(), outgoingFileSize, file, "sent");
                }
                outgoingFile = null;
            }
        } catch (Exception e) {
            sendStatus("failed");
            outgoing = null;
            org.slf4j.LoggerFactory.getLogger("Emotecraft Music").warn("File transfer failed", e);
        }
    }

    /** Consume file packets before Emotecraft starts an animation or changes the camera. */
    public static boolean receive(Animation animation, UUID sender) {
        if (!matches(animation)) return false;
        var local = Minecraft.getInstance().player;
        if (local == null || !local.getUUID().equals(sender)) observe(animation, sender);
        return true;
    }

    static void observe(Animation animation, UUID sender) {
        if (!matches(animation) || !(animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound)) return;
        TRANSFER_SOUNDS.add(sound);
        try {
            var chunk = decode(sound);
            if (INCOMING.size() >= 16 && !INCOMING.containsKey(chunk.transferId())) {
                throw new OpusFileTransferException("too many active file transfers");
            }
            if (chunk.total() > MAX_TOTAL_CHUNKS) throw new OpusFileTransferException("too many file chunks");
            var incoming = INCOMING.computeIfAbsent(chunk.transferId(), ignored -> new Incoming(sender));
            if (!incoming.sender().equals(sender)) throw new OpusFileTransferException("transfer sender changed");
            incoming.touch();
            if (incoming.restoring) return;
            byte[] completed = incoming.assembler().accept(chunk);
            RECEPTIONS.put(chunk.transferId(), new Status(chunk.transferId().toString(), sender.toString().substring(0, 8),
                    incoming.assembler().received(), chunk.total(), "receiving", System.currentTimeMillis()));
            if (completed != null) {
                incoming.restoring = true;
                incoming.assembler().clear();
                RECEPTIONS.put(chunk.transferId(), new Status(chunk.transferId().toString(), sender.toString().substring(0, 8), chunk.total(),
                        chunk.total(), "restoring", System.currentTimeMillis()));
                FILE_WORKER.execute(() -> {
                    if (INCOMING.get(chunk.transferId()) != incoming) return;
                    try {
                        Path directory = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
                                .resolve("emotecraft-music").resolve("received");
                        Files.createDirectories(directory);
                        Path target = saveReceived(directory, chunk.transferId(), completed);
                        if (!INCOMING.remove(chunk.transferId(), incoming)) return;
                        RECEPTIONS.put(chunk.transferId(), new Status(chunk.transferId().toString(), target.getFileName().toString(), chunk.total(),
                                chunk.total(), "received", System.currentTimeMillis()));
                        TransferHistory.record(TransferHistory.Entry.Direction.RECEIVED, target.getFileName().toString(),
                                Files.size(target), target, "received");
                        var client = Minecraft.getInstance();
                        client.execute(() -> client.gui.chatListener().handleSystemMessage(
                                MusicText.tr("emotecraft_music.file.received", target.toString()), false));
                    } catch (Exception e) {
                        if (INCOMING.remove(chunk.transferId(), incoming)) {
                            RECEPTIONS.put(chunk.transferId(), new Status(chunk.transferId().toString(), sender.toString().substring(0, 8),
                                    chunk.total(), chunk.total(), "failed", System.currentTimeMillis()));
                        }
                        org.slf4j.LoggerFactory.getLogger("Emotecraft Music").warn("File restoration failed", e);
                    }
                });
            }
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger("Emotecraft Music").warn("File chunk could not be received", e);
        }
    }

    static List<Animation> prepare(Path file, MusicTracks tracks) throws IOException, OpusFileTransferException {
        return prepare(file, tracks, ignored -> {});
    }

    private static List<Animation> prepare(Path file, MusicTracks tracks, java.util.function.IntConsumer progress)
            throws IOException, OpusFileTransferException {
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("file size is outside transfer limits");
        bytes = packFile(file.getFileName().toString(), bytes, progress);
        TransferArchive.checkCancelled();
        var carrier = carrier();
        int capacity = maxChunkBytes(carrier);
        if (capacity < 1) throw new IOException("carrier has no transfer capacity");
        int total = Math.ceilDiv(bytes.length, capacity);
        UUID transferId = UUID.randomUUID();
        // Generate carriers only as the queue sends them, including for 100 MiB files.
        byte[] envelope = bytes;
        return new java.util.AbstractList<Animation>() {
            @Override public int size() { return total; }
            @Override public Animation get(int index) {
                java.util.Objects.checkIndex(index, total);
                int start = index * capacity;
                byte[] payload = Arrays.copyOfRange(envelope, start, Math.min(start + capacity, envelope.length));
                try {
                    return MusicTracks.fileTransferReplay(encode(carrier, transferId, index, total, payload),
                            new UUID(ANIMATION_NAMESPACE, transferId.getLeastSignificantBits() ^ index));
                } catch (IOException | OpusFileTransferException e) {
                    throw new IllegalStateException("file chunk could not be encoded", e);
                }
            }
        };
    }

    record RestoredFile(String name, byte[] bytes) {}

    static byte[] packFile(String name, byte[] bytes) throws IOException {
        return packFile(name, bytes, ignored -> {});
    }

    private static byte[] packFile(String name, byte[] bytes, java.util.function.IntConsumer progress) throws IOException {
        byte[] filename = safeFilename(name).getBytes(StandardCharsets.UTF_8);
        if (filename.length > MAX_NAME_BYTES || bytes.length > MAX_FILE_BYTES) {
            throw new IOException("file metadata exceeds transfer limits");
        }
        byte[] compressed = TransferArchive.compress(name, bytes, progress);
        byte[] payload = compressed == null ? bytes : compressed;
        var output = ByteBuffer.allocate(42 + filename.length + payload.length + (compressed == null ? 0 : 1));
        output.putInt(compressed == null ? FILE_MAGIC : COMPRESSED_MAGIC);
        if (compressed != null) output.put((byte) 1); // 7z / LZMA2
        return output.putShort((short) filename.length).putInt(bytes.length)
                .put(sha256(bytes)).put(filename).put(payload).array();
    }

    static RestoredFile restoreFile(byte[] envelope) throws IOException {
        if (envelope.length < 42 || envelope.length > MAX_ENVELOPE_BYTES) throw new IOException("invalid file envelope");
        var input = ByteBuffer.wrap(envelope);
        int magic = input.getInt();
        boolean compressed = magic == COMPRESSED_MAGIC;
        if (magic != FILE_MAGIC && !compressed) throw new IOException("unknown file envelope");
        if (compressed && (envelope.length < 43 || input.get() != 1)) throw new IOException("unknown compression format");
        int nameLength = Short.toUnsignedInt(input.getShort());
        int size = input.getInt();
        if (nameLength < 1 || nameLength > MAX_NAME_BYTES || size < 0 || size > MAX_FILE_BYTES
                || input.remaining() < 32 + nameLength || (!compressed && input.remaining() != 32 + nameLength + size)) {
            throw new IOException("invalid file metadata");
        }
        byte[] expectedHash = new byte[32];
        input.get(expectedHash);
        byte[] filename = new byte[nameLength];
        input.get(filename);
        String name = new String(filename, StandardCharsets.UTF_8);
        if (!Arrays.equals(filename, name.getBytes(StandardCharsets.UTF_8)) || !name.equals(safeFilename(name))) {
            throw new IOException("invalid received filename");
        }
        byte[] payload = new byte[input.remaining()];
        input.get(payload);
        byte[] bytes = compressed ? TransferArchive.restore(name, size, payload) : payload;
        if (!MessageDigest.isEqual(expectedHash, sha256(bytes))) throw new IOException("file SHA-256 mismatch");
        return new RestoredFile(name, bytes);
    }

    static Path saveReceived(Path directory, UUID transferId, byte[] envelope) throws IOException {
        var file = restoreFile(envelope);
        // Each transfer has a dedicated directory so matching filenames keep their contents.
        Path transferDirectory = directory.resolve(transferId.toString());
        Files.createDirectories(transferDirectory);
        Path target = transferDirectory.resolve(file.name());
        Path temporary = Files.createTempFile(transferDirectory, "received-", ".part");
        try {
            Files.write(temporary, file.bytes());
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return target;
    }

    private static String safeFilename(String name) throws IOException {
        if (name.isBlank() || name.equals(".") || name.equals("..") || name.length() > 240
                || name.endsWith(".") || name.endsWith(" ")
                || name.chars().anyMatch(c -> c < 32 || "\\/:*?\"<>|".indexOf(c) >= 0)) {
            throw new IOException("unsupported filename");
        }
        String stem = name.split("\\.", 2)[0].toUpperCase(java.util.Locale.ROOT);
        if (stem.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) throw new IOException("reserved filename");
        return name;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] assemble(java.util.Map<Integer, byte[]> chunks, UUID transferId, int total)
            throws OpusFileTransferException {
        if (total < 1 || chunks.size() != total) throw new OpusFileTransferException("file chunks incomplete");
        var out = new ByteArrayOutputStream(chunks.values().stream().mapToInt(value -> value.length).sum());
        for (int i = 0; i < total; i++) {
            byte[] payload = chunks.get(i);
            if (payload == null) throw new OpusFileTransferException("file chunk missing");
            out.writeBytes(payload);
        }
        return out.toByteArray();
    }

    private static OpusSound withPadding(OpusSound source, byte[] framed) throws OpusFileTransferException {
        int count = source.packetCount();
        byte[] data = new byte[source.data().length + count * 2 + framed.length];
        int[] offsets = new int[count + 1];
        int cursor = 0, payloadOffset = 0;
        for (int i = 0; i < count; i++) {
            offsets[i] = cursor;
            int offset = source.offset(i), length = source.length(i);
            byte[] packet = Arrays.copyOfRange(source.data(), offset, offset + length);
            int remainingPackets = count - i;
            int chunk = Math.min(MAX_PADDING, Math.ceilDiv(framed.length - payloadOffset, remainingPackets));
            if (chunk == 0) {
                System.arraycopy(packet, 0, data, cursor, length);
                cursor += length;
                continue;
            }
            if ((packet[0] & 3) != 0) throw new OpusFileTransferException("carrier uses unsupported Opus framing");
            data[cursor++] = (byte) ((packet[0] & 0xfc) | 3);
            data[cursor++] = 0x41;
            data[cursor++] = (byte) chunk;
            System.arraycopy(packet, 1, data, cursor, packet.length - 1);
            cursor += packet.length - 1;
            System.arraycopy(framed, payloadOffset, data, cursor, chunk);
            cursor += chunk;
            payloadOffset += chunk;
        }
        if (payloadOffset != framed.length) throw new OpusFileTransferException("chunk does not fit carrier");
        offsets[count] = cursor;
        try {
            return new OpusSound(source.preSkip(), source.endTrim(), source.outputGain(), null,
                    source.loopStart() == OpusSound.NO_LOOP ? null : source.loopStart(),
                    Arrays.copyOf(data, cursor), offsets);
        } catch (Exception e) {
            throw new OpusFileTransferException("carrier rejected padded Opus", e);
        }
    }

    private static final class Incoming {
        private final UUID sender;
        private volatile boolean restoring;
        private final Assembler assembler = new Assembler();
        private volatile long lastSeen = System.currentTimeMillis();

        Incoming(UUID sender) { this.sender = sender; }
        UUID sender() { return sender; }
        Assembler assembler() { return assembler; }
        long lastSeen() { return lastSeen; }
        void touch() { lastSeen = System.currentTimeMillis(); }
    }

    static boolean cancel() {
        if (preparation != null) {
            preparationGeneration++;
            preparation.cancel(true);
            preparation = null;
            sendStatus("interrupted");
            return true;
        }
        var send = outgoing;
        if (send == null) return false;
        sendStatus("interrupted");
        outgoing = null;
        return true;
    }

    static void reset() {
        cancel();
        outgoing = null;
        INCOMING.clear();
        RECEPTIONS.clear();
        sent = null;
        TRANSFER_SOUNDS.clear();
    }

    static final class Assembler {
        private UUID transferId;
        private int total;
        private int bytes;
        private final HashMap<Integer, byte[]> chunks = new HashMap<>();

        synchronized byte[] accept(Chunk chunk) throws OpusFileTransferException {
            if (chunk.index() < 0 || chunk.index() >= chunk.total() || chunk.payload().length == 0
                    || chunk.payload().length > MAX_CHUNK_BYTES) throw new OpusFileTransferException("invalid chunk");
            var previous = chunks.get(chunk.index());
            if (previous != null && !Arrays.equals(previous, chunk.payload())) {
                throw new OpusFileTransferException("conflicting duplicate chunk");
            }
            if (transferId == null) {
                transferId = chunk.transferId();
                total = chunk.total();
                if (total < 1 || total > MAX_TOTAL_CHUNKS) throw new OpusFileTransferException("invalid file size");
            }
            if (!transferId.equals(chunk.transferId()) || total != chunk.total()) {
                throw new OpusFileTransferException("mixed file transfers");
            }
            if (!chunks.containsKey(chunk.index())) {
                int nextBytes = Math.addExact(bytes, chunk.payload().length);
                if (nextBytes > MAX_ENVELOPE_BYTES) throw new OpusFileTransferException("file exceeds size limit");
                chunks.put(chunk.index(), chunk.payload().clone());
                bytes = nextBytes;
            }
            return chunks.size() == total ? assemble(chunks, transferId, total) : null;
        }

        int received() { return chunks.size(); }
        int total() { return total; }
        void clear() { transferId = null; total = 0; bytes = 0; chunks.clear(); }
    }

    private static int crc(byte[] bytes) {
        var crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }

    static final class OpusFileTransferException extends Exception {
        OpusFileTransferException(String message) { super(message); }
        OpusFileTransferException(String message, Throwable cause) { super(message, cause); }
    }
}
