package dev.emotecraftmusic;

import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Exercises the file-preview boundary without starting a Minecraft client. */
public final class FilePreviewSmoke {
    private static final FilePreview.Executable NO_MEDIA = () -> { throw new IOException("Runtime absent"); };
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("emusic-preview-smoke-");
        try {
            text(directory);
            images(directory);
            pdf(directory);
            documents(directory);
            archives(directory);
            failures(directory);
            if (args.length > 0) media(directory, args[0]);
            System.out.println("File preview smoke passed (" + checks + " checks, media "
                    + (args.length > 0 ? "verified" : "skipped") + ")");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void text(Path directory) throws Exception {
        Path path = directory.resolve("source.java");
        Files.writeString(path, "你好\tpreview\r\nnext");
        var result = read(path);
        check(result.text().equals("你好    preview\nnext"), "UTF-8 and whitespace");
        check(result.note().equals("preview_text"), "Text caption");
        for (var charset : new Charset[]{StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE}) {
            byte[] value = "中文 text".getBytes(charset);
            byte[] bom = new byte[value.length + 2];
            bom[0] = (byte) (charset == StandardCharsets.UTF_16LE ? 0xff : 0xfe);
            bom[1] = (byte) (charset == StandardCharsets.UTF_16LE ? 0xfe : 0xff);
            System.arraycopy(value, 0, bom, 2, value.length);
            Files.write(path, bom);
            check(read(path).text().equals("中文 text"), "UTF-16 BOM " + charset);
        }
        Files.write(path, "中文 GB18030".getBytes(Charset.forName("GB18030")));
        check(read(path).text().equals("中文 GB18030"), "GB18030 fallback");
        Files.write(path, ("\ufeffBOM").getBytes(StandardCharsets.UTF_8));
        check(read(path).text().equals("BOM"), "UTF-8 BOM");
        Path extensionless = directory.resolve("LICENSE");
        Files.writeString(extensionless, "plain content");
        check(read(extensionless).text().equals("plain content"), "Extensionless text");
        Files.writeString(path, "a".repeat(65_535) + "中文");
        result = read(path);
        check(result.truncated() && result.text().equals("a".repeat(65_535)), "Partial UTF-8 at size limit");
        Files.write(path, new byte[]{0, 1, 2, 3});
        check(read(path).note().equals("history_binary"), "Binary rejection");
        Files.write(path, new byte[0]);
        check(read(path).note().equals("preview_empty"), "Empty file");
    }

    private static void images(Path directory) throws Exception {
        var image = new BufferedImage(1600, 800, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xff32b75c);
        for (String extension : new String[]{"png", "jpg", "gif", "bmp", "tif"}) {
            Path path = directory.resolve("picture." + extension);
            check(ImageIO.write(image, extension, path.toFile()), "Image fixture " + extension);
            var result = read(path);
            check(result.image() != null && result.image().getWidth() <= 768
                    && result.image().getHeight() <= 768, "Bounded " + extension);
            check(Math.abs((double) result.image().getWidth() / result.image().getHeight() - 2) < .02,
                    "Image aspect ratio " + extension);
        }
    }

    private static void pdf(Path directory) throws Exception {
        Path path = directory.resolve("document.pdf");
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(path.toFile());
        }
        var result = read(path);
        check(result.image() != null && result.note().equals("preview_pdf"), "PDF first page");
        check(result.arguments().equals(java.util.List.of(2)), "PDF page count");
        check(Math.max(result.image().getWidth(), result.image().getHeight()) <= 768, "PDF dimensions");
        path = directory.resolve("encrypted.pdf");
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.protect(new StandardProtectionPolicy("owner", "reader", new AccessPermission()));
            document.save(path.toFile());
        }
        check(read(path).note().equals("preview_password"), "Encrypted PDF");
    }

    private static void documents(Path directory) throws Exception {
        Path path = directory.resolve("document.docx");
        zip(path, Map.of("word/document.xml", "<w:document xmlns:w='urn:word'><w:p>\n<w:r><w:t>Hello</w:t>"
                + "<w:tab/><w:t>世界</w:t></w:r></w:p></w:document>"));
        check(read(path).text().equals("Hello    世界\n"), "DOCX text and formatting whitespace");
        path = directory.resolve("slides.pptx");
        var slides = new LinkedHashMap<String, String>();
        slides.put("ppt/slides/slide10.xml", "<p><t>tenth</t></p>");
        slides.put("ppt/slides/slide2.xml", "<p><t>second</t></p>");
        zip(path, slides);
        var result = read(path);
        check(result.text().indexOf("second") < result.text().indexOf("tenth"), "Numeric slide ordering");
        path = directory.resolve("sheet.xlsx");
        var sheets = new LinkedHashMap<String, String>();
        sheets.put("xl/sharedStrings.xml", "<sst><si><r><t>Shared</t></r><r><t> text</t></r></si></sst>");
        sheets.put("xl/worksheets/sheet10.xml", "<sheet><row><c><v>99</v></c></row></sheet>");
        sheets.put("xl/worksheets/sheet2.xml", "<sheet><row><c t='s'><v>0</v></c>"
                + "<c t='inlineStr'><is><t>Inline</t></is></c><c><v>42</v></c></row></sheet>");
        zip(path, sheets);
        result = read(path);
        check(result.text().contains("Shared text    Inline    42"), "XLSX cell values");
        check(result.text().indexOf("sheet2.xml") < result.text().indexOf("sheet10.xml"), "Numeric sheet ordering");
        for (String extension : new String[]{"odt", "ods", "odp"}) {
            path = directory.resolve("open-document." + extension);
            zip(path, Map.of("content.xml", "<doc xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0'>"
                    + "<text:p>Before <text:span>nested</text:span> after</text:p></doc>"));
            check(read(path).text().equals("Before nested after\n"), "ODF nested text " + extension);
        }
        path = directory.resolve("missing.docx");
        zip(path, Map.of("other.xml", "<empty/>"));
        expectIOException(path, "Missing document part");
        path = directory.resolve("entity.docx");
        zip(path, Map.of("word/document.xml", "<!DOCTYPE doc [<!ENTITY xxe SYSTEM 'file:///unavailable'>]>"
                + "<doc><t>&xxe;</t></doc>"));
        expectIOException(path, "DTD and entity rejection");
        path = directory.resolve("large.docx");
        zip(path, Map.of("word/document.xml", "<doc><t>" + "a".repeat(1_048_576) + "</t></doc>"));
        check(read(path).note().equals("preview_limit"), "XML size budget");
    }

    private static void archives(Path directory) throws Exception {
        for (String extension : new String[]{"zip", "jar"}) {
            Path path = directory.resolve("archive." + extension);
            zip(path, Map.of("folder/readme.txt", "content", "../unextracted.txt", "data"));
            var result = read(path);
            check(result.note().equals("preview_archive") && result.text().contains("folder/readme.txt"),
                    "Archive listing " + extension);
            check(!Files.exists(directory.resolve("unextracted.txt")), "Archive entries remain unextracted");
        }
        Path path = directory.resolve("archive.7z");
        try (var output = new SevenZOutputFile(path.toFile())) {
            var entry = new org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry();
            entry.setName("seven.txt");
            output.putArchiveEntry(entry);
            output.write("seven".getBytes(StandardCharsets.UTF_8));
            output.closeArchiveEntry();
        }
        check(read(path).text().contains("seven.txt"), "7z listing");
        path = directory.resolve("many.zip");
        var entries = new LinkedHashMap<String, String>();
        for (int i = 0; i < 201; i++) entries.put("entry-" + i, "");
        zip(path, entries);
        var result = read(path);
        check(result.truncated() && result.text().lines().count() == 200, "Archive entry limit");
    }

    private static void failures(Path directory) throws Exception {
        Path path = directory.resolve("audio.mp3");
        Files.write(path, new byte[]{1, 2, 3});
        check(read(path).note().equals("preview_runtime"), "Missing media runtime");
        expectIOException(directory.resolve("absent.txt"), "Missing file");
        path = directory.resolve("broken.pdf");
        Files.writeString(path, "invalid pdf");
        expectIOException(path, "Malformed PDF");
        Thread.currentThread().interrupt();
        try {
            read(path);
            throw new AssertionError("Interrupted work continued");
        } catch (InterruptedException expected) {
            checks++;
        } finally { Thread.interrupted(); }
    }

    private static void media(Path directory, String executable) throws Exception {
        Path audio = directory.resolve("tone.wav");
        byte[] samples = new byte[16_000 * 2];
        for (int i = 0; i < samples.length / 2; i++) {
            short value = (short) (Math.sin(i * 2 * Math.PI * 440 / 16_000) * 12_000);
            samples[i * 2] = (byte) value;
            samples[i * 2 + 1] = (byte) (value >> 8);
        }
        var format = new AudioFormat(16_000, 16, 1, true, false);
        try (var stream = new AudioInputStream(new ByteArrayInputStream(samples), format, samples.length / 2)) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, audio.toFile());
        }
        var result = FilePreview.read(audio, () -> executable);
        check(result.note().equals("preview_waveform") && result.image() != null, "Real WAV waveform");
        check(result.image().getWidth() == 768 && result.image().getHeight() == 192, "Waveform dimensions");
        Path mp3 = directory.resolve("tone.mp3");
        ffmpeg(executable, "-i", audio.toString(), mp3.toString());
        check(FilePreview.read(mp3, () -> executable).image() != null, "Real MP3 waveform");
        Path video = directory.resolve("clip.mp4");
        ffmpeg(executable, "-f", "lavfi", "-i", "color=c=red:s=128x64:d=0.2", "-c:v", "mpeg4", video.toString());
        result = FilePreview.read(video, () -> executable);
        check(result.note().equals("preview_video") && result.image() != null, "Real MP4 frame");
        check(result.image().getWidth() == result.image().getHeight() * 2, "Video aspect ratio");
        Path webp = directory.resolve("picture.webp");
        ffmpeg(executable, "-i", directory.resolve("picture.png").toString(), "-frames:v", "1", webp.toString());
        check(FilePreview.read(webp, () -> executable).image() != null, "Real WebP image");
        Path broken = directory.resolve("broken.mp4");
        Files.writeString(broken, "invalid media");
        try {
            FilePreview.read(broken, () -> executable);
            throw new AssertionError("Invalid media was accepted");
        } catch (IOException expected) { checks++; }
    }

    private static void ffmpeg(String executable, String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(executable);
        command.addAll(java.util.List.of("-nostdin", "-hide_banner", "-loglevel", "error", "-y"));
        command.addAll(java.util.List.of(arguments));
        var process = new ProcessBuilder(command).inheritIO().start();
        try {
            check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0, "Media fixture generation");
        } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
    }

    private static void zip(Path path, Map<String, String> entries) throws IOException {
        try (var output = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
    }

    private static FilePreview.Result read(Path path) throws IOException, InterruptedException {
        return FilePreview.read(path, NO_MEDIA);
    }

    private static void expectIOException(Path path, String message) throws InterruptedException {
        try {
            read(path);
            throw new AssertionError(message);
        } catch (IOException expected) { checks++; }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
