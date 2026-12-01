package dev.emotecraftmusic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static dev.emotecraftmusic.RuntimeCatalog.Format;
import static dev.emotecraftmusic.RuntimeSetup.Phase;
import static dev.emotecraftmusic.RuntimeSetup.Tool;

/** Offline deterministic tests by default; --assets additionally checks downloaded provider artifacts. */
public final class RuntimeSetupSmoke {
    private static final byte[] BINARY = {10, 20, 30, 40};
    private static final String ENTRY = "bundle/bin/node.exe";

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("runtime-setup-smoke-").toRealPath();
        try {
            fixtureTests(temp);
            if (args.length == 2 && args[0].equals("--assets")) verifyAssets(Path.of(args[1]), temp);
            System.out.println("Runtime setup smoke passed");
        } finally {
            try (var walk = Files.walk(temp)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    private static void fixtureTests(Path temp) throws Exception {
        byte[] zip = zip();
        var fixture = new Fixture(zip, pin(zip, Format.ZIP, hash(BINARY)));
        Path root = temp.resolve("fixture");
        var setup = new RuntimeSetup(root, fixture);
        fails(() -> setup.executable(Tool.NODE));
        require(setup.status(Tool.NODE).phase() == Phase.MISSING, "fresh synchronous local miss");
        setup.scan();
        idle(setup);
        require(!Files.exists(root) && fixture.downloads == 0, "scan must not download or create runtime tree");
        require(setup.status(Tool.FFMPEG).phase() == Phase.UNSUPPORTED, "no pin is unsupported");

        setup.installMissing();
        idle(setup);
        Path installed = Path.of(setup.executable(Tool.NODE));
        require(installed.equals(root.resolve("node/fixture/win-x64/node.exe")), "versioned canonical executable");
        require(Arrays.equals(Files.readAllBytes(installed), BINARY) && fixture.downloads == 1, "installed selected member only");
        require(!Files.exists(temp.resolve("escaped")), "unselected traversal member was ignored");
        require(Path.of(new RuntimeSetup(root, fixture).executable(Tool.NODE)).equals(installed), "fresh offline cache probe");
        require(fixture.downloads == 1, "cache probe did not use network");
        Files.write(installed, new byte[]{0});
        fails(() -> setup.executable(Tool.NODE));
        require(setup.status(Tool.NODE).phase() == Phase.MISSING, "mutated cache not served");
        setup.installMissing();
        idle(setup);
        require(Arrays.equals(Files.readAllBytes(installed), BINARY), "corrupted cache repaired atomically");

        Path system = Files.write(temp.resolve("fixture-node.exe"), BINARY);
        var local = new Fixture(zip, fixture.asset) {
            @Override List<Path> candidates(Tool tool) { return tool == Tool.NODE ? List.of(system) : List.of(); }
        };
        var alternate = new RuntimeSetup(temp.resolve("unused"), local);
        require(Path.of(alternate.executable(Tool.NODE)).equals(system) && local.downloads == 0
                && alternate.status(Tool.NODE).detail().equals("system"), "first-call external lookup is local only");
        queuedInstall(temp, fixture);

        var bad = new Fixture(new byte[]{1, 2}, fixture.asset);
        var invalid = new RuntimeSetup(temp.resolve("invalid"), bad);
        invalid.installMissing();
        idle(invalid);
        require(invalid.status(Tool.NODE).detail().equals("archive_integrity") && bad.probes == 0, "never probe unverified archive");
        require(!Files.exists(installedFor(temp.resolve("invalid"))), "bad archive not published");

        var wrongBinary = new Fixture(zip, pin(zip, Format.ZIP, hash(new byte[]{1})));
        var wrong = new RuntimeSetup(temp.resolve("wrong"), wrongBinary);
        wrong.installMissing();
        idle(wrong);
        require(wrong.status(Tool.NODE).detail().equals("binary_integrity") && wrongBinary.probes == 0, "never probe unverified binary");

        var incapable = new Fixture(zip, fixture.asset) {
            @Override boolean probe(Tool tool, Path path, Check check) { return false; }
        };
        var incompatible = new RuntimeSetup(temp.resolve("incompatible"), incapable);
        incompatible.installMissing();
        idle(incompatible);
        require(incompatible.status(Tool.NODE).detail().equals("incompatible_binary")
                && !Files.exists(installedFor(temp.resolve("incompatible"))), "failed probe prevents publication");

        mirrorTests(temp, fixture);
        countDownCancel(temp, fixture);
        testTar(temp, '0');
        testTar(temp, '2');
        require(RuntimeFiles.platform("Windows 11", "aarch64").equals("win-arm64")
                && RuntimeFiles.platform("Mac OS X", "x86_64").equals("darwin-x64")
                && RuntimeFiles.platform("Linux", "riscv64") == null, "platform matching fails closed");
        var unsupported = new RuntimeSetup(temp.resolve("other-platform"), new Fixture(zip, fixture.asset) {
            @Override String platform() { return null; }
            @Override RuntimeCatalog.Asset asset(Tool tool) { return null; }
        });
        unsupported.installMissing();
        idle(unsupported);
        require(unsupported.status(Tool.NODE).phase() == Phase.UNSUPPORTED, "unsupported platform cannot download");
    }

    private static Path installedFor(Path root) { return root.resolve("node/fixture/win-x64/node.exe"); }

    private static void queuedInstall(Path temp, Fixture original) throws Exception {
        var scanning = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = new Fixture(original.zip, original.asset) {
            @Override List<Path> candidates(Tool tool) {
                if (tool == Tool.NODE) {
                    scanning.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                return List.of();
            }
        };
        var setup = new RuntimeSetup(temp.resolve("queued"), fixture);
        setup.scan();
        try {
            require(scanning.await(5, TimeUnit.SECONDS), "scan started");
            setup.installMissing();
        } finally { release.countDown(); }
        idle(setup);
        require(fixture.downloads == 1 && setup.status(Tool.NODE).phase() == Phase.READY, "install requested during scan is not lost");
    }

    private static void mirrorTests(Path temp, Fixture original) throws Exception {
        for (String result : List.of("success", "http", "corrupt")) {
            var requests = new ArrayList<URI>();
            var fixture = new Fixture(original.zip, original.asset) {
                @Override void download(RuntimeCatalog.Asset asset, URI source, Path target, Check check,
                                        LongConsumer progress) throws IOException {
                    requests.add(source);
                    require(!Files.exists(target), "every source gets a clean staging file");
                    if (source.equals(asset.sources().getFirst())) {
                        if (result.equals("http")) throw new Failure("download_http");
                        if (result.equals("corrupt")) {
                            byte[] corrupt = zip.clone();
                            corrupt[0] ^= 1;
                            Files.write(target, corrupt);
                            return;
                        }
                    }
                    super.download(asset, source, target, check, progress);
                }
            };
            Path root = temp.resolve("mirror-" + result);
            var setup = new RuntimeSetup(root, fixture);
            setup.installMissing();
            idle(setup);
            require(setup.status(Tool.NODE).phase() == Phase.READY && fixture.probes == 1, "mirror scenario: " + result);
            List<URI> expected = result.equals("success") ? List.of(fixture.asset.sources().getFirst()) : fixture.asset.sources();
            require(requests.equals(expected), "mirror attempt order: " + result);
            try (var entries = Files.list(installedFor(root).getParent())) {
                require(entries.toList().equals(List.of(installedFor(root))), "only the verified executable was published");
            }
        }
    }

    private static void countDownCancel(Path temp, Fixture original) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = new Fixture(original.zip, original.asset) {
            @Override void download(RuntimeCatalog.Asset asset, URI source, Path target, Check check, LongConsumer progress) throws IOException {
                if (downloads != 0) { super.download(asset, source, target, check, progress); return; }
                downloads++;
                Files.write(target, new byte[]{1});
                progress.accept(1);
                started.countDown();
                long start = System.nanoTime();
                while (release.getCount() != 0 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
                    try { release.await(25, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) { /* Simulates unwinding a blocking read. */ }
                }
                throw new Failure("download_io"); // Transport fails as a cancelled request unwinds.
            }
        };
        Path root = temp.resolve("cancel");
        var setup = new RuntimeSetup(root, fixture);
        setup.installMissing();
        try {
            require(started.await(5, TimeUnit.SECONDS), "install entered download");
            require(setup.status(Tool.NODE).received() == 1 && setup.status(Tool.NODE).total() == original.zip.length,
                    "download progress reports pinned bytes");
            setup.cancel();
            require(setup.status(Tool.NODE).phase() == Phase.CANCELLED && setup.busy(), "cancelled remains busy while unwinding");
            setup.installMissing();
            require(fixture.downloads == 1, "no overlapping download");
        } finally { release.countDown(); }
        idle(setup);
        require(fixture.downloads == 1, "cancel does not fall back to upstream");
        try (var entries = Files.list(installedFor(root).getParent())) {
            require(entries.findAny().isEmpty(), "cancel left no binary or staging directory");
        }
        setup.installMissing();
        idle(setup);
        require(setup.status(Tool.NODE).phase() == Phase.READY, "retry after cleanup is accepted");
    }

    private static void testTar(Path temp, int type) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(bytes)) {
            byte[] header = new byte[512];
            put(header, 0, ENTRY);
            put(header, 124, "00000000004");
            put(header, 148, "        ");
            header[156] = (byte) type;
            put(header, 257, "ustar");
            int sum = 0;
            for (byte b : header) sum += b & 0xff;
            put(header, 148, Integer.toOctalString(sum));
            gz.write(header);
            gz.write(BINARY);
            gz.write(new byte[512 - BINARY.length + 1024]);
        }
        byte[] payload = bytes.toByteArray();
        Path archive = Files.write(temp.resolve("tar-" + type), payload);
        Path output = temp.resolve("tar-out-" + type);
        var asset = pin(payload, Format.TAR_GZ, hash(BINARY));
        if (type == '2') {
            fails(() -> RuntimeArchives.extract(asset, archive, output, RuntimeFiles.INTERRUPTIBLE));
            require(!Files.exists(output), "tar link not materialized");
        } else {
            RuntimeArchives.extract(asset, archive, output, RuntimeFiles.INTERRUPTIBLE);
            require(Arrays.equals(BINARY, Files.readAllBytes(output)), "tar selective extraction");
        }
    }

    private static void verifyAssets(Path downloads, Path temp) throws IOException {
        var backend = new RuntimeFiles();
        for (String os : List.of("win", "linux", "darwin")) for (String cpu : List.of("x64", "arm64")) {
            String platform = os + '-' + cpu;
            for (Tool tool : Tool.values()) {
                var asset = RuntimeCatalog.asset(tool, platform);
                require(asset != null, "missing reviewed platform pin: " + tool + ' ' + platform);
                Path archive = downloads.resolve(Path.of(asset.sources().getLast().getPath()).getFileName());
                Path binary = temp.resolve(RuntimeCatalog.filename(tool, platform));
                var check = RuntimeFiles.INTERRUPTIBLE;
                require(backend.matches(archive, asset.archiveBytes(), asset.archiveHash(), check), "archive pin: " + archive);
                RuntimeArchives.extract(asset, archive, binary, check);
                require(backend.matches(binary, asset.binaryBytes(), asset.binaryHash(), check), "executable pin: " + archive);
                require(RuntimeFiles.nativeBinary(binary, platform), "native executable header: " + archive);
                if (platform.equals(backend.platform())) {
                    backend.makeExecutable(binary);
                    require(backend.probe(tool, binary, check), "native capability probe: " + archive);
                }
                Files.delete(binary);
                System.out.println("Verified " + tool + ' ' + platform);
            }
        }
    }

    private static byte[] zip() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("../../escaped"));
            zip.write(1);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(ENTRY));
            zip.write(BINARY);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static RuntimeCatalog.Asset pin(byte[] archive, Format format, String binaryHash) throws Exception {
        return new RuntimeCatalog.Asset(Tool.NODE, "win-x64", "fixture", List.of(URI.create("https://mirror.example.invalid/node.zip"), URI.create("https://upstream.example.invalid/node.zip")),
                format, archive.length, hash(archive), ENTRY, BINARY.length, binaryHash);
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void put(byte[] buffer, int at, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, buffer, at, bytes.length);
    }

    private static void idle(RuntimeSetup setup) throws Exception {
        long now = System.nanoTime();
        while (setup.busy() && System.nanoTime() - now < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(5);
        require(!setup.busy(), "job did not finish");
    }

    @FunctionalInterface private interface Checked { void run() throws IOException; }
    private static void fails(Checked checked) throws Exception {
        try { checked.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError("expected IOException");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static class Fixture extends RuntimeFiles {
        final RuntimeCatalog.Asset asset;
        final byte[] zip;
        int downloads;
        int probes;

        Fixture(byte[] zip, RuntimeCatalog.Asset asset) { this.zip = zip; this.asset = asset; }
        @Override String platform() { return "win-x64"; }
        @Override RuntimeCatalog.Asset asset(Tool tool) { return tool == Tool.NODE ? asset : null; }
        @Override List<Path> candidates(Tool tool) { return List.of(); }
        @Override boolean probe(Tool tool, Path path, Check check) throws IOException {
            check.check();
            probes++;
            return Arrays.equals(Files.readAllBytes(path), BINARY);
        }
        @Override void download(RuntimeCatalog.Asset asset, URI source, Path target, Check check, LongConsumer progress) throws IOException {
            check.check();
            downloads++;
            Files.write(target, zip);
            progress.accept(zip.length);
        }
    }
}
