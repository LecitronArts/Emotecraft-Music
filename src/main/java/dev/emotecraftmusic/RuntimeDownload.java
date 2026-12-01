package dev.emotecraftmusic;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongConsumer;

/** Bounded HTTP body streaming; only the setup thread can touch the staging file. */
final class RuntimeDownload {
    private static final long TOTAL = TimeUnit.MINUTES.toNanos(5);
    private static final long STALL = TimeUnit.SECONDS.toNanos(25);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    static void fetch(RuntimeCatalog.Asset asset, Path target, RuntimeFiles.Check check, LongConsumer progress) throws IOException {
        check.check();
        var request = HttpRequest.newBuilder(asset.url()).timeout(Duration.ofSeconds(25))
                .header("Accept-Encoding", "identity").GET().build();
        var future = CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofPublisher());
        var stream = new Stream();
        long started = System.nanoTime();
        try {
            var response = future.get(30, TimeUnit.SECONDS);
            // Subscribe even for rejected responses so finally can cancel their body without draining it.
            stream.attached = true;
            response.body().subscribe(stream);
            if (response.statusCode() != 200) throw new RuntimeFiles.Failure("download_http");
            long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (length != -1 && length != asset.archiveBytes()) throw new RuntimeFiles.Failure("download_size");
            check.check();
            try (var output = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                long count = 0, lastData = System.nanoTime();
                stream.begin();
                while (true) {
                    check.check();
                    long now = System.nanoTime();
                    if (now - started > TOTAL || now - lastData > STALL) throw new RuntimeFiles.Failure("download_timeout");
                    Event event = stream.events.poll(100, TimeUnit.MILLISECONDS);
                    if (event == null) continue;
                    if (event.failed) throw new RuntimeFiles.Failure("download_io");
                    if (event.buffers == null) break;
                    for (ByteBuffer buffer : event.buffers) {
                        check.check();
                        int size = buffer.remaining();
                        if (size > asset.archiveBytes() - count) throw new RuntimeFiles.Failure("download_size");
                        while (buffer.hasRemaining()) output.write(buffer);
                        count += size;
                        if (size != 0) lastData = System.nanoTime();
                    }
                    progress.accept(count);
                    stream.next();
                }
                if (count != asset.archiveBytes()) throw new RuntimeFiles.Failure("download_size");
            }
        } catch (RuntimeFiles.Failure failure) {
            throw failure;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted");
        } catch (TimeoutException timeout) {
            throw new RuntimeFiles.Failure("download_timeout");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof java.net.http.HttpTimeoutException) throw new RuntimeFiles.Failure("download_timeout");
            throw new RuntimeFiles.Failure("download_io");
        } catch (IOException | IllegalArgumentException failure) {
            check.check();
            throw new RuntimeFiles.Failure("download_io");
        } finally {
            stream.cancel();
            // Close the header/body race: if headers completed just before interruption, take ownership
            // of their publisher even though the interrupted thread did not get the response.
            if (!future.cancel(true) && !stream.attached && !future.isCompletedExceptionally()) {
                future.join().body().subscribe(stream);
            }
        }
    }

    private record Event(List<ByteBuffer> buffers, boolean failed) {}

    private static final class Stream implements Flow.Subscriber<List<ByteBuffer>> {
        // At most one requested data event and one terminal signal can be outstanding.
        private final ArrayBlockingQueue<Event> events = new ArrayBlockingQueue<>(2);
        private Flow.Subscription subscription;
        private boolean started;
        private boolean cancelled;
        private boolean attached; // access by the owning setup thread only

        @Override public synchronized void onSubscribe(Flow.Subscription value) {
            if (cancelled) { value.cancel(); return; }
            subscription = value;
            if (started) value.request(1);
        }

        synchronized void begin() {
            started = true;
            next();
        }

        synchronized void next() { if (subscription != null && !cancelled) subscription.request(1); }

        synchronized void cancel() {
            cancelled = true;
            if (subscription != null) subscription.cancel();
        }

        @Override public void onNext(List<ByteBuffer> data) { events.add(new Event(data, false)); }
        @Override public void onError(Throwable error) { events.add(new Event(null, true)); }
        @Override public void onComplete() { events.add(new Event(null, false)); }
    }

    private RuntimeDownload() {}
}
