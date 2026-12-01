package dev.emotecraftmusic;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Pattern;

/** Lazily verifies and extracts a pinned executable from the mod JAR. */
final class BundledExecutable {
    private final String tool;
    private final Pattern filenames;
    private final Path cache;
    private Path verified;

    BundledExecutable(Path cache, String tool, String filenamePattern) {
        this.cache = cache.toAbsolutePath();
        this.tool = tool;
        this.filenames = Pattern.compile(filenamePattern);
    }

    synchronized String executable() throws IOException {
        if (verified != null && Files.isRegularFile(verified, LinkOption.NOFOLLOW_LINKS)) return verified.toString();
        var properties = new Properties();
        try (var input = resource("runtime.properties")) {
            properties.load(input);
        }
        String name = properties.getProperty(tool + ".name", "");
        String digest = properties.getProperty(tool + ".sha256", "");
        if (!filenames.matcher(name).matches() || !digest.matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid bundled " + tool + " metadata.");
        }
        long size;
        try {
            size = Long.parseLong(properties.getProperty(tool + ".bytes", ""));
            if (size <= 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new IOException("Invalid bundled " + tool + " size.", e);
        }
        Path executable = cache.resolve(name);
        if (!valid(executable, size, digest)) {
            Files.createDirectories(cache);
            Path staging = Files.createTempFile(cache, tool + "-", ".tmp");
            try {
                try (var input = resource(name)) {
                    Files.copy(input, staging, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!valid(staging, size, digest)) throw new IOException("Bundled " + tool + " checksum mismatch.");
                try {
                    Files.move(staging, executable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    // Another instance may have published and started using the same executable.
                    if (!valid(executable, size, digest)) throw e;
                }
            } finally {
                Files.deleteIfExists(staging);
            }
        }
        verified = executable;
        return executable.toString();
    }

    static boolean windowsX64() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        return os.startsWith("windows") && ("amd64".equalsIgnoreCase(arch) || "x86_64".equalsIgnoreCase(arch));
    }

    private InputStream resource(String name) throws IOException {
        var input = BundledExecutable.class.getResourceAsStream("/emotecraftmusic/runtime/" + tool + "/" + name);
        if (input == null) throw new FileNotFoundException("Missing bundled " + tool + " resource: " + name);
        return input;
    }

    private static boolean valid(Path candidate, long size, String expected) throws IOException {
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) || Files.size(candidate) != size) return false;
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        try (var source = Files.newInputStream(candidate)) {
            byte[] buffer = new byte[65536];
            for (int count; (count = source.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return expected.equals(HexFormat.of().formatHex(digest.digest()));
    }
}
