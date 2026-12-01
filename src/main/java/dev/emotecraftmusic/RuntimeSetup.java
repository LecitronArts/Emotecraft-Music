package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumMap;
import java.util.Objects;

/** Instance-scoped runtime discovery and explicit, opt-in installation. */
public final class RuntimeSetup {
    public enum Tool { NODE, FFMPEG }
    public enum Phase { IDLE, SCANNING, DOWNLOADING, VERIFYING, INSTALLING, READY, MISSING, FAILED, CANCELLED, UNSUPPORTED }
    public record Item(Phase phase, long received, long total, String detail) {}

    private final Path root;
    private final RuntimeFiles files;
    private final EnumMap<Tool, Item> items = new EnumMap<>(Tool.class);
    private final EnumMap<Tool, Resolved> resolved = new EnumMap<>(Tool.class);
    private Job active;

    public RuntimeSetup(Path root) {
        this(root, new RuntimeFiles());
    }

    RuntimeSetup(Path root, RuntimeFiles files) {
        this.root = root.toAbsolutePath().normalize();
        this.files = files;
        for (Tool tool : Tool.values()) items.put(tool, item(Phase.IDLE, "idle"));
    }

    public synchronized Item status(Tool tool) { return items.get(Objects.requireNonNull(tool)); }
    /** Remains true through staging cleanup, including after cancel has reported CANCELLED. */
    public synchronized boolean busy() { return active != null; }

    public void scan() { start(false); }
    public void installMissing() { start(true); }

    private synchronized void start(boolean install) {
        if (active != null) {
            // An install click during a scan must not be lost. No download is initiated by scan itself.
            if (install && !active.install && !active.cancelled) active.installAfterScan = true;
            return;
        }
        var job = new Job(install);
        active = job;
        for (Tool tool : Tool.values()) if (!resolved.containsKey(tool)) items.put(tool, item(Phase.SCANNING, "checking"));
        job.thread = new Thread(() -> run(job), "emotecraft-music-runtime-setup");
        job.thread.setDaemon(true);
        job.thread.start();
    }

    public synchronized void cancel() {
        Job job = active;
        if (job == null || job.cancelled) return;
        job.cancelled = true;
        for (Tool tool : Tool.values()) {
            switch (items.get(tool).phase) {
                case SCANNING, DOWNLOADING, VERIFYING, INSTALLING -> items.put(tool, item(Phase.CANCELLED, "cancelled"));
                default -> { }
            }
        }
        job.thread.interrupt();
    }

    /** Returns an absolute, checked executable. A first call may probe locally, but never downloads. */
    public String executable(Tool tool) throws IOException {
        Objects.requireNonNull(tool);
        Item snapshot;
        synchronized (this) {
            Resolved cached = resolved.get(tool);
            if (cached != null && cached.unchanged()) return cached.path.toString();
            if (cached != null) {
                resolved.remove(tool);
                items.put(tool, item(Phase.IDLE, "changed"));
            }
            snapshot = items.get(tool);
        }
        if (snapshot.phase == Phase.IDLE || snapshot.phase == Phase.SCANNING) {
            Resolved found = findLocal(tool, RuntimeFiles.INTERRUPTIBLE);
            synchronized (this) {
                if (active == null && items.get(tool) == snapshot) finishLocal(tool, found);
            }
            if (found != null && found.unchanged()) return found.path.toString();
        }
        throw new IOException(tool + " runtime is not ready");
    }

    private void run(Job job) {
        boolean install = job.install;
        try {
            while (true) {
                for (Tool tool : Tool.values()) {
                    if (job.cancelled) return;
                    try {
                        setup(job, tool, install);
                    } catch (RuntimeFiles.Failure failure) {
                        update(job, tool, item(Phase.FAILED, failure.getMessage()));
                    } catch (IOException | RuntimeException failure) {
                        update(job, tool, item(Phase.FAILED, "local_io"));
                    }
                }
                synchronized (this) {
                    if (active != job || job.cancelled || install || !job.installAfterScan) {
                        if (active == job) active = null;
                        return;
                    }
                    install = true;
                }
            }
        } finally {
            synchronized (this) { if (active == job) active = null; }
        }
    }

    private void setup(Job job, Tool tool, boolean install) throws IOException {
        synchronized (this) {
            job.check();
            Resolved cached = resolved.get(tool);
            if (cached != null && cached.unchanged()) return;
            resolved.remove(tool);
            items.put(tool, item(Phase.SCANNING, "checking"));
        }
        Resolved found = findLocal(tool, job);
        synchronized (this) {
            job.check();
            if (found != null || !install || files.asset(tool) == null) {
                finishLocal(tool, found);
                return;
            }
        }
        RuntimeCatalog.Asset asset = files.asset(tool);
        Path destination = files.managed(root, asset, true);
        Path staging = Files.createTempDirectory(destination.getParent(), ".setup-");
        Path archive = staging.resolve("download"), binary = staging.resolve(destination.getFileName());
        try {
            downloadVerifiedArchive(job, asset, archive);
            update(job, tool, item(Phase.INSTALLING, "extracting"));
            RuntimeArchives.extract(asset, archive, binary, job);
            if (!files.matches(binary, asset.binaryBytes(), asset.binaryHash(), job)) {
                throw new RuntimeFiles.Failure("binary_integrity");
            }
            files.makeExecutable(binary);
            Resolved staged = capture(binary, "managed");
            update(job, tool, item(Phase.INSTALLING, "checking_capabilities"));
            if (!files.probe(tool, binary, job)) throw new RuntimeFiles.Failure("incompatible_binary");
            synchronized (this) {
                // Cancel and publication are ordered by this lock; no cancelled job can publish afterward.
                job.check();
                if (active != job || !destination.equals(files.managed(root, asset, false))) {
                    throw new RuntimeFiles.Failure("unsafe_runtime_directory");
                }
                if (!staged.unchanged()) throw new RuntimeFiles.Failure("binary_integrity");
                files.publish(binary, destination);
                finishLocal(tool, capture(destination, "managed"));
            }
        } finally {
            RuntimeFiles.clean(binary, archive, staging);
        }
    }

    private void downloadVerifiedArchive(Job job, RuntimeCatalog.Asset asset, Path archive) throws IOException {
        long bytes = asset.archiveBytes();
        Tool tool = asset.tool();
        for (int i = 0; ; i++) {
            job.check();
            update(job, tool, new Item(Phase.DOWNLOADING, 0, bytes, "downloading"));
            try {
                files.download(asset, asset.sources().get(i), archive, job, count -> update(job, tool,
                        new Item(Phase.DOWNLOADING, count, bytes, "downloading")));
                update(job, tool, new Item(Phase.VERIFYING, bytes, bytes, "archive_sha256"));
                if (!files.matches(archive, bytes, asset.archiveHash(), job)) {
                    throw new RuntimeFiles.Failure("archive_integrity");
                }
                return;
            } catch (RuntimeFiles.Failure failure) {
                job.check(); // Cancellation must not be treated as a failed mirror.
                if (i + 1 == asset.sources().size()) throw failure;
                Files.deleteIfExists(archive);
            }
        }
    }

    private Resolved findLocal(Tool tool, RuntimeFiles.Check check) throws IOException {
        if (files.platform() == null) return null;
        RuntimeCatalog.Asset asset = files.asset(tool);
        if (asset != null) {
            try {
                Path local = files.managed(root, asset, false);
                if (local != null && Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)) {
                    Resolved found = capture(local, "managed");
                    if (files.matches(local, asset.binaryBytes(), asset.binaryHash(), check) && found.unchanged()
                            && files.probe(tool, local, check) && found.unchanged()) return found;
                }
            } catch (IOException failure) {
                check.check(); // An unusable managed cache does not prevent safe external discovery.
            }
        }
        for (Path candidate : files.candidates(tool)) {
            check.check();
            try {
                Resolved found = probe(tool, candidate, "system", check);
                if (found != null) return found;
            } catch (IOException failure) {
                check.check();
            }
        }
        return null;
    }

    private Resolved probe(Tool tool, Path path, String origin, RuntimeFiles.Check check) throws IOException {
        Resolved candidate = capture(path, origin);
        return files.probe(tool, path, check) && candidate.unchanged() ? candidate : null;
    }

    private static Resolved capture(Path path, String origin) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile()) throw new IOException("Not a regular executable");
        return new Resolved(path, attrs, origin);
    }

    private void finishLocal(Tool tool, Resolved found) {
        if (found != null) {
            resolved.put(tool, found);
            items.put(tool, item(Phase.READY, found.origin));
        } else if (files.asset(tool) == null) {
            items.put(tool, item(Phase.UNSUPPORTED, "unsupported"));
        } else {
            items.put(tool, item(Phase.MISSING, "not_found_or_incompatible"));
        }
    }

    private synchronized void update(Job job, Tool tool, Item item) {
        if (active == job && !job.cancelled) items.put(tool, item);
    }

    // Details are stable, non-sensitive message tokens; no URLs, paths or subprocess output.
    private static Item item(Phase phase, String detail) { return new Item(phase, 0, 0, detail); }

    private record Resolved(Path path, BasicFileAttributes attrs, String origin) {
        boolean unchanged() {
            try {
                var now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return path.toRealPath().equals(path) && now.isRegularFile() && now.size() == attrs.size() && now.lastModifiedTime().equals(attrs.lastModifiedTime())
                        && Objects.equals(now.fileKey(), attrs.fileKey());
            } catch (IOException failure) { return false; }
        }
    }

    private static final class Job implements RuntimeFiles.Check {
        final boolean install;
        boolean installAfterScan;
        volatile boolean cancelled;
        Thread thread;

        Job(boolean install) { this.install = install; }

        @Override public void check() throws IOException {
            if (cancelled) throw new IOException("Cancelled");
            RuntimeFiles.INTERRUPTIBLE.check();
        }
    }
}
