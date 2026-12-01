package dev.emotecraftmusic;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;

final class HttpBytes {
    private HttpBytes() {}

    static final class Status extends MusicText.Failure {
        final int code;
        Status(int code) { super("emotecraft_music.error.http_status", code); this.code = code; }
    }

    static final class Redirect extends MusicText.Failure {
        final String location;
        Redirect(int code, String location) {
            super("emotecraft_music.error.http_status", code);
            this.location = location;
        }
    }

    static HttpClient client(HttpClient.Redirect redirect) {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(redirect).build();
    }

    static byte[] get(HttpClient client, URI uri, int maxBytes, int deadline) throws IOException, InterruptedException {
        return read(client, HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(deadline)).GET().build(), maxBytes, deadline);
    }

    static byte[] read(HttpClient client, HttpRequest request, int maxBytes, int deadline) throws IOException, InterruptedException {
        return response(client, request, maxBytes, deadline).body();
    }

    static HttpResponse<byte[]> response(HttpClient client, HttpRequest request, int maxBytes, int deadline)
            throws IOException, InterruptedException {
        var pending = client.sendAsync(request, info -> HttpResponse.BodySubscribers.limiting(HttpResponse.BodySubscribers.ofByteArray(), maxBytes));
        var reply = await(pending, deadline);
        if (reply.statusCode() != 200) {
            var failure = responseFailure(reply.statusCode(), reply.headers());
            throw failure;
        }
        return reply;
    }

    static void download(HttpClient client, URI uri, Path target, int maxBytes, int deadline)
            throws IOException, InterruptedException {
        download(client, uri, target, maxBytes, deadline, headers -> false);
    }

    static void download(HttpClient client, URI uri, Path target, int maxBytes, int deadline,
                         java.util.function.Predicate<java.net.http.HttpHeaders> rejectMediaResponse)
            throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(deadline)).GET().build();
        try (var output = FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            var pending = client.sendAsync(request, info -> {
                var subscriber = new FileDownload(output, maxBytes);
                // The subscriber cancels as soon as it gets the subscription, without draining error bodies.
                if (info.statusCode() != 200) subscriber.reject(responseFailure(info.statusCode(), info.headers()));
                else if (rejectMediaResponse.test(info.headers())) {
                    subscriber.reject(new MusicText.Failure("emotecraft_music.error.media_response"));
                } else if (info.headers().firstValueAsLong("Content-Length").orElse(-1) > maxBytes) {
                    subscriber.reject(tooLarge(maxBytes));
                }
                return subscriber;
            });
            await(pending, deadline);
        }
    }

    private static IOException responseFailure(int status, java.net.http.HttpHeaders headers) {
        String location = switch (status) {
            case 301, 302, 303, 307, 308 -> headers.firstValue("Location").orElse(null);
            default -> null;
        };
        return location == null ? new Status(status) : new Redirect(status, location);
    }

    private static <T> T await(CompletableFuture<T> pending, int deadline) throws IOException, InterruptedException {
        try {
            return pending.get(deadline, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new MusicText.Failure(e, "emotecraft_music.error.request");
        } catch (TimeoutException e) {
            throw new MusicText.Failure(e, "emotecraft_music.error.request_timeout");
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static MusicText.Failure tooLarge(int limit) {
        return MusicText.Failure.withFallback("emotecraft_music.error.download_size",
                "Audio download exceeds the size limit (%s MiB).",
                java.math.BigDecimal.valueOf((double) limit / (1024 * 1024)).stripTrailingZeros().toPlainString());
    }

    private static final class FileDownload implements HttpResponse.BodySubscriber<Void> {
        private final CompletableFuture<Void> body = new CompletableFuture<>();
        private final FileChannel output;
        private final int maxBytes;
        private int remaining;
        private Flow.Subscription subscription;

        FileDownload(FileChannel output, int maxBytes) {
            this.output = output;
            this.maxBytes = maxBytes;
            this.remaining = maxBytes;
        }

        void reject(IOException exception) {
            body.completeExceptionally(exception);
            if (subscription != null) subscription.cancel();
        }

        @Override
        public CompletionStage<Void> getBody() { return body; }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            if (body.isDone()) subscription.cancel();
            else subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            try {
                for (ByteBuffer buffer : buffers) {
                    int bytes = buffer.remaining();
                    if (bytes > remaining) {
                        reject(tooLarge(maxBytes));
                        return;
                    }
                    while (buffer.hasRemaining()) output.write(buffer);
                    remaining -= bytes;
                }
                subscription.request(1);
            } catch (IOException e) {
                reject(e);
            }
        }

        @Override
        public void onError(Throwable error) { body.completeExceptionally(error); }

        @Override
        public void onComplete() { body.complete(null); }
    }
}
