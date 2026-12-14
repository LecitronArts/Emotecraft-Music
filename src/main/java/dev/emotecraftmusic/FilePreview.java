package dev.emotecraftmusic;

import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Bounded, background-only file inspection. Results own no native or GPU resources. */
final class FilePreview {
    private static final int TEXT_LIMIT = 65_536;
    private static final int XML_LIMIT = 1_048_576;
    private static final int ENTRY_LIMIT = 200;
    private static final int IMAGE_EDGE = 768;
    private static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "gif", "bmp", "tif", "tiff",
            "webp", "avif", "heic", "heif", "ico");
    private static final Set<String> AUDIO = Set.of("mp3", "wav", "flac", "ogg", "opus", "m4a", "aac", "wma", "aiff");
    private static final Set<String> VIDEO = Set.of("mp4", "mkv", "webm", "avi", "mov", "m4v", "mpeg", "mpg", "wmv", "flv", "ts");
    private static final Set<String> OFFICE = Set.of("docx", "xlsx", "pptx", "odt", "ods", "odp");

    record Result(String text, BufferedImage image, String note, List<Object> arguments, boolean truncated) {
        static Result notice(String key) { return new Result("", null, key, List.of(), false); }
        static Result text(String text, String key, boolean truncated) {
            return new Result(text, null, text.isBlank() ? "preview_empty" : key, List.of(), truncated);
        }
        static Result image(BufferedImage image, String key, Object... arguments) {
            return new Result("", image, key, List.of(arguments), false);
        }
    }

    @FunctionalInterface interface Executable { String get() throws IOException; }

    static Result read(Path path, Executable ffmpeg) throws IOException, InterruptedException {
        interrupted();
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        String extension = name.substring(name.lastIndexOf('.') + 1);
        try {
            if (IMAGES.contains(extension)) {
                BufferedImage image = image(path);
                return image == null ? media(path, ffmpeg, "preview_image", false)
                        : Result.image(image, "preview_image");
            }
            if (extension.equals("pdf")) return pdf(path);
            if (OFFICE.contains(extension)) return office(path, extension);
            if (Set.of("zip", "jar", "7z").contains(extension)) return archive(path, extension);
            if (AUDIO.contains(extension)) return media(path, ffmpeg, "preview_waveform", true);
            if (VIDEO.contains(extension)) return media(path, ffmpeg, "preview_video", false);
            // Extensionless files and source/configuration formats are recognized by their contents.
            return text(path);
        } catch (InvalidPasswordException e) {
            return Result.notice("preview_password");
        } catch (LimitExceeded e) {
            return Result.notice("preview_limit");
        }
    }

    private static Result text(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(TEXT_LIMIT + 4); }
        boolean truncated = bytes.length > TEXT_LIMIT;
        int length = Math.min(bytes.length, TEXT_LIMIT);
        Charset charset = StandardCharsets.UTF_8;
        int offset = 0;
        if (length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf) offset = 3;
        else if (length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe) {
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        } else if (length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) {
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        }
        String value;
        try { value = decode(bytes, offset, length, charset, truncated); }
        catch (CharacterCodingException e) {
            if (offset != 0) return Result.notice("history_binary");
            try { value = decode(bytes, 0, length, Charset.forName("GB18030"), truncated); }
            catch (CharacterCodingException failure) { return Result.notice("history_binary"); }
        }
        if (value.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            return Result.notice("history_binary");
        }
        value = value.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ");
        return Result.text(value, "preview_text", truncated);
    }

    private static String decode(byte[] bytes, int offset, int length, Charset charset, boolean truncated)
            throws CharacterCodingException {
        var decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        var output = CharBuffer.allocate(TEXT_LIMIT + 4);
        var result = decoder.decode(ByteBuffer.wrap(bytes, offset, length - offset), output, !truncated);
        if (result.isError()) result.throwException();
        return output.flip().toString();
    }

    private static BufferedImage image(Path path) throws IOException {
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
            if (input == null) throw new IOException("Image input unavailable");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > 40_000_000) throw new LimitExceeded();
                var parameters = reader.getDefaultReadParam();
                int sample = Math.max(1, (Math.max(width, height) + IMAGE_EDGE - 1) / IMAGE_EDGE);
                parameters.setSourceSubsampling(sample, sample, 0, 0);
                BufferedImage decoded = reader.read(0, parameters);
                if (decoded == null) throw new IOException("Image decode failed");
                return fitImage(decoded);
            } finally { reader.dispose(); }
        }
    }

    private static BufferedImage fitImage(BufferedImage source) {
        double scale = Math.min(1, (double) IMAGE_EDGE / Math.max(source.getWidth(), source.getHeight()));
        if (scale == 1) return source;
        var result = new BufferedImage(Math.max(1, (int) (source.getWidth() * scale)),
                Math.max(1, (int) (source.getHeight() * scale)), BufferedImage.TYPE_INT_ARGB);
        var graphics = result.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, result.getWidth(), result.getHeight(), null);
        } finally { graphics.dispose(); }
        return result;
    }

    private static Result pdf(Path path) throws IOException, InterruptedException {
        try (var document = Loader.loadPDF(path.toFile())) {
            if (document.getNumberOfPages() == 0) return Result.notice("preview_empty");
            var page = document.getPage(0);
            var box = page.getCropBox();
            float edge = Math.max(box.getWidth(), box.getHeight());
            if (!Float.isFinite(edge) || edge <= 0) throw new IOException("Invalid PDF page size");
            interrupted();
            var renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(true);
            return Result.image(fitImage(renderer.renderImage(0, Math.min(1, IMAGE_EDGE / edge))),
                    "preview_pdf", document.getNumberOfPages());
        }
    }

    private static Result archive(Path path, String extension) throws IOException, InterruptedException {
        var text = new Text();
        int count = 0;
        boolean more = false;
        if (extension.equals("7z")) {
            try (var archive = SevenZFile.builder().setFile(path.toFile()).setMaxMemoryLimitKiB(65_536).get()) {
                for (var entry : archive.getEntries()) {
                    interrupted();
                    if (count++ == ENTRY_LIMIT) { more = true; break; }
                    text.add(entry.getName() + (entry.isDirectory() ? "/" : "  (" + entry.getSize() + " B)") + "\n");
                }
            }
        } else {
            try (var archive = new ZipFile(path.toFile())) {
                var entries = archive.entries();
                while (entries.hasMoreElements()) {
                    interrupted();
                    if (count++ == ENTRY_LIMIT) { more = true; break; }
                    var entry = entries.nextElement();
                    text.add(entry.getName() + (entry.isDirectory() ? "" : "  (" + entry.getSize() + " B)") + "\n");
                }
            }
        }
        return Result.text(text.value.toString(), "preview_archive", more || text.truncated);
    }

    private static Result office(Path path, String extension) throws IOException, InterruptedException {
        var text = new Text();
        var budget = new XmlBudget();
        try (var zip = new ZipFile(path.toFile())) {
            if (extension.equals("xlsx")) spreadsheet(zip, text, budget);
            else if (extension.equals("docx")) xml(zip, "word/document.xml", text, budget, false, null);
            else if (extension.equals("pptx")) {
                var slides = zip.stream().filter(e -> e.getName().matches("ppt/slides/slide[0-9]+\\.xml"))
                        .sorted(Comparator.comparingInt(e -> slideNumber(e.getName()))).limit(ENTRY_LIMIT + 1).toList();
                if (slides.size() > ENTRY_LIMIT) throw new LimitExceeded();
                if (slides.isEmpty()) throw new IOException("No slides");
                for (var slide : slides) {
                    interrupted();
                    xml(zip, slide.getName(), text, budget, false, null);
                    text.add("\n\n");
                    if (text.truncated) break;
                }
            } else xml(zip, "content.xml", text, budget, false, null);
        }
        return Result.text(text.value.toString(), "preview_document", text.truncated);
    }

    private static int slideNumber(String name) {
        try { return Integer.parseInt(name.substring(16, name.length() - 4)); }
        catch (NumberFormatException e) { return Integer.MAX_VALUE; }
    }

    private static void spreadsheet(ZipFile zip, Text text, XmlBudget budget)
            throws IOException, InterruptedException {
        var strings = new ArrayList<String>();
        if (zip.getEntry("xl/sharedStrings.xml") != null) {
            xml(zip, "xl/sharedStrings.xml", new Text(), budget, true, strings);
        }
        var sheets = zip.stream().filter(e -> e.getName().matches("xl/worksheets/sheet[0-9]+\\.xml"))
                .sorted(Comparator.comparingInt(e -> sheetNumber(e.getName()))).limit(ENTRY_LIMIT + 1).toList();
        if (sheets.isEmpty()) throw new IOException("No worksheets");
        if (sheets.size() > ENTRY_LIMIT) throw new LimitExceeded();
        for (var sheet : sheets) {
            interrupted();
            text.add(sheet.getName().substring("xl/worksheets/".length()) + "\n");
            xml(zip, sheet.getName(), text, budget, false, strings);
            text.add("\n\n");
            if (text.truncated) break;
        }
    }

    private static int sheetNumber(String name) {
        try { return Integer.parseInt(name.substring(19, name.length() - 4)); }
        catch (NumberFormatException e) { return Integer.MAX_VALUE; }
    }

    private static void xml(ZipFile zip, String name, Text text, XmlBudget budget,
                            boolean shared, List<String> strings) throws IOException, InterruptedException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new IOException("Missing document part");
        byte[] bytes;
        try (var input = zip.getInputStream(entry)) { bytes = input.readNBytes(XML_LIMIT + 1); }
        budget.bytes += bytes.length;
        if (bytes.length > XML_LIMIT || budget.bytes > XML_LIMIT * 4) throw new LimitExceeded();
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
        factory.setXMLResolver((publicId, systemId, base, namespace) -> { throw new XMLStreamException("External entity"); });
        try {
            var reader = factory.createXMLStreamReader(new java.io.ByteArrayInputStream(bytes));
            try {
                int depth = 0;
                int captureDepth = 0;
                String cellType = "";
                var value = new StringBuilder();
                var sharedValue = new StringBuilder();
                while (reader.hasNext() && !text.truncated) {
                    interrupted();
                    int event = reader.next();
                    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                        throw new XMLStreamException("Document entities are unsupported");
                    }
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        depth++;
                        String tag = reader.getLocalName();
                        if (tag.equals("c")) {
                            cellType = reader.getAttributeValue(null, "t");
                            value.setLength(0);
                        }
                        if (tag.equals("si")) sharedValue.setLength(0);
                        boolean odfParagraph = "urn:oasis:names:tc:opendocument:xmlns:text:1.0"
                                .equals(reader.getNamespaceURI()) && (tag.equals("p") || tag.equals("h"));
                        if (captureDepth == 0 && (tag.equals("t") || tag.equals("v") || odfParagraph)) {
                            captureDepth = depth;
                        }
                        if (tag.equals("tab")) text.add("    ");
                        if (tag.equals("br") || tag.equals("line-break")) text.add("\n");
                    } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                        if (captureDepth > 0) {
                            if (shared) sharedValue.append(reader.getText());
                            else if (strings != null) value.append(reader.getText());
                            else text.add(reader.getText());
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        String tag = reader.getLocalName();
                        if (captureDepth == depth) captureDepth = 0;
                        depth--;
                        if (shared && tag.equals("si")) strings.add(sharedValue.toString());
                        if (!shared && strings != null && tag.equals("c")) {
                            String cell = value.toString();
                            if ("s".equals(cellType)) {
                                try { cell = strings.get(Integer.parseInt(cell)); }
                                catch (IndexOutOfBoundsException | NumberFormatException e) { cell = "?"; }
                            }
                            text.add(cell + "    ");
                        }
                        if (tag.equals("p") || tag.equals("h") || tag.equals("row") || tag.equals("table-row")) {
                            text.add("\n");
                        }
                        if (tag.equals("table-cell")) text.add("    ");
                    }
                }
            } finally { reader.close(); }
        } catch (XMLStreamException e) { throw new IOException("Cannot read document XML", e); }
    }

    private static Result media(Path path, Executable ffmpeg, String note, boolean audio)
            throws IOException, InterruptedException {
        String executable;
        try { executable = ffmpeg.get(); }
        catch (IOException e) { return Result.notice("preview_runtime"); }
        Path output = Files.createTempFile("emusic-preview-", ".png");
        Process process = null;
        try {
            var command = new ArrayList<>(List.of(executable, "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-y", "-threads", "1", "-filter_threads", "1", "-protocol_whitelist", "file,pipe"));
            if (audio) command.addAll(List.of("-t", "15"));
            command.addAll(List.of("-i", path.toAbsolutePath().toString()));
            if (audio) command.addAll(List.of("-filter_complex", "[0:a:0]showwavespic=s=768x192:colors=0x7eafe8[wave]",
                    "-map", "[wave]"));
            else command.addAll(List.of("-map", "0:v:0", "-an", "-vf",
                    "scale=768:768:force_original_aspect_ratio=decrease"));
            command.addAll(List.of("-frames:v", "1", "-update", "1", output.toString()));
            process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new IOException("Preview decoder timed out");
            interrupted();
            if (process.exitValue() != 0 || Files.size(output) == 0) throw new IOException("Preview decoder failed");
            BufferedImage image = image(output);
            if (image == null) throw new IOException("Preview decoder produced no image");
            return Result.image(image, note);
        } finally {
            try {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                    boolean interrupted = false;
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (process.isAlive() && System.nanoTime() < deadline) {
                        try { process.waitFor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
                        catch (InterruptedException e) { interrupted = true; }
                    }
                    if (interrupted) Thread.currentThread().interrupt();
                }
            } finally { Files.deleteIfExists(output); }
        }
    }

    private static void interrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static final class XmlBudget { int bytes; }
    private static final class LimitExceeded extends IOException {}
    private static final class Text {
        final StringBuilder value = new StringBuilder();
        boolean truncated;
        void add(String text) {
            int remaining = TEXT_LIMIT - value.length();
            value.append(text, 0, Math.min(text.length(), remaining));
            truncated |= text.length() > remaining;
            if (truncated && !value.isEmpty() && Character.isHighSurrogate(value.charAt(value.length() - 1))) {
                value.setLength(value.length() - 1);
            }
        }
    }
}
