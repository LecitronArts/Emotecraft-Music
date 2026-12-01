package dev.emotecraftmusic;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

/** Filesystem, HTTP and process boundary for runtime setup. */
class RuntimeFiles {
    static final int CHUNK = 64 * 1024;
    private static final int MAX_CANDIDATES = 12;
    private static final int MAX_SEARCH_DIRECTORIES = 80;
    private static final LinkOption NO_FOLLOW = LinkOption.NOFOLLOW_LINKS;
    private final String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));

    @FunctionalInterface interface Check { void check() throws IOException; }
    static final Check INTERRUPTIBLE = () -> {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Interrupted");
    };
    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        Failure(String detail) { super(detail); }
    }

    static String platform(String os, String arch) {
        String system = os.toLowerCase(Locale.ROOT);
        String cpu = switch (arch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64", "x64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> null;
        };
        if (cpu == null) return null;
        if (system.startsWith("windows")) return "win-" + cpu;
        if (system.equals("linux")) return "linux-" + cpu;
        if (system.equals("mac os x") || system.equals("darwin")) return "darwin-" + cpu;
        return null;
    }

    String platform() { return platform; }
    RuntimeCatalog.Asset asset(RuntimeSetup.Tool tool) { return RuntimeCatalog.asset(tool, platform()); }

    List<Path> candidates(RuntimeSetup.Tool tool) throws IOException {
        if (platform() == null) return List.of();
        String name = RuntimeCatalog.filename(tool, platform());
        Path cwd = Path.of("").toRealPath();
        var dirs = new LinkedHashSet<Path>();
        if (platform().startsWith("win-")) {
            if (tool == RuntimeSetup.Tool.NODE) {
                addDirectory(dirs, System.getenv("ProgramFiles"), "nodejs");
                addDirectory(dirs, System.getenv("ProgramW6432"), "nodejs");
            }
            addDirectory(dirs, System.getenv("LOCALAPPDATA"), "Microsoft", "WinGet", "Links");
        } else {
            if (platform().startsWith("darwin-")) addDirectory(dirs, "/opt/homebrew/bin");
            addDirectory(dirs, "/usr/local/bin");
            addDirectory(dirs, "/usr/bin");
            addDirectory(dirs, "/bin");
        }
        String path = System.getenv("PATH");
        if (path != null) for (String part : path.split(Pattern.quote(java.io.File.pathSeparator), -1)) addDirectory(dirs, part);
        var result = new LinkedHashSet<Path>();
        int searched = 0;
        for (Path dir : dirs) {
            if (searched++ == MAX_SEARCH_DIRECTORIES) break;
            try {
                Path realDir = dir.toRealPath();
                if (realDir.equals(cwd) || (cwd.getParent() != null && realDir.startsWith(cwd))) continue;
                Path real = realDir.resolve(name).toRealPath();
                if (!real.getParent().equals(cwd) && (cwd.getParent() == null || !real.startsWith(cwd))
                        && Files.isRegularFile(real, NO_FOLLOW) && Files.isExecutable(real)) result.add(real);
                if (result.size() >= MAX_CANDIDATES) break;
            } catch (IOException ignored) { }
        }
        return new ArrayList<>(result);
    }

    private static void addDirectory(LinkedHashSet<Path> paths, String value, String... suffix) {
        if (value == null || value.isBlank()) return;
        try {
            if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
                value = value.substring(1, value.length() - 1);
            }
            Path dir = Path.of(value);
            if (!dir.isAbsolute() || dir.getRoot().toString().startsWith("\\\\")) return; // No implicit cwd or Windows UNC search.
            for (String part : suffix) dir = dir.resolve(part);
            paths.add(dir.normalize());
        } catch (IllegalArgumentException ignored) { }
    }

    Path managed(Path root, RuntimeCatalog.Asset asset, boolean create) throws IOException {
        if (!Files.exists(root, NO_FOLLOW) && create) Files.createDirectories(root);
        if (!Files.exists(root, NO_FOLLOW)) return null;
        if (!Files.isDirectory(root, NO_FOLLOW)) throw new Failure("unsafe_runtime_directory");
        Path dir = root.toRealPath();
        for (String component : List.of(asset.tool().name().toLowerCase(Locale.ROOT), asset.version(), asset.platform())) {
            dir = dir.resolve(component);
            if (create && !Files.exists(dir, NO_FOLLOW)) {
                try { Files.createDirectory(dir); }
                catch (java.nio.file.FileAlreadyExistsException ignored) { /* Recheck another instance's result. */ }
            }
            if (!Files.exists(dir, NO_FOLLOW)) return null;
            if (!Files.isDirectory(dir, NO_FOLLOW) || !dir.toRealPath().equals(dir)) throw new Failure("unsafe_runtime_directory");
        }
        return dir.resolve(RuntimeCatalog.filename(asset.tool(), asset.platform()));
    }

    void download(RuntimeCatalog.Asset asset, URI source, Path target, Check check, LongConsumer progress) throws IOException {
        RuntimeDownload.fetch(source, asset.archiveBytes(), target, check, progress);
    }

    boolean matches(Path file, long bytes, String hash, Check check) throws IOException {
        if (!Files.isRegularFile(file, NO_FOLLOW) || Files.size(file) != bytes) return false;
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        try (InputStream input = Files.newInputStream(file, NO_FOLLOW)) {
            byte[] buffer = new byte[CHUNK];
            long count = 0;
            int n;
            while (true) {
                check.check();
                if ((n = input.read(buffer)) == -1) break;
                count += n;
                if (count > bytes) return false;
                digest.update(buffer, 0, n);
            }
            return count == bytes && HexFormat.of().formatHex(digest.digest()).equals(hash);
        }
    }

    void makeExecutable(Path path) throws IOException {
        if (!platform().startsWith("win-")) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    }

    void publish(Path binary, Path destination) throws IOException {
        // Do not fall back to a non-atomic copy/move on filesystems lacking atomic publication.
        Files.move(binary, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    boolean probe(RuntimeSetup.Tool tool, Path candidate, Check check) throws IOException {
        check.check();
        if (!Files.isExecutable(candidate) || !nativeBinary(candidate, platform())) return false;
        Path sandbox = Files.createTempDirectory("emotecraft-runtime-probe-");
        Path sample = sandbox.resolve("sample.wav");
        try {
            if (tool == RuntimeSetup.Tool.NODE) {
                String system = platform().substring(0, platform().lastIndexOf('-'));
                if (system.equals("win")) system = "win32";
                String arch = platform().substring(platform().lastIndexOf('-') + 1);
                String test = "const [major, minor] = process.versions.node.split('.').map(Number);"
                        + "process.exit((major > 22 || (major === 22 && minor >= 13)) && process.permission"
                        + " && process.permission.has('fs.read', process.argv[1])"
                        + " && !process.permission.has('fs.write', process.argv[1]) && !process.permission.has('child')"
                        + " && process.platform === '" + system + "' && process.arch === '" + arch + "' ? 0 : 1)";
                return run(candidate, sandbox, check, "--permission", "--allow-fs-read=" + sandbox,
                        "--max-old-space-size=64", "-e", test, sandbox.toString());
            }
            // A real encode tests file input, the actual resampling options and libopus and pipe output.
            Files.write(sample, wav(), StandardOpenOption.CREATE_NEW);
            return run(candidate, sandbox, check, "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe",
                    "-format_whitelist", "wav", "-i", sample.toString(), "-af",
                    "aresample=48000:ochl=mono:osf=flt:filter_size=96",
                    "-c:a", "libopus", "-application", "audio", "-f", "opus", "pipe:1");
        } finally {
            clean(sample, sandbox);
        }
    }

    private boolean run(Path candidate, Path sandbox, Check check, String... arguments) throws IOException {
        var command = new ArrayList<String>();
        command.add(candidate.toString());
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).directory(sandbox.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.clear(); // No NODE_OPTIONS, NODE_PATH, preload injection variables or game credentials.
        if (platform().startsWith("win-")) {
            String systemRoot = System.getenv("SystemRoot");
            if (systemRoot != null) env.put("SystemRoot", systemRoot);
        }
        check.check();
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            long start = System.nanoTime();
            do {
                check.check();
                if (process.waitFor(50, TimeUnit.MILLISECONDS)) return process.exitValue() == 0;
            } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3));
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static byte[] wav() {
        int bytes = 1600;
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                .put(new byte[]{'R','I','F','F'}).putInt(36 + bytes)
                .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000)
                .putShort((short) 2).putShort((short) 16).put(new byte[]{'d','a','t','a'}).putInt(bytes).array();
    }

    static boolean nativeBinary(Path path, String platform) throws IOException {
        if (platform == null) return false;
        boolean arm = platform.endsWith("-arm64");
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, NO_FOLLOW)) {
            ByteBuffer h = read(channel, 0, 64);
            if (h == null) return false;
            if (platform.startsWith("linux-")) {
                return h.getInt(0) == 0x7f454c46 && h.get(4) == 2 && h.get(5) == 1
                        && h.order(ByteOrder.LITTLE_ENDIAN).getShort(18) == (arm ? 183 : 62);
            }
            if (platform.startsWith("win-")) {
                if (h.getShort(0) != 0x4d5a) return false;
                long offset = Integer.toUnsignedLong(h.order(ByteOrder.LITTLE_ENDIAN).getInt(60));
                if (offset < 64 || offset > 1024 * 1024) return false;
                ByteBuffer pe = read(channel, offset, 26);
                return pe != null && pe.order(ByteOrder.LITTLE_ENDIAN).getInt(0) == 0x4550
                        && Short.toUnsignedInt(pe.getShort(4)) == (arm ? 0xaa64 : 0x8664) && pe.getShort(24) == 0x20b;
            }
            int cpu = arm ? 0x0100000c : 0x01000007;
            int magic = h.getInt(0);
            if (magic == 0xcffaedfe) return h.order(ByteOrder.LITTLE_ENDIAN).getInt(4) == cpu;
            if (magic == 0xcafebabe || magic == 0xcafebabf) {
                int count = h.getInt(4), row = magic == 0xcafebabf ? 32 : 20;
                if (count < 1 || count > 32) return false;
                ByteBuffer table = read(channel, 8, count * row);
                if (table != null) for (int i = 0; i < count; i++) {
                    if (table.getInt(i * row) == cpu) return true;
                }
            }
            return false;
        }
    }

    private static ByteBuffer read(FileChannel channel, long offset, int bytes) throws IOException {
        channel.position(offset);
        var result = ByteBuffer.allocate(bytes);
        while (result.hasRemaining()) if (channel.read(result) < 0) return null;
        return result.flip();
    }

    static void clean(Path... paths) {
        for (Path path : paths) {
            try { Files.deleteIfExists(path); }
            catch (IOException ignored) { /* Staging is never a discovery candidate. */ }
        }
    }
}
