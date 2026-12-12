package dev.emotecraftmusic;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Fits a photo into the audio frame budget and bounds decoded image dimensions. */
final class SstvDigitalImage {
    static final int MAX_EDGE = 2048;
    private static final int TARGET_STRIPS = 8;
    record Pixels(int width, int height, int[] argb) {}
    record Encoded(int width, int height, byte[][] strips) {}
    record Result(Pixels image, int[] endSamples, int[] stripRows, boolean complete) {
        int endSample() { return endSamples[endSamples.length - 1]; }

        int visibleRows(long played) {
            for (int i = endSamples.length - 1; i >= 0; i--) {
                if (stripRows[i] != 0 && played >= endSamples[i]) return stripRows[i];
            }
            return 0;
        }
    }

    static int stripCount(int height) { return Math.min(TARGET_STRIPS, height); }

    static Encoded encode(BufferedImage source) throws IOException, InterruptedException {
        int edge = Math.min(MAX_EDGE, Math.max(source.getWidth(), source.getHeight()));
        while (true) {
            var image = resize(source, edge);
            int width = image.getWidth(), height = image.getHeight(), count = stripCount(height);
            for (float quality : new float[]{.88f, .76f, .64f, .52f, .44f}) {
                byte[][] strips = new byte[count][];
                int total = 0;
                for (int i = 0; i < count && total <= SstvOfdm.MAX_IMAGE; i++) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    int top = i * height / count, bottom = (i + 1) * height / count;
                    strips[i] = jpeg(image.getSubimage(0, top, width, bottom - top), quality);
                    total += strips[i].length;
                }
                if (total <= SstvOfdm.MAX_IMAGE) return new Encoded(width, height, strips);
            }
            if (edge <= 32) throw new IOException("Could not fit digital image into the audio budget");
            edge = Math.max(32, edge * 4 / 5);
        }
    }

    static Result decode(SstvOfdm.Decoded frame) {
        byte[][] strips = frame.strips();
        int[] rows = new int[strips.length];
        if (frame.width() == 0) {
            var image = readStrip(strips[0]);
            if (image != null) rows[0] = image.height();
            return new Result(image, frame.endSamples(), rows, image != null);
        }
        var layout = new SstvOfdm.StripLayout(frame.width(), frame.height(), frame.endSamples());
        var image = new ProgressiveImage(layout);
        for (int i = 0; i < strips.length; i++) image.accept(i, readStrip(strips[i]));
        return image.result();
    }

    /** Updated by a single thread, with strips applied in wire order. */
    static final class ProgressiveImage {
        private final Pixels pixels;
        private final int[] endSamples, rows;
        private int processed, valid;

        ProgressiveImage(SstvOfdm.StripLayout layout) {
            int width = layout.width(), height = layout.height();
            pixels = new Pixels(width, height, new int[width * height]);
            endSamples = layout.endSamples();
            rows = new int[endSamples.length];
        }

        void accept(int index, Pixels strip) {
            processed++;
            int top = index * pixels.height() / rows.length;
            int bottom = (index + 1) * pixels.height() / rows.length;
            if (strip == null || strip.width() != pixels.width() || strip.height() != bottom - top) return;
            System.arraycopy(strip.argb(), 0, pixels.argb(), top * pixels.width(), strip.argb().length);
            rows[index] = bottom;
            valid++;
        }

        boolean finished() { return processed == rows.length; }
        Result result() { return new Result(pixels, endSamples, rows, valid == rows.length); }
    }

    static Pixels readStrip(byte[] bytes) {
        try {
            return read(bytes, MAX_EDGE);
        } catch (IOException e) {
            return null;
        }
    }

    private static BufferedImage resize(BufferedImage source, int edge) {
        double factor = (double) edge / Math.max(source.getWidth(), source.getHeight());
        int width = Math.max(1, (int) Math.round(source.getWidth() * factor));
        int height = Math.max(1, (int) Math.round(source.getHeight() * factor));
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.BLACK);
            graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private static byte[] jpeg(BufferedImage image, float quality) throws IOException {
        var output = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
        try (var stream = new MemoryCacheImageOutputStream(output)) {
            writer.setOutput(stream);
            var params = writer.getDefaultWriteParam();
            params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            params.setCompressionQuality(quality);
            writer.write(null, new IIOImage(image, null, null), params);
            stream.flush();
        } finally {
            writer.dispose();
        }
        return output.toByteArray();
    }

    private static Pixels read(byte[] bytes, int edge) throws IOException {
        if (bytes == null || bytes.length < 3 || (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216) return null;
        var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(stream, true, true);
            int width = reader.getWidth(0), height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > edge || height > edge) return null;
            var image = reader.read(0);
            return new Pixels(width, height, image.getRGB(0, 0, width, height, null, 0, width));
        } finally {
            reader.dispose();
        }
    }
}
