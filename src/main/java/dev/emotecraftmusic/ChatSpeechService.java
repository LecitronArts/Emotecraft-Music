package dev.emotecraftmusic;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A provider returns one complete WAV, independent of Minecraft playback or FFmpeg. */
final class ChatSpeechService {
    private static final String KEY = "emotecraft_music.chat_speech.";
    private static final int MAX_AUDIO = 8 * 1024 * 1024, MAX_CHUNKS = 12 * 1024 * 1024, MAX_JSON = 128 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Gson JSON = new Gson();
    private static final URI DOUBAO = URI.create("https://openspeech.bytedance.com/api/v3/tts/unidirectional");
    private static final URI DEEPSEEK = URI.create("https://api.deepseek.com/v1/tools/tts");
    private static final String QWEN_PATH = "/api/v1/services/aigc/multimodal-generation/generation";
    private static final URI QWEN = URI.create("https://dashscope-intl.aliyuncs.com" + QWEN_PATH);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    static final ChatSpeechService DEFAULT = new ChatSpeechService(ChatSpeechService::send);

    @FunctionalInterface interface Transport {
        byte[] exchange(HttpRequest request, int limit) throws IOException, InterruptedException;
    }
    @FunctionalInterface private interface Provider {
        byte[] render(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException;
    }

    private final Transport transport;
    private final Map<ChatSpeechSettings.Backend, Provider> providers;

    ChatSpeechService(Transport transport) {
        this.transport = transport;
        providers = Map.of(ChatSpeechSettings.Backend.DOUBAO, this::doubao,
                ChatSpeechSettings.Backend.DEEPSEEK, this::deepSeek, ChatSpeechSettings.Backend.QWEN, this::qwen,
                ChatSpeechSettings.Backend.AZURE, this::azure);
    }

    boolean render(ChatSpeechSettings settings, String message, Path target) throws IOException, InterruptedException {
        if (settings.backend() == ChatSpeechSettings.Backend.LOCAL) return ChatSpeech.render(message, target);
        if (settings.backend() == ChatSpeechSettings.Backend.NARRATOR)
            return WindowsNarratorSpeech.render(message, settings.narratorVoice(), target);
        byte[] wave = renderCloud(settings, message, settings.credentials().forBackend(settings.backend()));
        Files.write(target, wave);
        try { return ChatSpeech.hasAudibleSamples(target); }
        catch (javax.sound.sampled.UnsupportedAudioFileException | IllegalArgumentException e) {
            throw failure("cloud_response");
        }
    }

    byte[] renderCloud(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException {
        if (message.isBlank() || message.length() > 256) throw failure("invalid_text");
        var provider = providers.get(settings.backend());
        if (provider == null || !settings.valid()) throw failure("invalid_settings");
        if (key.isBlank()) throw failure("missing_key");
        try { return provider.render(settings, message, key); }
        catch (MusicText.Failure e) { throw e; }
        catch (IOException e) { throw failure("cloud_network"); }
        catch (RuntimeException e) { throw failure("cloud_response"); }
    }

    private byte[] doubao(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException {
        var request = post(DOUBAO, Map.of("user", Map.of("uid", "emotecraft-music"), "req_params", Map.of(
                "text", message, "speaker", settings.doubaoVoice(), "audio_params", Map.of("format", "pcm", "sample_rate", 24000, "speech_rate", settings.doubaoRate()))))
                .header("X-Api-Key", key).header("X-Api-Resource-Id", settings.doubaoResource())
                .header("X-Api-Request-Id", UUID.randomUUID().toString()).build();
        byte[] body = transport.exchange(request, MAX_CHUNKS);
        var pcm = new ByteArrayOutputStream();
        boolean finished = false;
        for (String line : new String(body, StandardCharsets.UTF_8).split("\\R")) {
            if (line.isBlank()) continue;
            JsonObject event = object(line);
            int code = event.get("code").getAsInt();
            if (code == 20000000) { finished = true; break; }
            if (code != 0) throw failure("cloud_rejected");
            if (event.has("data") && !event.get("data").isJsonNull()) {
                byte[] chunk = Base64.getDecoder().decode(event.get("data").getAsString());
                if (chunk.length > MAX_AUDIO - pcm.size()) throw failure("cloud_size");
                pcm.writeBytes(chunk);
            }
        }
        if (!finished) throw failure("cloud_response");
        return pcmWave(pcm.toByteArray());
    }

    private byte[] deepSeek(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException {
        var request = post(DEEPSEEK, Map.of("text", message, "voice_id", settings.deepSeekVoice(), "format", "pcm"))
                .header("Authorization", "Bearer " + key).build();
        return pcmWave(transport.exchange(request, MAX_AUDIO));
    }

    private byte[] qwen(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException {
        var request = post(qwenEndpoint(settings.qwenWorkspace(), settings.qwenRegion()), Map.of("model", settings.qwenModel(), "input", Map.of("text", message,
                "voice", settings.qwenVoice(), "language_type", "Auto")))
                .header("Authorization", "Bearer " + key).build();
        var response = object(new String(transport.exchange(request, MAX_JSON), StandardCharsets.UTF_8));
        if (response.has("code") && !response.get("code").isJsonNull() && !response.get("code").getAsString().isBlank())
            throw failure("cloud_rejected");
        URI audio = URI.create(response.getAsJsonObject("output").getAsJsonObject("audio").get("url").getAsString());
        String host = audio.getHost();
        if (host == null || !host.matches("dashscope-result[a-z0-9-]*\\.oss-[a-z0-9-]+\\.aliyuncs\\.com")
                || audio.getRawUserInfo() != null || audio.getPort() != -1 || audio.getRawFragment() != null
                || !("http".equals(audio.getScheme()) || "https".equals(audio.getScheme()))) throw failure("cloud_response");
        // Some API responses include an HTTP OSS URL. Keep its signed path/query, but always download over HTTPS.
        URI secure = URI.create("https" + audio.toString().substring(audio.getScheme().length()));
        return checkedWave(transport.exchange(HttpRequest.newBuilder(secure).timeout(TIMEOUT).GET().build(), MAX_AUDIO));
    }

    private byte[] azure(ChatSpeechSettings settings, String message, String key) throws IOException, InterruptedException {
        var options = settings.azure();
        if (message.codePoints().anyMatch(cp -> cp < 0x20 && cp != '\t' && cp != '\r' && cp != '\n'
                || cp >= 0xd800 && cp <= 0xdfff || cp == 0xfffe || cp == 0xffff)) throw failure("invalid_text");
        String text = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String rate = (options.rate() >= 0 ? "+" : "") + options.rate() + "%";
        String ssml = """
                <speak version="1.0" xmlns="http://www.w3.org/2001/10/synthesis" xml:lang="%s"><voice name="%s"><prosody rate="%s">%s</prosody></voice></speak>"""
                .formatted(options.locale(), options.voice(), rate, text);
        // Region is a single validated DNS label. Do not accept arbitrary endpoints or redirects for the resource key.
        URI endpoint = URI.create("https://" + options.region() + ".tts.speech.microsoft.com/cognitiveservices/v1");
        var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                .header("Ocp-Apim-Subscription-Key", key)
                .header("Content-Type", "application/ssml+xml")
                .header("X-Microsoft-OutputFormat", "riff-24khz-16bit-mono-pcm")
                .header("User-Agent", "Emotecraft-Music")
                .POST(HttpRequest.BodyPublishers.ofString(ssml, StandardCharsets.UTF_8)).build();
        return checkedWave(transport.exchange(request, MAX_AUDIO));
    }

    private static byte[] checkedWave(byte[] wave) throws IOException {
        if (wave.length < 44 || !ascii(wave, 0, "RIFF") || !ascii(wave, 8, "WAVE")) throw failure("cloud_response");
        return wave;
    }

    static URI qwenEndpoint(String workspace, ChatSpeechSettings.QwenRegion region) throws IOException {
        if (region == ChatSpeechSettings.QwenRegion.PUBLIC) return QWEN;
        if (!workspace.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) throw failure("qwen_workspace");
        String location = region == ChatSpeechSettings.QwenRegion.BEIJING ? "cn-beijing" : "ap-southeast-1";
        return URI.create("https://" + workspace + "." + location + ".maas.aliyuncs.com" + QWEN_PATH);
    }

    private static JsonObject object(String data) { return JsonParser.parseString(data).getAsJsonObject(); }

    private static HttpRequest.Builder post(URI uri, Map<String, ?> data) {
        return HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(data), StandardCharsets.UTF_8));
    }

    private static byte[] pcmWave(byte[] pcm) throws IOException {
        if (pcm.length == 0 || (pcm.length & 1) != 0) throw failure("cloud_response");
        var wav = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + pcm.length).putInt(0x45564157).putInt(0x20746d66)
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(24000).putInt(48000)
                .putShort((short) 2).putShort((short) 16).putInt(0x61746164).putInt(pcm.length).put(pcm);
        return wav.array();
    }

    private static boolean ascii(byte[] bytes, int offset, String tag) {
        for (int i = 0; i < tag.length(); i++) if (bytes[offset + i] != tag.charAt(i)) return false;
        return true;
    }

    private static MusicText.Failure failure(String key) { return new MusicText.Failure(KEY + key); }

    static byte[] send(HttpRequest request, int limit) throws IOException, InterruptedException {
        var pending = HTTP.sendAsync(request, info -> {
            if (info.statusCode() != 200) return new BoundedBody(limit, "cloud_rejected");
            if (request.uri().equals(DEEPSEEK)) {
                String type = info.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
                if (!type.equalsIgnoreCase("audio/pcm")) return new BoundedBody(limit, "cloud_response");
            }
            return new BoundedBody(limit, null);
        });
        try { return pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).body(); }
        catch (ExecutionException e) {
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof MusicText.Failure failure) throw failure;
            }
            throw failure("cloud_network");
        } catch (TimeoutException e) {
            throw failure("cloud_network");
        } finally { if (!pending.isDone()) pending.cancel(true); }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        private final String rejection;
        private Flow.Subscription subscription;

        BoundedBody(int limit, String rejection) { this.limit = limit; this.rejection = rejection; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (rejection != null) stop(rejection);
            else subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> items) {
            for (var item : items) {
                if (item.remaining() > limit - bytes.size()) { stop("cloud_size"); return; }
                byte[] part = new byte[item.remaining()];
                item.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        private void stop(String key) {
            result.completeExceptionally(failure(key));
            subscription.cancel();
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
