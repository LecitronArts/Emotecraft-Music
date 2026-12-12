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
import java.nio.file.Path;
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
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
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

/** Owns persistent Node/V8 contexts with bounded, host-mediated operations. */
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
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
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

    static JsonElement execute(RuntimeSetup runtime, String script, JsonObject metadata, Action action,
                               RequestHandler handler) throws IOException, InterruptedException {
        try (var session = open(runtime, script, metadata, handler, ignored -> {})) {
            return action == null ? session.initialization : session.invoke(action);
        }
    }

    record UpdateAlert(String log, String url) {}

    static Session open(RuntimeSetup runtime, String script, JsonObject metadata, Consumer<UpdateAlert> alerts)
            throws IOException, InterruptedException {
        return open(runtime, script, metadata, LxScriptRuntime::request, alerts);
    }

    static Session open(RuntimeSetup runtime, String script, JsonObject metadata, RequestHandler handler,
                        Consumer<UpdateAlert> alerts) throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        var start = new JsonObject();
        start.addProperty("script", script);
        start.add("metadata", metadata);
        var session = new Session(runtime, handler, alerts);
        try {
            session.initialization = session.exchange(start);
            return session;
        } catch (IOException | InterruptedException | RuntimeException e) {
            session.close();
            throw e;
        }
    }

    static final class Session implements AutoCloseable {
        private final Process process;
        private final BufferedInputStream reader;
        private final BufferedWriter writer;
        private final RequestHandler handler;
        private final Consumer<UpdateAlert> alerts;
        private int lastRequestId;
        private JsonElement initialization;

        private Session(RuntimeSetup runtime, RequestHandler handler, Consumer<UpdateAlert> alerts) throws IOException {
            this.handler = handler;
            this.alerts = alerts;
            Path path = Files.createTempFile("emusic-lx-", ".cjs");
            Process child = null;
            try {
                try (var resource = LxScriptRuntime.class.getResourceAsStream("/emotecraftmusic/lx-worker.cjs")) {
                    if (resource == null) throw new ScriptException(Kind.RUNTIME, 0);
                    Files.copy(resource, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                String executable = runtime.executable(RuntimeSetup.Tool.NODE);
                var builder = new ProcessBuilder(executable, "--permission", "--allow-fs-read=" + path,
                        "--max-old-space-size=64", path.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
                builder.environment().keySet().removeIf(key -> !key.equalsIgnoreCase("SystemRoot"));
                child = builder.start();
                process = child;
                reader = new BufferedInputStream(process.getInputStream());
                writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
                // Keep the worker source until Node has opened it. The completion callback also covers forced termination.
                child.onExit().thenRun(() -> deleteWorker(path));
            } catch (IOException | RuntimeException e) {
                if (child != null) child.destroyForcibly();
                deleteWorker(path);
                throw new ScriptException(Kind.RUNTIME, 0);
            }
            this.path = path;
        }

        private final Path path;
        JsonElement initialization() { return initialization; }
        boolean isAlive() { return process.isAlive(); }

        synchronized JsonElement invoke(Action action) throws IOException, InterruptedException {
            var command = new JsonObject();
            command.addProperty("event", action.event());
            command.add("data", action.data());
            return exchange(command);
        }

        private JsonElement exchange(JsonObject command) throws IOException, InterruptedException {
            if (Thread.interrupted()) throw new InterruptedException();
            RUN_SLOTS.acquire();
            long deadline = System.nanoTime() + OP_NANOS;
            var caller = Thread.currentThread();
            var timeout = WATCHDOG.scheduleWithFixedDelay(() -> {
                if (caller.isInterrupted() || System.nanoTime() >= deadline) process.destroyForcibly();
            }, 50, 50, TimeUnit.MILLISECONDS);
            var pending = new java.util.HashMap<Integer, FutureTask<Void>>();
            try {
                synchronized (writer) { send(writer, command); }
                int requests = 0;
                while (true) {
                    var message = read(reader);
                    String kind = CustomMusicSources.string(message.get("kind"));
                    if ("result".equals(kind) && message.has("value")) return message.get("value");
                    if ("error".equals(kind)) {
                        var error = scriptError(message);
                        if (error.kind() == Kind.LIMIT || error.kind() == Kind.RUNTIME) close();
                        throw error;
                    }
                    if ("alert".equals(kind)) {
                        String log = CustomMusicSources.string(message.get("log"));
                        if (log != null && !log.isEmpty() && log.length() <= 1024) {
                            alerts.accept(new UpdateAlert(log, updateUrl(CustomMusicSources.string(message.get("updateUrl")))));
                        }
                        continue;
                    }
                    if ("cancel".equals(kind)) {
                        var id = message.get("id");
                        var task = id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isNumber()
                                ? pending.remove(id.getAsInt()) : null;
                        if (task != null) task.cancel(true);
                        continue;
                    }
                    if (!"request".equals(kind) || ++requests > MAX_REQUESTS || !hasRequestId(message, lastRequestId + 1)) {
                        close();
                        throw new ScriptException(Kind.LIMIT, 0);
                    }
                    int id = ++lastRequestId;
                    var task = new FutureTask<Void>(() -> { respond(message, id, deadline); return null; });
                    pending.put(id, task);
                    Thread.startVirtualThread(task);
                }
            } catch (ScriptException e) { throw e; }
            catch (IOException e) {
                close();
                if (Thread.interrupted()) throw new InterruptedException();
                throw new ScriptException(System.nanoTime() >= deadline ? Kind.LIMIT : Kind.RUNTIME, 0);
            } finally {
                pending.values().forEach(task -> task.cancel(true));
                timeout.cancel(false);
                RUN_SLOTS.release();
            }
        }

        private void respond(JsonObject message, int id, long deadline) {
            try {
                JsonObject response;
                try {
                    String url = CustomMusicSources.string(message.get("url"));
                    if (url == null || url.length() > 2048) throw new IOException("Invalid custom source URL.");
                    response = handler.request(url, message.get("options"), deadline);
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
        }

        @Override public void close() {
            process.destroyForcibly();
            try {
                if (!process.isAlive() || process.waitFor(WORKER_EXIT_MILLIS, TimeUnit.MILLISECONDS)) deleteWorker(path);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static void deleteWorker(Path path) {
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private static ScriptException scriptError(JsonObject message) {
        try {
            return new ScriptException(Kind.valueOf(message.get("code").getAsString()),
                    Math.clamp(message.get("line").getAsInt(), 0, 262_144));
        } catch (IllegalArgumentException | NullPointerException e) { return new ScriptException(Kind.EXECUTION, 0); }
    }

    private static String updateUrl(String value) {
        if (value == null || value.length() > 1024) return null;
        try { httpUri(value); return value; }
        catch (IOException ignored) { return null; }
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
        if (headers.size() > 24) throw new IOException("Unsupported custom source HTTP options.");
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
            var body = requestBody(opts);
            if (body != null && (!hasContentType || body.contentType().startsWith("multipart/form-data"))) {
                builder.setHeader("Content-Type", body.contentType());
            }
            var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body.bytes())).build();
            var pending = HTTP.sendAsync(request, reply -> HttpResponse.BodySubscribers.limiting(
                    HttpResponse.BodySubscribers.ofByteArray(), MAX_RESPONSE_BYTES));
            HttpResponse<byte[]> reply;
            try { reply = pending.get(remaining(deadline), TimeUnit.NANOSECONDS); }
            catch (ExecutionException | TimeoutException e) { throw new IOException("Custom source HTTP request failed or exceeded its limits."); }
            finally { if (!pending.isDone()) pending.cancel(true); }
            return encodeHttpReply(reply.statusCode(), reply.headers().map(), reply.body());
        } catch (IllegalArgumentException e) { throw new IOException("Invalid custom source HTTP options."); }
    }

    static JsonObject encodeHttpReply(int statusCode, java.util.Map<String, List<String>> headers, byte[] bytes) throws IOException {
        String raw = new String(bytes, StandardCharsets.UTF_8);
        var result = new JsonObject();
        result.addProperty("statusCode", statusCode);
        result.addProperty("statusMessage", "");
        result.addProperty("bytes", bytes.length);
        result.addProperty("raw", Base64.getEncoder().encodeToString(bytes));
        var replyHeaders = new JsonObject();
        headers.forEach((key, values) -> replyHeaders.addProperty(key, String.join(", ", values)));
        result.add("headers", replyHeaders);
        // Keep the existing strict JSON checks. The worker reconstructs body from raw.
        try {
            CustomMusicSources.parse(raw);
            result.addProperty("jsonBody", true);
        } catch (IOException ignored) {
            // Non-JSON and over-complex JSON stay text.
        }
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES - 256) {
            throw new IOException("Custom source HTTP response exceeds its encoded size limit.");
        }
        return result;
    }

    record RequestBody(byte[] bytes, String contentType) {}

    static RequestBody requestBody(JsonObject opts) throws IOException {
        if (opts.has("binaryBody")) {
            return new RequestBody(bodyBytes(CustomMusicSources.string(opts.get("binaryBody"))), "application/octet-stream");
        }
        if (opts.has("body") && !opts.get("body").isJsonNull()) {
            String text = CustomMusicSources.string(opts.get("body"));
            return new RequestBody(boundedBody(text == null ? opts.get("body").toString() : text), "application/json");
        }
        if (opts.has("form") && !opts.get("form").isJsonNull()) {
            var encoded = new StringBuilder();
            for (var pair : CustomMusicSources.object(opts.get("form")).entrySet()) {
                if (!pair.getValue().isJsonPrimitive()) throw new IOException("Invalid custom source HTTP form.");
                if (!encoded.isEmpty()) encoded.append('&');
                encoded.append(URLEncoder.encode(pair.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(pair.getValue().getAsString(), StandardCharsets.UTF_8));
                if (encoded.length() > MAX_BODY_CHARS) throw new IOException("Custom source HTTP body is too large.");
            }
            return new RequestBody(boundedBody(encoded.toString()), "application/x-www-form-urlencoded");
        }
        if (!opts.has("formData") || opts.get("formData").isJsonNull()) return null;
        String boundary = "lx-" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        for (var part : CustomMusicSources.object(opts.get("formData")).entrySet()) {
            String heading = "--" + boundary + "\r\nContent-Disposition: form-data; name=" + multipartName(part.getKey());
            byte[] content;
            if (part.getValue() instanceof JsonObject file) {
                String filename = CustomMusicSources.string(file.get("filename"));
                String type = CustomMusicSources.string(file.get("contentType"));
                if (type == null) type = "application/octet-stream";
                if (!type.matches("[!-~]{1,128}")) throw new IOException("Invalid LX multipart content type.");
                heading += "; filename=" + multipartName(filename == null ? "blob" : filename) + "\r\nContent-Type: " + type;
                content = bodyBytes(CustomMusicSources.string(file.get("binary")));
            } else if (part.getValue().isJsonPrimitive()) content = boundedBody(part.getValue().getAsString());
            else throw new IOException("Invalid LX multipart field.");
            body.writeBytes(boundedBody(heading + "\r\n\r\n"));
            body.writeBytes(content);
            body.writeBytes(new byte[]{13, 10});
            if (body.size() > MAX_BODY_CHARS) throw new IOException("Custom source HTTP body is too large.");
        }
        body.writeBytes(boundedBody("--" + boundary + "--\r\n"));
        if (body.size() > MAX_BODY_CHARS) throw new IOException("Custom source HTTP body is too large.");
        return new RequestBody(body.toByteArray(), "multipart/form-data; boundary=" + boundary);
    }

    private static String multipartName(String name) throws IOException {
        if (name.length() > 200 || name.chars().anyMatch(c -> c < 32 || c == 127)) throw new IOException("Invalid LX multipart name.");
        return "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static byte[] bodyBytes(String encoded) throws IOException {
        if (encoded == null || encoded.length() > 4 * ((MAX_BODY_CHARS + 2) / 3)) throw new IOException("Invalid LX request bytes.");
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length <= MAX_BODY_CHARS) return bytes;
        } catch (IllegalArgumentException ignored) { }
        throw new IOException("Invalid LX request bytes.");
    }

    private static byte[] boundedBody(String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BODY_CHARS) throw new IOException("Custom source HTTP body is too large.");
        return bytes;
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

}
