package dev.emotecraftmusic;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

final class ChatSpeechSmoke {
    private static final byte[] PCM = {1, 0, -1, -1};
    private static final String TEXT = "你好 \"test\"";
    private static final String KEY = "fixture-key";

    public static void main(String[] args) throws Exception {
        var deepSeek = options(ChatSpeechSettings.Backend.DEEPSEEK);
        var doubao = options(ChatSpeechSettings.Backend.DOUBAO);
        var qwen = options(ChatSpeechSettings.Backend.QWEN);
        byte[] wave = new ChatSpeechService((request, limit) -> {
            require(request.uri().toString().equals("https://api.deepseek.com/v1/tools/tts"), "DeepSeek URL");
            require(request.headers().firstValue("Authorization").orElseThrow().equals("Bearer " + KEY), "DeepSeek auth");
            var body = JsonParser.parseString(requestBody(request)).getAsJsonObject();
            require(body.get("text").getAsString().equals(TEXT), "JSON chat text");
            require(body.get("voice_id").getAsString().equals("tide"), "DeepSeek voice");
            require(body.get("format").getAsString().equals("pcm"), "DeepSeek PCM request");
            return PCM;
        }).renderCloud(deepSeek, TEXT, KEY);
        try (var input = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wave))) {
            require(input.getFormat().getSampleRate() == 24000 && input.getFormat().getChannels() == 1, "WAV format");
            require(Arrays.equals(input.readAllBytes(), PCM), "exact PCM");
        }
        require(Arrays.equals(wave, new ChatSpeechService((request, limit) -> {
            require(request.uri().getPath().equals("/api/v3/tts/unidirectional"), "Doubao URL");
            require(request.headers().firstValue("X-Api-Key").orElseThrow().equals(KEY), "Doubao auth");
            require(request.headers().firstValue("X-Api-Resource-Id").orElseThrow().equals("seed-tts-2.0"), "Doubao resource");
            var body = JsonParser.parseString(requestBody(request)).getAsJsonObject().getAsJsonObject("req_params");
            require(body.get("text").getAsString().equals(TEXT) && body.get("speaker").getAsString().equals(doubao.doubaoVoice()), "Doubao payload");
            require(body.getAsJsonObject("audio_params").get("format").getAsString().equals("pcm"), "Doubao PCM request");
            require(body.getAsJsonObject("audio_params").get("speech_rate").getAsInt() == 35, "Doubao configured rate");
            return bytes("{\"code\":0,\"data\":\"AQA=\"}\r\n\n{\"code\":0,\"data\":\"//8=\"}\n{\"code\":20000000,\"data\":null}");
        }).renderCloud(doubao, TEXT, KEY)), "stitched Doubao chunks");
        var azure = options(ChatSpeechSettings.Backend.AZURE);
        require(Arrays.equals(wave, new ChatSpeechService((request, limit) -> {
            require(request.uri().toString().equals("https://eastus.tts.speech.microsoft.com/cognitiveservices/v1"), "Azure regional URL");
            require(request.method().equals("POST") && request.headers().firstValue("Ocp-Apim-Subscription-Key").orElseThrow().equals(KEY), "Azure resource key");
            require(request.headers().firstValue("Content-Type").orElseThrow().equals("application/ssml+xml"), "Azure SSML content type");
            require(request.headers().firstValue("X-Microsoft-OutputFormat").orElseThrow().equals("riff-24khz-16bit-mono-pcm"), "Azure WAV format");
            String body = requestBody(request);
            require(body.contains("xml:lang=\"zh-CN\"") && body.contains("name=\"zh-CN-XiaoxiaoNeural\""), "Azure selected voice and locale");
            require(body.contains("rate=\"+15%\"") && body.contains("你好 &lt;break/&gt; &amp; text"), "Azure rate and escaped chat text");
            return wave;
        }).renderCloud(azure, "你好 <break/> & text", KEY)), "Azure WAV");
        fails("cloud_response", () -> new ChatSpeechService((request, limit) -> bytes("{\"error\":true}"))
                .renderCloud(azure, TEXT, KEY));
        require(!new ChatSpeechSettings.AzureOptions("eastus.example.org", "zh-CN-XiaoxiaoNeural", 0).valid(), "Invalid Azure region");
        require(!new ChatSpeechSettings.AzureOptions("eastus", "zh-CN-\"<break/>", 0).valid(), "Invalid Azure voice ID");
        var qwenLink = "http://dashscope-result-bj.oss-cn-beijing.aliyuncs.com/tts/a.wav?Signature=s%2B1";
        require(Arrays.equals(wave, new ChatSpeechService((request, limit) -> {
            if (request.method().equals("POST")) {
                require(request.uri().getPath().endsWith("/multimodal-generation/generation"), "Qwen URL");
                require(request.uri().getHost().equals("ws-test.ap-southeast-1.maas.aliyuncs.com"), "Qwen selected region");
                require(request.headers().firstValue("Authorization").orElseThrow().equals("Bearer " + KEY), "Qwen auth");
                var body = JsonParser.parseString(requestBody(request)).getAsJsonObject();
                require(body.get("model").getAsString().equals(qwen.qwenModel()), "Qwen model");
                require(body.getAsJsonObject("input").get("voice").getAsString().equals(qwen.qwenVoice()), "Qwen voice");
                return audioUrl(qwenLink);
            }
            require(request.uri().toString().equals("https" + qwenLink.substring(4)), "Qwen signed URL preserved with TLS");
            require(request.headers().firstValue("Authorization").isEmpty(), "No credentials on OSS download");
            return wave;
        }).renderCloud(qwen, TEXT, KEY)), "Qwen WAV");
        require(ChatSpeechService.qwenEndpoint("ws-test", ChatSpeechSettings.QwenRegion.BEIJING).getHost().equals("ws-test.cn-beijing.maas.aliyuncs.com"), "Qwen workspace routing");
        fails("qwen_workspace", () -> ChatSpeechService.qwenEndpoint("ws.evil.com", ChatSpeechSettings.QwenRegion.BEIJING));
        fails("cloud_response", () -> new ChatSpeechService((request, limit) -> bytes("{\"code\":0,\"data\":\"AQA=\"}"))
                .renderCloud(doubao, TEXT, KEY));
        fails("cloud_rejected", () -> new ChatSpeechService((request, limit) -> bytes("{\"code\":45000000}"))
                .renderCloud(doubao, TEXT, KEY));
        fails("cloud_response", () -> new ChatSpeechService((request, limit) -> {
            require(request.method().equals("POST"), "No request to untrusted host");
            return audioUrl("https://dashscope-result-bj.oss-cn-beijing.aliyuncs.com.evil.test/audio.wav");
        }).renderCloud(qwen, TEXT, KEY));
        fails("cloud_response", () -> new ChatSpeechService((request, limit) -> new byte[]{1}).renderCloud(deepSeek, TEXT, KEY));
        fails("missing_key", () -> new ChatSpeechService((request, limit) -> {
            throw new AssertionError("Missing key should not send a request");
        }).renderCloud(deepSeek, TEXT, ""));
        settings(azure);
        transport();
        narrator();
        System.out.println("Chat speech providers, WAV, transport limits and settings passed");
    }

    private static void narrator() throws Exception {
        if (!ChatSpeech.supported()) return;
        var voices = WindowsNarratorSpeech.voices();
        if (voices.isEmpty()) { System.out.println("Windows has no exposed Narrator voices; synthesis test skipped"); return; }
        var wave = Files.createTempFile("emusic-narrator-smoke-", ".wav");
        try {
            require(WindowsNarratorSpeech.render("Windows voice test", "", wave), "Automatic Narrator voice is audible");
            var voice = voices.stream().filter(v -> v.language().startsWith("zh")).findFirst().orElse(voices.getFirst());
            String sample = voice.language().startsWith("zh") ? "你好，这是语音测试。" : "Text to speech test.";
            require(WindowsNarratorSpeech.render(sample, voice.id(), wave), "Explicit Narrator voice is audible");
            fails("narrator_voice_missing", () -> WindowsNarratorSpeech.render(sample, "not-a-system-voice", wave));
            System.out.println("Windows OneCore: " + voices.size() + " voices; generated audible WAV with " + voice.name());
        } finally { Files.deleteIfExists(wave); }
    }

    private static void transport() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/audio", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(PCM);
            }
        });
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/audio");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var audio = HttpRequest.newBuilder(URI.create(base + "/audio")).build();
            require(Arrays.equals(ChatSpeechService.send(audio, 4), PCM), "bounded HTTP response");
            fails("cloud_size", () -> ChatSpeechService.send(audio, 3));
            fails("cloud_rejected", () -> ChatSpeechService.send(HttpRequest.newBuilder(URI.create(base + "/redirect")).build(), 8));
        } finally { server.stop(0); }
    }

    private static void settings(ChatSpeechSettings expected) throws Exception {
        var dir = Files.createTempDirectory("speech-settings-smoke-");
        var config = dir.resolve("speech.properties");
        var legacy = dir.resolve("enabled");
        try {
            require(!ChatSpeechSettings.load(config, legacy).enabled(), "Speech default off");
            Files.createFile(legacy);
            require(ChatSpeechSettings.load(config, legacy).equals(ChatSpeechSettings.DEFAULT.withEnabled(true)), "Legacy preference");
            expected.save(config);
            require(ChatSpeechSettings.load(config, legacy).equals(expected), "Settings round trip");
            expected.withEnabled(false).save(config);
            require(!ChatSpeechSettings.load(config, legacy).enabled(), "Saved off overrides legacy marker");
            if (System.getProperty("os.name").startsWith("Windows")) {
                var saved = Files.readString(config);
                require(saved.contains("key=dpapi\\:") && !saved.contains("fixture-only"), "Windows encrypts all key values");
            } else {
                require(Files.getPosixFilePermissions(config).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),
                        "POSIX credentials file is owner-readable and writable only");
            }
            require(!expected.toString().contains("fixture-only"), "Settings diagnostics redact credentials");
            ChatSpeechSettings.DEFAULT.save(config);
            require(!Files.readString(config).contains(".key="), "Cleared keys are removed from disk");
        } finally { Files.deleteIfExists(config); Files.deleteIfExists(legacy); Files.deleteIfExists(dir); }
    }

    private static ChatSpeechSettings options(ChatSpeechSettings.Backend backend) {
        return new ChatSpeechSettings(true, backend, "zh_female_vv_uranus_bigtts", "seed-tts-2.0", "tide", "Cherry", "qwen3-tts-flash", 35,
                ChatSpeechSettings.QwenRegion.SINGAPORE, "ws-test",
                new ChatSpeechSettings.AzureOptions("eastus", "zh-CN-XiaoxiaoNeural", 15), "fixture-windows-voice",
                new ChatSpeechSettings.Credentials("doubao-fixture-only", "deepseek-fixture-only", "qwen-fixture-only", "azure-fixture-only"));
    }

    private static byte[] audioUrl(String url) { return bytes("{\"output\":{\"audio\":{\"url\":\"" + url + "\"}}}"); }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static String requestBody(HttpRequest request) throws IOException, InterruptedException {
        var result = new CompletableFuture<String>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) { while (item.hasRemaining()) bytes.write(item.get()); }
            @Override public void onError(Throwable error) { result.completeExceptionally(error); }
            @Override public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
        });
        try { return result.get(2, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) { throw new IOException(e); }
    }

    private static void fails(String key, Attempt call) throws Exception {
        try { call.run(); }
        catch (MusicText.Failure e) {
            require(e.getMessage().equals("emotecraft_music.chat_speech." + key), "Expected failure " + key + ", got " + e.getMessage());
            return;
        }
        throw new AssertionError("Expected failure " + key);
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    @FunctionalInterface private interface Attempt { void run() throws Exception; }
}
