package dev.emotecraftmusic;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32C;

/** Versioned mono 48 kHz OFDM image frame for the digital Emotecraft audio path. */
final class SstvOfdm {
    static final int MAX_IMAGE = 64 * 1024;
    private static final int MAX_LEGACY_PREVIEW = 4 * 1024;
    private static final int RATE = SstvRobot36.RATE;
    private static final int FFT = 512, PREFIX = 48, SYMBOL = FFT + PREFIX;
    private static final int FIRST = 12, CARRIERS = 128, BITS = 2 * CARRIERS;
    private static final int LEGACY_MAGIC = 0x454d4931; // EMI1
    private static final int MAGIC = 0x454d4932; // EMI2
    private static final int HEADER = 24;
    private static final int BLOCK = 1024;
    private static final int GUARD = RATE / 20, TAIL = RATE / 10;
    private static final int[] MASK = {3, 1, 2}; // Punctured constraint-length 7, rate 3/4.
    private static final int[] OUTPUT = new int[128];
    private static final double[] COS = new double[FFT], SIN = new double[FFT];
    static {
        for (int i = 0; i < FFT; i++) {
            COS[i] = Math.cos(2 * Math.PI * i / FFT);
            SIN[i] = Math.sin(2 * Math.PI * i / FFT);
        }
        for (int i = 0; i < OUTPUT.length; i++) {
            OUTPUT[i] = ((Integer.bitCount(i & 0171) & 1) << 1) | (Integer.bitCount(i & 0133) & 1);
        }
    }
    private static final short[] SYNC = synchronization();

    record Decoded(int width, int height, byte[][] strips, int[] endSamples) {
        int endSample() { return endSamples[endSamples.length - 1]; }
    }

    static void writeWave(SstvDigitalImage.Encoded image, Path file) throws IOException, InterruptedException {
        var strips = image.strips();
        if (!validSize(image.width(), image.height()) || strips.length != SstvDigitalImage.stripCount(image.height())) {
            throw new IOException("Invalid OFDM image layout");
        }
        var directory = ByteBuffer.allocate(strips.length * 8);
        int total = 0, payloadSymbols = 0;
        for (byte[] strip : strips) {
            if (!validLength(strip.length) || !validLength(total += strip.length)) {
                throw new IOException("OFDM image payload exceeds frame budget");
            }
            directory.putInt(strip.length).putInt(crc(strip));
            payloadSymbols += symbols(strip.length);
        }
        var header = ByteBuffer.allocate(HEADER).putInt(MAGIC).putInt(image.width()).putInt(image.height())
                .putInt(total).putInt(crc(directory.array()));
        header.putInt(crc(header.array(), HEADER - 4));
        int samples = GUARD + SYNC.length + (symbols(HEADER) + symbols(directory.capacity()) + payloadSymbols) * SYMBOL + TAIL;
        int bytes = samples * 2;
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeBytes("RIFF");
            out.writeInt(Integer.reverseBytes(36 + bytes));
            out.writeBytes("WAVEfmt ");
            out.writeInt(Integer.reverseBytes(16));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeInt(Integer.reverseBytes(RATE));
            out.writeInt(Integer.reverseBytes(2 * RATE));
            out.writeShort(Short.reverseBytes((short) 2));
            out.writeShort(Short.reverseBytes((short) 16));
            out.writeBytes("data");
            out.writeInt(Integer.reverseBytes(bytes));
            out.write(new byte[GUARD * 2]);
            for (short sample : SYNC) out.writeShort(Short.reverseBytes(sample));
            var modem = new Modem();
            modem.write(header.array(), out);
            modem.write(directory.array(), out);
            for (byte[] strip : strips) modem.write(strip, out);
            out.write(new byte[TAIL * 2]);
        }
    }

    record StripLayout(int width, int height, int[] endSamples) {}

    @FunctionalInterface interface StripListener {
        void decoded(StripLayout layout, int index, byte[] verifiedBytes);
    }

    static Decoded decode(short[] pcm) throws InterruptedException { return decode(pcm, null); }

    static Decoded decode(short[] pcm, StripListener listener) throws InterruptedException {
        int sync = locate(pcm);
        if (sync < 0) return null;
        var modem = new Modem();
        int offset = sync + SYNC.length;
        for (int delta : new int[]{0, -1, 1, -2, 2, -3, 3}) {
            int headerStart = offset + delta;
            byte[] bytes = modem.read(pcm, headerStart, HEADER);
            if (bytes == null) continue;
            var header = ByteBuffer.wrap(bytes);
            int magic = header.getInt();
            if ((magic != MAGIC && magic != LEGACY_MAGIC) || header.getInt(HEADER - 4) != crc(bytes, HEADER - 4)) continue;
            int payload = headerStart + symbols(HEADER) * SYMBOL;
            var frame = magic == MAGIC ? decodeStrips(pcm, modem, header, payload, listener) : decodeLegacy(pcm, modem, header, payload);
            if (frame != null) return frame;
        }
        return null;
    }

    private static Decoded decodeStrips(short[] pcm, Modem modem, ByteBuffer header, int start,
                                        StripListener listener) throws InterruptedException {
        int width = header.getInt(), height = header.getInt(), total = header.getInt(), directoryCrc = header.getInt();
        if (!validSize(width, height) || !validLength(total)) return null;
        int count = SstvDigitalImage.stripCount(height), dirLength = count * 8;
        byte[] bytes = checkedRead(pcm, modem, start, dirLength, directoryCrc);
        if (bytes == null) return null;
        var directory = ByteBuffer.wrap(bytes);
        int remaining = total;
        for (int i = 0; i < count; i++) {
            int length = directory.getInt(i * 8);
            if (length < 1 || length > remaining) return null;
            remaining -= length;
        }
        if (remaining != 0) return null;
        byte[][] strips = new byte[count][];
        int[] endSamples = new int[count];
        int cursor = start + symbols(dirLength) * SYMBOL;
        for (int i = 0; i < count; i++) {
            cursor += symbols(directory.getInt(i * 8)) * SYMBOL;
            endSamples[i] = cursor;
        }
        var layout = new StripLayout(width, height, endSamples);
        cursor = start + symbols(dirLength) * SYMBOL;
        for (int i = 0; i < count; i++) {
            int length = directory.getInt(), stripCrc = directory.getInt();
            strips[i] = checkedRead(pcm, modem, cursor, length, stripCrc);
            if (listener != null) listener.decoded(layout, i, strips[i]);
            cursor = endSamples[i];
        }
        return new Decoded(width, height, strips, endSamples);
    }

    private static Decoded decodeLegacy(short[] pcm, Modem modem, ByteBuffer header, int start) throws InterruptedException {
        int previewLength = header.getInt(), length = header.getInt();
        header.getInt(); // Old preview CRC.
        int imageCrc = header.getInt();
        if (previewLength < 0 || previewLength > MAX_LEGACY_PREVIEW || !validLength(length)) return null;
        int imageStart = start + symbols(previewLength) * SYMBOL;
        return new Decoded(0, 0, new byte[][]{checkedRead(pcm, modem, imageStart, length, imageCrc)},
                new int[]{imageStart + symbols(length) * SYMBOL});
    }

    private static byte[] checkedRead(short[] pcm, Modem modem, int start, int length, int checksum) throws InterruptedException {
        byte[] data = modem.read(pcm, start, length);
        return data != null && crc(data) == checksum ? data : null;
    }

    private static boolean validSize(int width, int height) {
        return width > 0 && height > 0 && width <= SstvDigitalImage.MAX_EDGE && height <= SstvDigitalImage.MAX_EDGE;
    }

    private static boolean validLength(int length) { return length > 0 && length <= MAX_IMAGE; }

    private static int crc(byte[] bytes) { return crc(bytes, bytes.length); }
    private static int crc(byte[] bytes, int length) {
        var crc = new CRC32C();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }

    private static int symbols(int bytes) {
        return bytes / BLOCK * blockSymbols(BLOCK) + (bytes % BLOCK == 0 ? 0 : blockSymbols(bytes % BLOCK));
    }

    private static int blockSymbols(int bytes) { return Math.ceilDiv(codedBits(bytes * 8 + 6), BITS); }
    private static int codedBits(int count) { return count / 3 * 4 + (count % 3 == 0 ? 0 : count % 3 + 1); }

    private static short[] synchronization() {
        var random = new Random(0xe1c0);
        short[] sync = new short[2 * FFT];
        double[] real = new double[FFT], imaginary = new double[FFT];
        for (int block = 0; block < 2; block++) {
            Arrays.fill(real, 0);
            Arrays.fill(imaginary, 0);
            for (int k = 7; k < 27; k++) setCarrier(real, imaginary, k, random.nextBoolean() ? 1 : -1,
                    random.nextBoolean() ? 1 : -1);
            fft(real, imaginary, true);
            for (int i = 0; i < FFT; i++) sync[block * FFT + i] = (short) Math.round(real[i] * 100_000);
        }
        return sync;
    }

    private static int locate(short[] pcm) throws InterruptedException {
        int end = Math.min(RATE, pcm.length - SYNC.length - SYMBOL);
        int best = -1;
        double bestScore = .45;
        double energy = 0;
        for (int i = 0; i < SYNC.length; i += 4) energy += (double) SYNC[i] * SYNC[i];
        for (int offset = 0; offset <= end; offset += 4) {
            if ((offset & 2047) == 0 && Thread.interrupted()) throw new InterruptedException();
            double score = correlate(pcm, offset, energy, 4);
            if (score > bestScore) {
                bestScore = score;
                best = offset;
            }
        }
        if (best < 0) return -1;
        energy = 0;
        for (short sample : SYNC) energy += (double) sample * sample;
        int refined = -1;
        bestScore = .70;
        for (int offset = Math.max(0, best - 4); offset <= Math.min(end, best + 4); offset++) {
            double score = correlate(pcm, offset, energy, 1);
            if (score > bestScore) {
                bestScore = score;
                refined = offset;
            }
        }
        return refined;
    }

    private static double correlate(short[] pcm, int offset, double energy, int stride) {
        double dot = 0, observed = 0;
        for (int i = 0; i < SYNC.length; i += stride) {
            double sample = pcm[offset + i];
            dot += sample * SYNC[i];
            observed += sample * sample;
        }
        return observed > 0 ? dot / Math.sqrt(observed * energy) : 0;
    }

    private static final class Modem {
        private final double[] real = new double[FFT], imaginary = new double[FFT];

        void write(byte[] payload, DataOutputStream out) throws IOException, InterruptedException {
            for (int offset = 0; offset < payload.length; offset += BLOCK) {
                if (Thread.interrupted()) throw new InterruptedException();
                int length = Math.min(BLOCK, payload.length - offset);
                int size = blockSymbols(length) * BITS;
                boolean[] bits = new boolean[size];
                int[] slots = slots(size);
                var scramble = new Random(0x1ee7);
                for (int i = 0; i < size; i++) bits[i] = scramble.nextBoolean();
                int state = 0, cursor = 0;
                for (int i = 0; i < length * 8 + 6; i++) {
                    int bit = i < length * 8 ? (payload[offset + i / 8] >>> (7 - i % 8)) & 1 : 0;
                    int history = (state << 1) | bit;
                    int code = OUTPUT[history], mask = MASK[i % 3];
                    if ((mask & 2) != 0) bits[slots[cursor++]] ^= (code & 2) != 0;
                    if ((mask & 1) != 0) bits[slots[cursor++]] ^= (code & 1) != 0;
                    state = history & 63;
                }
                for (int i = 0; i < size; i += BITS) {
                    Arrays.fill(real, 0);
                    Arrays.fill(imaginary, 0);
                    for (int k = 0; k < CARRIERS; k++) setCarrier(real, imaginary, FIRST + k,
                            bits[i + 2 * k] ? -1 : 1, bits[i + 2 * k + 1] ? -1 : 1);
                    fft(real, imaginary, true);
                    for (int j = -PREFIX; j < FFT; j++) {
                        int sample = Math.clamp((int) Math.round(real[j & (FFT - 1)] * 82_000), -32767, 32767);
                        out.writeShort(Short.reverseBytes((short) sample));
                    }
                }
            }
        }

        byte[] read(short[] pcm, int start, int length) throws InterruptedException {
            if (start < 0 || (long) start + symbols(length) * SYMBOL > pcm.length) return null;
            byte[] payload = new byte[length];
            for (int offset = 0; offset < length; offset += BLOCK) {
                if (Thread.interrupted()) throw new InterruptedException();
                int count = Math.min(BLOCK, length - offset);
                int size = blockSymbols(count) * BITS;
                float[] soft = new float[size];
                var scramble = new Random(0x1ee7);
                for (int i = 0; i < size; i += BITS, start += SYMBOL) {
                    for (int j = 0; j < FFT; j++) real[j] = pcm[start + PREFIX + j];
                    Arrays.fill(imaginary, 0);
                    fft(real, imaginary, false);
                    for (int k = 0; k < CARRIERS; k++) {
                        soft[i + 2 * k] = sign(real[FIRST + k], scramble.nextBoolean());
                        soft[i + 2 * k + 1] = sign(imaginary[FIRST + k], scramble.nextBoolean());
                    }
                }
                viterbi(soft, slots(size), payload, offset, count);
            }
            return payload;
        }
    }

    private static float sign(double value, boolean flip) {
        return (float) Math.clamp((flip ? -value : value) / 82_000, -1.5, 1.5);
    }

    private static int[] slots(int size) {
        int[] slots = new int[size];
        for (int i = 0; i < size; i++) slots[i] = i;
        var random = new Random(0x1034);
        for (int i = size - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            int old = slots[j];
            slots[j] = slots[i];
            slots[i] = old;
        }
        return slots;
    }

    private static void viterbi(float[] soft, int[] slots, byte[] payload, int offset, int bytes) {
        int bits = bytes * 8 + 6;
        long[] decisions = new long[bits];
        float[] past = new float[64], next = new float[64];
        Arrays.fill(past, Float.NEGATIVE_INFINITY);
        past[0] = 0;
        int cursor = 0;
        for (int i = 0; i < bits; i++) {
            int mask = MASK[i % 3];
            float a = (mask & 2) == 0 ? 0 : soft[slots[cursor++]];
            float b = (mask & 1) == 0 ? 0 : soft[slots[cursor++]];
            for (int state = 0; state < 64; state++) {
                float low = past[state >>> 1] + metric(OUTPUT[state], a, b);
                float high = past[(state >>> 1) | 32] + metric(OUTPUT[state | 64], a, b);
                if (high > low) decisions[i] |= 1L << state;
                next[state] = Math.max(low, high);
            }
            float[] swap = past;
            past = next;
            next = swap;
        }
        int state = 0;
        for (int i = bits - 1; i >= 0; i--) {
            if (i < bytes * 8 && (state & 1) != 0) payload[offset + i / 8] |= (byte) (1 << (7 - i % 8));
            state = (state >>> 1) | (int) (((decisions[i] >>> state) & 1) << 5);
        }
    }

    private static float metric(int code, float a, float b) {
        return ((code & 2) == 0 ? a : -a) + ((code & 1) == 0 ? b : -b);
    }

    private static void setCarrier(double[] real, double[] imaginary, int bin, double i, double q) {
        real[bin] = real[FFT - bin] = i;
        imaginary[bin] = q;
        imaginary[FFT - bin] = -q;
    }

    private static void fft(double[] real, double[] imaginary, boolean inverse) {
        for (int i = 1, j = 0; i < FFT; i++) {
            int bit = FFT >>> 1;
            for (; (j & bit) != 0; bit >>>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double value = real[i]; real[i] = real[j]; real[j] = value;
                value = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = value;
            }
        }
        for (int span = 2; span <= FFT; span *= 2) {
            int half = span / 2;
            for (int start = 0; start < FFT; start += span) {
                for (int k = 0; k < half; k++) {
                    int angle = k * (FFT / span), a = start + k, b = a + half;
                    double cos = COS[angle], sin = inverse ? SIN[angle] : -SIN[angle];
                    double i = real[b] * cos - imaginary[b] * sin;
                    double q = real[b] * sin + imaginary[b] * cos;
                    real[b] = real[a] - i;
                    imaginary[b] = imaginary[a] - q;
                    real[a] += i;
                    imaginary[a] += q;
                }
            }
        }
        if (inverse) for (int i = 0; i < FFT; i++) {
            real[i] /= FFT;
            imaginary[i] /= FFT;
        }
    }
}
