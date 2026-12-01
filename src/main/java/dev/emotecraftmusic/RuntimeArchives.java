package dev.emotecraftmusic;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipFile;

/** Extracts exactly one pinned regular file to a fixed, caller-owned staging path. */
final class RuntimeArchives {
    private static final int MAX_ENTRIES = 32768;
    private static final long MAX_TAR_BYTES = 512L * 1024 * 1024;

    static void extract(RuntimeCatalog.Asset asset, Path archive, Path binary, RuntimeFiles.Check check) throws IOException {
        check.check();
        try {
            switch (asset.format()) {
                case ZIP -> zip(asset, archive, binary, check);
                case TAR_GZ -> tar(asset, archive, binary, check);
            }
        } catch (IOException failure) {
            check.check();
            throw new RuntimeFiles.Failure("archive_entry");
        }
    }

    private static void zip(RuntimeCatalog.Asset asset, Path archive, Path binary, RuntimeFiles.Check check) throws IOException {
        try (var zip = new ZipFile(archive.toFile())) {
            if (zip.size() > MAX_ENTRIES) throw malformed();
            var all = zip.entries();
            java.util.zip.ZipEntry selected = null;
            while (all.hasMoreElements()) {
                check.check();
                var entry = all.nextElement();
                if (!entry.getName().equals(asset.entry())) continue;
                if (selected != null || entry.isDirectory() || entry.getSize() != asset.binaryBytes()) throw malformed();
                selected = entry;
            }
            if (selected == null) throw malformed();
            // Treat the entry payload only as bytes, never materializing filesystem metadata or archive names.
            // Even a ZIP link-shaped payload cannot pass the independent pinned executable digest.
            try (InputStream input = zip.getInputStream(selected)) {
                copyExactly(input, binary, asset.binaryBytes(), check);
                if (input.read() != -1) throw malformed();
            }
        }
    }

    private static void tar(RuntimeCatalog.Asset asset, Path archive, Path binary, RuntimeFiles.Check check) throws IOException {
        try (var input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)), RuntimeFiles.CHUNK)) {
            long consumed = 0;
            boolean found = false;
            String gnuLongName = null;
            var header = new byte[512];
            byte[] scratch = new byte[RuntimeFiles.CHUNK];
            for (int entries = 0; entries <= MAX_ENTRIES; entries++) {
                check.check();
                if (consumed > MAX_TAR_BYTES - header.length || input.readNBytes(header, 0, header.length) != header.length) throw malformed();
                consumed += header.length;
                if (allZero(header, header.length)) {
                    if (!found || gnuLongName != null || input.readNBytes(header, 0, header.length) != header.length || !allZero(header, header.length)) throw malformed();
                    // Only the conventional final zero padding may follow the two tar terminator blocks.
                    int padding = 0, n;
                    while ((n = input.read(scratch)) != -1) {
                        check.check();
                        padding += n;
                        if (padding > 64 * 1024 || !allZero(scratch, n)) throw malformed();
                    }
                    return;
                }
                int sum = 0;
                for (int i = 0; i < header.length; i++) sum += i >= 148 && i < 156 ? 32 : header[i] & 0xff;
                if (sum != octal(header, 148, 8)) throw malformed();
                long size = octal(header, 124, 12);
                long padding = (512 - size % 512) % 512;
                if (size + padding > MAX_TAR_BYTES - consumed) throw malformed();
                int type = header[156];
                String name = text(header, 0, 100);
                String magic = text(header, 257, 6);
                // The reviewed Linux archives use GNU long names for npm files. Interpret the name only
                // for whitelist/duplicate checks, never as a filesystem path, and reject a selected file
                // with any extended naming metadata. PAX, sparse and long-link layouts are not pinned.
                if (type == 'L') {
                    if (gnuLongName != null || !magic.equals("ustar ") || !name.equals("././@LongLink")
                            || size < 2 || size > 4096) throw malformed();
                    int count = (int) size;
                    if (input.readNBytes(scratch, 0, count) != count || scratch[count - 1] != 0) throw malformed();
                    for (int i = 0; i < count - 1; i++) if (scratch[i] == 0) throw malformed();
                    gnuLongName = new String(scratch, 0, count - 1, StandardCharsets.UTF_8);
                    skip(input, padding, scratch, check);
                    consumed += size + padding;
                    continue;
                }
                if (type == 'x' || type == 'g' || type == 'K' || type == 'S') throw malformed();
                if (magic.equals("ustar")) {
                    String prefix = text(header, 345, 155);
                    if (!prefix.isEmpty()) name = prefix + '/' + name;
                }
                if (gnuLongName != null) {
                    if (gnuLongName.equals(asset.entry()) || name.equals(asset.entry())) throw malformed();
                    gnuLongName = null;
                }
                if (name.equals(asset.entry())) {
                    if (found || (type != 0 && type != '0') || size != asset.binaryBytes()) throw malformed();
                    copyExactly(input, binary, size, check);
                    found = true;
                    skip(input, padding, scratch, check);
                } else {
                    skip(input, size + padding, scratch, check);
                }
                consumed += size + padding;
            }
            throw malformed();
        }
    }

    private static String text(byte[] bytes, int start, int width) {
        int end = start;
        while (end < start + width && bytes[end] != 0) end++;
        return new String(bytes, start, end - start, StandardCharsets.US_ASCII);
    }

    private static long octal(byte[] bytes, int start, int width) throws IOException {
        int at = start, end = start + width;
        while (at < end && bytes[at] == ' ') at++;
        long value = 0;
        while (at < end && bytes[at] >= '0' && bytes[at] <= '7') value = value * 8 + bytes[at++] - '0';
        while (at < end) if (bytes[at] != 0 && bytes[at] != ' ') throw malformed(); else at++;
        return value;
    }

    private static boolean allZero(byte[] bytes, int count) {
        for (int i = 0; i < count; i++) if (bytes[i] != 0) return false;
        return true;
    }

    private static void skip(InputStream input, long bytes, byte[] scratch, RuntimeFiles.Check check) throws IOException {
        while (bytes > 0) {
            check.check();
            int count = input.read(scratch, 0, (int) Math.min(scratch.length, bytes));
            if (count < 0) throw malformed();
            bytes -= count;
        }
    }

    private static void copyExactly(InputStream input, Path path, long bytes, RuntimeFiles.Check check) throws IOException {
        try (var output = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[RuntimeFiles.CHUNK];
            while (bytes > 0) {
                check.check();
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, bytes));
                if (count < 0) throw malformed();
                output.write(buffer, 0, count);
                bytes -= count;
            }
        }
    }

    private static IOException malformed() { return new IOException("Invalid archive layout"); }

    private RuntimeArchives() {}
}
