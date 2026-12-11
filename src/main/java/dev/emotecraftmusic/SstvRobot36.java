package dev.emotecraftmusic;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Robot 36 VIS framing and alternating Cr/Cb scan lines on mono 48 kHz PCM. */
final class SstvRobot36 {
    static final int WIDTH = 320;
    static final int HEIGHT = 240;
    static final int RATE = 48_000;
    static final int LINE = 7_200;
    private static final int HEADER = 43_680;
    private static final int SYNC = 432;
    private static final int LUMA = 576;
    private static final int CHROMA = 5_088;
    private static final int VIS = 0x08;

    record Image(int startSample, int[] pixels, int lines) {}

    static void writeWave(int[] pixels, Path file) throws IOException, InterruptedException {
        if (pixels.length != WIDTH * HEIGHT) throw new IllegalArgumentException("Robot 36 image dimensions");
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            int bytes = (HEADER + HEIGHT * LINE + RATE / 10) * Short.BYTES;
            out.writeBytes("RIFF");
            out.writeInt(Integer.reverseBytes(36 + bytes));
            out.writeBytes("WAVEfmt ");
            out.writeInt(Integer.reverseBytes(16));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeInt(Integer.reverseBytes(RATE));
            out.writeInt(Integer.reverseBytes(RATE * 2));
            out.writeShort(Short.reverseBytes((short) 2));
            out.writeShort(Short.reverseBytes((short) 16));
            out.writeBytes("data");
            out.writeInt(Integer.reverseBytes(bytes));
            var tone = new Tone(out);
            tone.append(1900, 14_400);
            tone.append(1200, 480);
            tone.append(1900, 14_400);
            tone.append(1200, 1_440);
            for (int bit = 0; bit < 7; bit++) tone.append((VIS & (1 << bit)) == 0 ? 1300 : 1100, 1_440);
            tone.append(1100, 1_440); // even parity for VIS 8
            tone.append(1200, 1_440);
            for (int row = 0; row < HEIGHT; row++) {
                if (Thread.interrupted()) throw new InterruptedException();
                boolean cr = (row & 1) == 0;
                tone.append(1200, SYNC);
                tone.append(1500, LUMA - SYNC);
                for (int col = 0; col < WIDTH; col++) {
                    int pixel = pixels[row * WIDTH + col];
                    double y = luma(pixel);
                    tone.append(video(y), pixelSamples(col, 4_224));
                }
                tone.append(cr ? 1500 : 2300, 216);
                tone.append(1900, 72);
                int other = (row ^ 1) * WIDTH;
                for (int col = 0; col < WIDTH; col++) {
                    int pixel = pixels[row * WIDTH + col];
                    int paired = pixels[other + col];
                    tone.append(video((chroma(pixel, cr) + chroma(paired, cr)) * 0.5), pixelSamples(col, 2_112));
                }
            }
            tone.append(1500, RATE / 10);
        }
    }

    private static double luma(int pixel) {
        return 0.299 * ((pixel >> 16) & 255) + 0.587 * ((pixel >> 8) & 255) + 0.114 * (pixel & 255);
    }

    private static double chroma(int pixel, boolean cr) {
        return 128 + (cr ? 0.713 * (((pixel >> 16) & 255) - luma(pixel)) : 0.564 * ((pixel & 255) - luma(pixel)));
    }

    private static double video(double value) { return 1500 + 800 * Math.clamp(value, 0, 255) / 255; }

    private static int pixelSamples(int col, int duration) {
        return (col + 1) * duration / WIDTH - col * duration / WIDTH;
    }

    private static final class Tone {
        private final DataOutputStream out;
        private double phase;

        Tone(DataOutputStream out) { this.out = out; }

        void append(double frequency, int length) throws IOException {
            double step = 2 * Math.PI * frequency / RATE;
            for (int i = 0; i < length; i++) {
                out.writeShort(Short.reverseBytes((short) (18_000 * Math.sin(phase))));
                phase += step;
                if (phase >= 2 * Math.PI) phase -= 2 * Math.PI;
            }
        }
    }

    /** The framing check gates all image allocation and scans only the beginning of an emote. */
    static Image decode(short[] pcm) {
        int start = detect(pcm);
        if (start < 0) return null;
        int available = Math.min(HEIGHT, (pcm.length - start) / LINE) & ~1;
        if (available < 2) return null;
        int[] pixels = new int[WIDTH * HEIGHT];
        int lines = 0;
        for (int row = 0; row < available; row += 2) {
            int even = start + row * LINE;
            int odd = even + LINE;
            if (!near(pcm, even + SYNC / 2, 1200) || !near(pcm, odd + SYNC / 2, 1200)) break;
            for (int col = 0; col < WIDTH; col++) {
                double cb = scan(pcm, odd + CHROMA, col, 2_112, 28) - 128;
                double cr = scan(pcm, even + CHROMA, col, 2_112, 28) - 128;
                pixels[row * WIDTH + col] = rgb(scan(pcm, even + LUMA, col, 4_224, 23), cb, cr);
                pixels[(row + 1) * WIDTH + col] = rgb(scan(pcm, odd + LUMA, col, 4_224, 23), cb, cr);
            }
            lines += 2;
        }
        return lines == 0 ? null : new Image(start, pixels, lines);
    }

    private static int detect(short[] pcm) {
        // Work back from the VIS start transition. Sample the leaders, break, all seven bits,
        // parity and stop at their centers, then refine the boundary for the pixel clock.
        double previous = 0;
        double earlier = 0;
        int limit = Math.min(RATE * 4, pcm.length - 14_400 - LINE * 2);
        for (int sample = 29_280 - 96; sample < limit; sample += 96) {
            double value = frequency(pcm, sample, 32);
            if ((Math.abs(previous - 1900) < 110 || Math.abs(earlier - 1900) < 110)
                    && Math.abs(value - 1200) < 130) {
                int edge = sample - 48;
                if (near(pcm, edge - 7_200, 1900) && near(pcm, edge - 14_640, 1200)
                        && near(pcm, edge - 21_600, 1900) && near(pcm, edge + 720, 1200)
                        && near(pcm, edge + 13_680, 1200)) {
                    boolean matches = near(pcm, edge + 12_240, 1100);
                    for (int bit = 0; matches && bit < 7; bit++) {
                        matches = near(pcm, edge + 2_160 + bit * 1_440, (VIS & (1 << bit)) == 0 ? 1300 : 1100);
                    }
                    if (matches) {
                        // VIS stop and the first line sync have the same frequency; use
                        // the first back porch as the timing anchor.
                        int porch = edge + 14_400 + SYNC;
                        for (int i = porch - 100; i <= porch + 100; i++) {
                            if (frequency(pcm, i, 24) >= 1350) return i - SYNC;
                        }
                    }
                }
            }
            earlier = previous;
            previous = value;
        }
        return -1;
    }

    private static boolean near(short[] pcm, int center, int tone) {
        return Math.abs(frequency(pcm, center, 84) - tone) < 77;
    }

    private static double scan(short[] pcm, int start, int col, int duration, int radius) {
        int center = start + (2 * col + 1) * duration / (2 * WIDTH);
        return Math.clamp((frequency(pcm, center, radius) - 1500) * 255 / 800, 0, 255);
    }

    /** Least-squares sinusoid estimate using a four-sample lag for conditioning. */
    private static double frequency(short[] pcm, int center, int radius) {
        double correlation = 0;
        double energy = 0;
        int first = Math.max(4, center - radius + 4);
        int end = Math.min(pcm.length - 4, center + radius - 3);
        for (int i = first; i < end; i++) {
            int current = pcm[i];
            correlation += current * ((double) pcm[i - 4] + pcm[i + 4]);
            energy += current * (double) current;
        }
        return energy < 1_000_000 ? 0 : Math.acos(Math.clamp(correlation / (2 * energy), -1, 1)) * RATE / (8 * Math.PI);
    }

    private static int rgb(double y, double cb, double cr) {
        return 0xff000000 | channel(y + 1.402 * cr) << 16 | channel(y - 0.344136 * cb - 0.714136 * cr) << 8
                | channel(y + 1.772 * cb);
    }

    private static int channel(double value) { return Math.clamp((int) Math.round(value), 0, 255); }

    private SstvRobot36() {}
}
