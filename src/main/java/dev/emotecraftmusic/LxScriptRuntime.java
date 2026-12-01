package dev.emotecraftmusic;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.emotecraftmusic.CustomMusicSources.ScriptException;
import dev.emotecraftmusic.CustomMusicSources.ScriptException.Kind;

import java.io.IOException;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/** Starts a bounded, fresh Node/V8 worker. Network operations remain mediated by Java. */
final class LxScriptRuntime {
    record Action(String event, JsonObject data) {}
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final int MAX_MESSAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REQUESTS = 4;
    private static final Semaphore RUN_SLOTS = new Semaphore(2);
    private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("lx-deadline-", 0).factory());
    static { WATCHDOG.setRemoveOnCancelPolicy(true); }
    private static final int MAX_BODY_CHARS = 32 * 1024;
    private static final long OP_NANOS = TimeUnit.SECONDS.toNanos(12);
    private static final long WORKER_EXIT_MILLIS = 1000;
    private static final long REQUEST_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST");
    private static final Set<String> FORBIDDEN_HEADERS = Set.of("host", "connection", "content-length", "expect",
            "upgrade", "transfer-encoding", "accept-encoding", "cookie2", "te", "trailer");
    private static final ThreadPoolExecutor DNS = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofPlatform().daemon().name("lx-dns-", 0).factory());
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(new ProxySelector() {
                @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
                @Override public void connectFailed(URI uri, SocketAddress address, IOException error) {}
            }).build();

    private LxScriptRuntime() {}

    @FunctionalInterface
    interface RequestHandler {
        JsonObject request(String url, JsonElement options, long deadline) throws IOException, InterruptedException;
    }

    static JsonElement execute(BundledExecutable node, String script, JsonObject metadata, Action action) throws IOException, InterruptedException {
        return execute(node, script, metadata, action, LxScriptRuntime::request);
    }

    static JsonElement execute(BundledExecutable node, String script, JsonObject metadata, Action action,
                               RequestHandler handler) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        if (!RUN_SLOTS.tryAcquire()) throw new IOException("Too many custom source scripts are running.");
        try { return executeWithSlot(node, script, metadata, action, handler); }
        finally { RUN_SLOTS.release(); }
    }

    private static JsonElement executeWithSlot(BundledExecutable node, String script, JsonObject metadata, Action action,
                                               RequestHandler handler)
            throws IOException, InterruptedException {
        var path = Files.createTempFile("emusic-lx-", ".cjs");
        try {
            try (var resource = LxScriptRuntime.class.getResourceAsStream("/emotecraftmusic/lx-worker.cjs")) {
                if (resource == null) throw new ScriptException(Kind.RUNTIME, 0);
                Files.copy(resource, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            String executable;
            try { executable = BundledExecutable.windowsX64() ? node.executable() : "node"; }
            catch (IOException e) { throw new ScriptException(Kind.RUNTIME, 0); }
            var builder = new ProcessBuilder(executable, "--permission", "--allow-fs-read=" + path,
                    "--max-old-space-size=64", path.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
            // Do not pass JVM/game credentials, PATH-based execution helpers or NODE_OPTIONS to scripts.
            builder.environment().keySet().removeIf(key -> !key.equalsIgnoreCase("SystemRoot"));
            Process process;
            try { process = builder.start(); }
            catch (IOException e) { throw new ScriptException(Kind.RUNTIME, 0); }
            var budget = new Budget();
            var caller = Thread.currentThread();
            var timeout = WATCHDOG.scheduleWithFixedDelay(() -> {
                if (caller.isInterrupted() || System.nanoTime() >= budget.deadline) process.destroyForcibly();
            }, 50, 50, TimeUnit.MILLISECONDS);
            FutureTask<Void> pending = null;
            try (var reader = new BufferedInputStream(process.getInputStream());
                 var writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8))) {
                var start = new JsonObject();
                start.addProperty("script", script);
                start.add("metadata", metadata);
                if (action != null) {
                    start.addProperty("event", action.event());
                    start.add("data", action.data());
                }
                send(writer, start);
                int requests = 0;
                try {
                    while (true) {
                        var message = read(reader);
                        String kind = CustomMusicSources.string(message.get("kind"));
                        if ("result".equals(kind) && message.has("value")) return message.get("value");
                        if ("error".equals(kind)) {
                            try {
                                throw new ScriptException(Kind.valueOf(message.get("code").getAsString()),
                                        Math.clamp(message.get("line").getAsInt(), 0, 262_144));
                            } catch (IllegalArgumentException | NullPointerException e) { throw new ScriptException(Kind.EXECUTION, 0); }
                        }
                        if ("cancel".equals(kind) && pending != null && hasRequestId(message, requests)) {
                            pending.cancel(true);
                            pending = null;
                            continue;
                        }
                        if (!"request".equals(kind) || action == null || ++requests > MAX_REQUESTS
                                || !hasRequestId(message, requests)) throw new ScriptException(Kind.LIMIT, 0);
                        if (pending != null) pending.cancel(true);
                        // Keep reading stdout while a request is in flight so the guest can cancel it or finish.
                        int id = requests;
                        pending = new FutureTask<>(() -> {
                            try {
                                JsonObject response;
                                try {
                                    String url = CustomMusicSources.string(message.get("url"));
                                    if (url == null || url.length() > 2048) throw new IOException("Invalid custom source URL.");
                                    response = handler.request(url, message.get("options"), budget.deadline);
                                } catch (IOException e) {
                                    response = new JsonObject();
                                    response.addProperty("error", java.util.Objects.toString(e.getMessage(), "Custom source HTTP request failed."));
                                }
                                var reply = new JsonObject();
                                reply.addProperty("id", id);
                                reply.add("response", response);
                                synchronized (writer) {
                                    if (!Thread.currentThread().isInterrupted()) send(writer, reply);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (IOException | RuntimeException e) {
                                if (!Thread.currentThread().isInterrupted()) process.destroyForcibly();
                            }
                            return null;
                        });
                        Thread.startVirtualThread(pending);
                    }
                } finally {
                    if (pending != null) pending.cancel(true);
                    // Unblock a concurrent pipe write before closing the buffered writer.
                    if (process.isAlive()) process.destroyForcibly();
                }
            } catch (ScriptException e) { throw e; }
            catch (IOException e) {
                if (Thread.interrupted()) throw new InterruptedException();
                throw new ScriptException(System.nanoTime() >= budget.deadline ? Kind.LIMIT : Kind.RUNTIME, 0);
            } finally {
                timeout.cancel(false);
                // On Windows, onExit() completes via a common-pool continuation, even if
                // the child is already gone. Minecraft can leave that continuation queued.
                if (process.isAlive()) {
                    process.destroyForcibly();
                    if (!process.waitFor(WORKER_EXIT_MILLIS, TimeUnit.MILLISECONDS)) {
                        throw new ScriptException(Kind.LIMIT, 0);
                    }
                }
            }
        } finally { Files.deleteIfExists(path); }
    }

    private static JsonObject read(BufferedInputStream reader) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int value; (value = reader.read()) != -1;) {
            if (value == '\n') return CustomMusicSources.object(CustomMusicSources.parse(bytes.toString(StandardCharsets.UTF_8)));
            if (bytes.size() >= MAX_MESSAGE_BYTES) throw new ScriptException(Kind.LIMIT, 0);
            bytes.write(value);
        }
        throw new IOException("Source worker did not respond.");
    }

    private static boolean hasRequestId(JsonObject message, int id) {
        return new com.google.gson.JsonPrimitive(id).equals(message.get("id"));
    }

    private static void send(BufferedWriter writer, JsonObject message) throws IOException {
        writer.write(message.toString());
        writer.newLine();
        writer.flush();
    }

    private static JsonObject request(String url, JsonElement options, long operationDeadline) throws IOException, InterruptedException {
        var opts = options == null || options.isJsonNull() ? new JsonObject() : CustomMusicSources.object(options);
        long cap = REQUEST_NANOS;
        var timeout = opts.get("timeout");
        if (timeout != null && timeout.isJsonPrimitive() && timeout.getAsJsonPrimitive().isNumber()) {
            long millis = timeout.getAsLong();
            if (millis > 0) cap = TimeUnit.MILLISECONDS.toNanos(Math.min(5000, millis));
        }
        long deadline = Math.min(operationDeadline, System.nanoTime() + cap);
        var uri = httpUri(url);
        checkPublic(uri, deadline);
        String method = CustomMusicSources.string(opts.get("method"));
        method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) throw new IOException("Unsupported custom source HTTP method.");
        var headers = opts.has("headers") ? CustomMusicSources.object(opts.get("headers")) : new JsonObject();
        if (headers.size() > 24 || opts.has("formData")) throw new IOException("Unsupported custom source HTTP options.");
        try {
            var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remaining(deadline)));
            boolean hasContentType = false;
            for (var pair : headers.entrySet()) {
                String key = pair.getKey();
                String lower = key.toLowerCase(Locale.ROOT);
                String value = CustomMusicSources.string(pair.getValue());
                if (FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("proxy-") || key.length() > 64
                        || value == null || value.length() > 2048) throw new IOException("Invalid custom source HTTP header.");
                builder.header(key, value);
                hasContentType |= lower.equals("content-type");
            }
            String body = null;
            String contentType = "application/json";
            if (opts.has("body") && !opts.get("body").isJsonNull()) {
                body = CustomMusicSources.string(opts.get("body"));
                if (body == null) body = opts.get("body").toString();
            } else if (opts.has("form")) {
                var form = CustomMusicSources.object(opts.get("form"));
                var encoded = new StringBuilder();
                for (var pair : form.entrySet()) {
                    if (!pair.getValue().isJsonPrimitive()) throw new IOException("Invalid custom source HTTP form.");
                    if (!encoded.isEmpty()) encoded.append('&');
                    encoded.append(URLEncoder.encode(pair.getKey(), StandardCharsets.UTF_8)).append('=')
                            .append(URLEncoder.encode(pair.getValue().getAsString(), StandardCharsets.UTF_8));
                    if (encoded.length() > MAX_BODY_CHARS) throw new IOException("Custom source HTTP body is too large.");
                }
                body = encoded.toString();
                contentType = "application/x-www-form-urlencoded";
            }
            if (body != null) {
                if (!method.equals("POST") || body.length() > MAX_BODY_CHARS) throw new IOException("Invalid custom source HTTP body.");
                if (!hasContentType) builder.header("Content-Type", contentType);
            }
            var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build();
            var pending = HTTP.sendAsync(request, reply -> HttpResponse.BodySubscribers.limiting(
                    HttpResponse.BodySubscribers.ofByteArray(), MAX_RESPONSE_BYTES));
            HttpResponse<byte[]> reply;
            try { reply = pending.get(remaining(deadline), TimeUnit.NANOSECONDS); }
            catch (ExecutionException | TimeoutException e) { throw new IOException("Custom source HTTP request failed or exceeded its limits."); }
            finally { if (!pending.isDone()) pending.cancel(true); }
            String raw = new String(reply.body(), StandardCharsets.UTF_8);
            var result = new JsonObject();
            result.addProperty("statusCode", reply.statusCode());
            result.addProperty("statusMessage", "");
            result.addProperty("bytes", reply.body().length);
            var replyHeaders = new JsonObject();
            reply.headers().map().forEach((key, values) -> replyHeaders.addProperty(key, String.join(", ", values)));
            result.add("headers", replyHeaders);
            // Avoid recursive parsing of arbitrary network input. Non-JSON stays text.
            try { result.add("body", CustomMusicSources.parse(raw)); }
            catch (IOException e) { result.addProperty("body", raw); }
            return result;
        } catch (IllegalArgumentException e) { throw new IOException("Invalid custom source HTTP options."); }
    }

    static URI mediaUri(String value) throws IOException, InterruptedException {
        var uri = httpUri(value);
        checkPublic(uri, System.nanoTime() + REQUEST_NANOS);
        return uri;
    }

    private static URI httpUri(String value) throws IOException {
        try {
            var uri = URI.create(value);
            var scheme = uri.getScheme();
            var host = uri.getHost();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || host == null
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getPort() > 65535
                    || uri.getPort() == 0 || host.contains("%")) throw new IllegalArgumentException();
            return uri;
        } catch (IllegalArgumentException e) { throw new IOException("Only HTTP(S) custom source URLs without credentials are accepted."); }
    }

    private static void checkPublic(URI uri, long deadline) throws IOException, InterruptedException {
        String host = uri.getHost();
        if (!host.contains(".") && !host.startsWith("[")) throw new IOException("Custom source URL requires a public host.");
        // This preflight filters ordinary private destinations. HttpClient independently resolves hosts;
        // it does not pin the checked addresses. Scripts must come from a trusted local author.
        try {
            var lookup = DNS.submit(() -> InetAddress.getAllByName(host));
            InetAddress[] addresses;
            try { addresses = lookup.get(remaining(deadline), TimeUnit.NANOSECONDS); }
            finally { if (!lookup.isDone()) lookup.cancel(true); }
            for (var address : addresses) if (!isPublic(address)) throw new IOException("Custom source URL requires a public host.");
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            throw new IOException("Custom source host lookup failed or timed out.");
        }
    }

    private static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] ip = address.getAddress();
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        if (ip.length == 4) return a != 0 && a < 224 && !(a == 100 && b >= 64 && b <= 127)
                && !(a == 192 && (b == 0 || b == 88 && c == 99)) && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
                && !(a == 203 && b == 0 && c == 113);
        return (a & 0xe0) == 0x20 && !(a == 0x20 && b == 2) // 6to4
                && !(a == 0x20 && b == 1 && (c <= 1 || c == 0x0d && (ip[3] & 255) == 0xb8));
    }

    private static long remaining(long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new IOException("Custom source request timed out.");
        return left;
    }

    private static final class Budget {
        final long deadline = System.nanoTime() + OP_NANOS;
    }
}
