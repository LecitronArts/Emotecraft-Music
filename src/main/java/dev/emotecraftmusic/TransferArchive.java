package dev.emotecraftmusic;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.tukaani.xz.LZMA2Options;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.List;
import java.util.function.IntConsumer;

/** Single-entry 7z transport with bounded decoding and cancellation between writes. */
final class TransferArchive {
    private TransferArchive() {}

    static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("file transfer cancelled");
    }

    static byte[] compress(String name, byte[] bytes, IntConsumer progress) throws IOException {
        checkCancelled();
        var temporary = Files.createTempFile("emusic-compress-", ".7z");
        try {
            try (var output = new SevenZOutputFile(temporary.toFile())) {
                var options = new LZMA2Options(1);
                options.setDictSize(1024 * 1024);
                output.setContentMethods(List.of(new SevenZMethodConfiguration(SevenZMethod.LZMA2, options)));
                var entry = new SevenZArchiveEntry();
                entry.setName(name);
                entry.setSize(bytes.length);
                output.putArchiveEntry(entry);
                for (int offset = 0; offset < bytes.length; offset += 65536) {
                    checkCancelled();
                    int count = Math.min(65536, bytes.length - offset);
                    output.write(bytes, offset, count);
                    progress.accept((int) ((offset + (long) count) * 100 / bytes.length));
                }
                output.closeArchiveEntry();
            }
            checkCancelled();
            // The compressed envelope has one extra format byte.
            if (Files.size(temporary) + 1 >= bytes.length) return null;
            return Files.readAllBytes(temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static byte[] restore(String name, int size, byte[] archive) throws IOException {
        try (var channel = new SeekableInMemoryByteChannel(archive);
             var input = SevenZFile.builder().setSeekableByteChannel(channel)
                     .setMaxMemoryLimitKiB(64 * 1024).get()) {
            var entry = input.getNextEntry();
            if (entry == null || entry.isDirectory() || entry.isAntiItem()
                    || !name.equals(entry.getName()) || entry.getSize() != size) {
                throw new IOException("invalid compressed file entry");
            }
            byte[] bytes = new byte[size];
            int offset = 0;
            while (offset < size) {
                checkCancelled();
                int read = input.read(bytes, offset, Math.min(65536, size - offset));
                if (read <= 0) throw new IOException("truncated compressed file");
                offset += read;
            }
            if (input.read() != -1 || input.getNextEntry() != null) {
                throw new IOException("unexpected compressed file content");
            }
            return bytes;
        }
    }
}
