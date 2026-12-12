package dev.emotecraftmusic;

import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.platform.win32.WinCrypt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;

record ChatSpeechSettings(boolean enabled, Backend backend, String doubaoVoice, String doubaoResource,
                          String deepSeekVoice, String qwenVoice, String qwenModel, int doubaoRate,
                          QwenRegion qwenRegion, String qwenWorkspace, AzureOptions azure, String narratorVoice, Credentials credentials) {
    enum Backend {
        LOCAL, NARRATOR, DOUBAO, DEEPSEEK, QWEN, AZURE;
        String id() { return name().toLowerCase(Locale.ROOT); }
        boolean cloud() { return this != LOCAL && this != NARRATOR; }
    }

    enum QwenRegion {
        PUBLIC, BEIJING, SINGAPORE;
        String id() { return name().toLowerCase(Locale.ROOT); }
    }

    record AzureOptions(String region, String voice, int rate) {
        static final AzureOptions DEFAULT = new AzureOptions("", "zh-CN-XiaoxiaoNeural", 0);

        boolean valid() {
            return region.matches("[a-z][a-z0-9]{1,39}") && locale() != null && rate >= -50 && rate <= 100;
        }

        String locale() {
            var match = LOCALE_AND_VOICE.matcher(voice);
            return match.matches() ? match.group(1) : null;
        }

        private static final java.util.regex.Pattern LOCALE_AND_VOICE = java.util.regex.Pattern.compile(
                "([a-z]{2,3}(?:-[A-Z][a-z]{3})?-(?:[A-Z]{2}|[0-9]{3}))-[A-Za-z0-9-]{1,72}");
    }

    record Credentials(String doubao, String deepSeek, String qwen, String azure) {
        static final Credentials EMPTY = new Credentials("", "", "", "");

        String forBackend(Backend backend) {
            return switch (backend) {
                case LOCAL, NARRATOR -> "";
                case DOUBAO -> doubao;
                case DEEPSEEK -> deepSeek;
                case QWEN -> qwen;
                case AZURE -> azure;
            };
        }

        Credentials with(Backend backend, String key) {
            return switch (backend) {
                case LOCAL, NARRATOR -> this;
                case DOUBAO -> new Credentials(key, deepSeek, qwen, azure);
                case DEEPSEEK -> new Credentials(doubao, key, qwen, azure);
                case QWEN -> new Credentials(doubao, deepSeek, key, azure);
                case AZURE -> new Credentials(doubao, deepSeek, qwen, key);
            };
        }

        boolean valid() { return validKey(doubao) && validKey(deepSeek) && validKey(qwen) && validKey(azure); }
        private static boolean validKey(String key) { return key.matches("[!-~]{0,512}"); }
        @Override public String toString() { return "Credentials[redacted]"; }
    }

    static final ChatSpeechSettings DEFAULT = new ChatSpeechSettings(false, Backend.LOCAL,
            "zh_female_vv_uranus_bigtts", "seed-tts-2.0", "stella", "Cherry", "qwen3-tts-flash",
            0, QwenRegion.PUBLIC, "", AzureOptions.DEFAULT, "", Credentials.EMPTY);

    ChatSpeechSettings withEnabled(boolean value) {
        return new ChatSpeechSettings(value, backend, doubaoVoice, doubaoResource, deepSeekVoice, qwenVoice, qwenModel,
                doubaoRate, qwenRegion, qwenWorkspace, azure, narratorVoice, credentials);
    }

    boolean valid() {
        return credentials.valid() && WindowsNarratorSpeech.validVoiceId(narratorVoice) && identifier(doubaoVoice) && identifier(doubaoResource)
                && doubaoRate >= -50 && doubaoRate <= 100 && ("stella".equals(deepSeekVoice) || "tide".equals(deepSeekVoice))
                && identifier(qwenVoice) && identifier(qwenModel) && (backend != Backend.AZURE || azure.valid())
                && (qwenWorkspace.isEmpty() ? !(backend == Backend.QWEN && qwenRegion != QwenRegion.PUBLIC)
                        : qwenWorkspace.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"));
    }

    private static boolean identifier(String value) { return value.matches("[A-Za-z0-9_.-]{1,100}"); }

    static ChatSpeechSettings load(Path path, Path legacy) throws IOException {
        if (!Files.isRegularFile(path)) return DEFAULT.withEnabled(Files.isRegularFile(legacy));
        var p = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            p.load(reader);
            var result = new ChatSpeechSettings(Boolean.parseBoolean(p.getProperty("enabled", "false")),
                    Backend.valueOf(p.getProperty("backend", "LOCAL")),
                    p.getProperty("doubao.voice", DEFAULT.doubaoVoice), p.getProperty("doubao.resource", DEFAULT.doubaoResource),
                    p.getProperty("deepseek.voice", DEFAULT.deepSeekVoice), p.getProperty("qwen.voice", DEFAULT.qwenVoice),
                    p.getProperty("qwen.model", DEFAULT.qwenModel), Integer.parseInt(p.getProperty("doubao.rate", "0")),
                    QwenRegion.valueOf(p.getProperty("qwen.region", "PUBLIC")), p.getProperty("qwen.workspace", ""),
                    new AzureOptions(p.getProperty("azure.region", AzureOptions.DEFAULT.region()),
                            p.getProperty("azure.voice", AzureOptions.DEFAULT.voice()), Integer.parseInt(p.getProperty("azure.rate", "0"))),
                    p.getProperty("narrator.voice", ""),
                    new Credentials(readKey(p, Backend.DOUBAO), readKey(p, Backend.DEEPSEEK), readKey(p, Backend.QWEN), readKey(p, Backend.AZURE)));
            if (result.valid()) return result;
        } catch (IllegalArgumentException ignored) { }
        throw new IOException("Invalid chat speech configuration");
    }

    void save(Path path) throws IOException {
        if (!valid()) throw new IOException("Invalid chat speech configuration");
        var p = new Properties();
        p.setProperty("enabled", Boolean.toString(enabled));
        p.setProperty("backend", backend.name());
        p.setProperty("doubao.voice", doubaoVoice);
        p.setProperty("doubao.resource", doubaoResource);
        p.setProperty("doubao.rate", Integer.toString(doubaoRate));
        p.setProperty("deepseek.voice", deepSeekVoice);
        p.setProperty("qwen.voice", qwenVoice);
        p.setProperty("qwen.model", qwenModel);
        p.setProperty("qwen.region", qwenRegion.name());
        p.setProperty("qwen.workspace", qwenWorkspace);
        p.setProperty("azure.region", azure.region());
        p.setProperty("azure.voice", azure.voice());
        p.setProperty("azure.rate", Integer.toString(azure.rate()));
        p.setProperty("narrator.voice", narratorVoice);
        Files.createDirectories(path.getParent());
        boolean posix = Files.getFileStore(path.getParent()).supportsFileAttributeView("posix");
        for (var provider : Backend.values()) {
            String key = credentials.forBackend(provider);
            if (!key.isEmpty()) p.setProperty(provider.id() + ".key", protect(key, posix));
        }
        var temporary = posix ? Files.createTempFile(path.getParent(), "chat-speech-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(path.getParent(), "chat-speech-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) { p.store(writer, "Emotecraft Music private chat speech settings"); }
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static boolean windows() { return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"); }

    private static String protect(String key, boolean posix) throws IOException {
        if (!windows()) {
            if (!posix) throw new IOException("Cannot protect the chat speech settings file");
            return "local:" + key;
        }
        byte[] plain = key.getBytes(StandardCharsets.US_ASCII);
        try {
            return "dpapi:" + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(plain, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN));
        } catch (RuntimeException | LinkageError e) { throw new IOException("Could not protect chat speech credentials"); }
        finally { Arrays.fill(plain, (byte) 0); }
    }

    private static String readKey(Properties p, Backend backend) throws IOException {
        String value = p.getProperty(backend.id() + ".key", "");
        if (value.isEmpty()) return "";
        if (value.startsWith("local:") && !windows()) return value.substring(6);
        if (!value.startsWith("dpapi:") || !windows()) throw new IOException("Unsupported chat speech credential format");
        try {
            byte[] plain = Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(value.substring(6)), WinCrypt.CRYPTPROTECT_UI_FORBIDDEN);
            try { return new String(plain, StandardCharsets.US_ASCII); }
            finally { Arrays.fill(plain, (byte) 0); }
        } catch (RuntimeException | LinkageError e) { throw new IOException("Could not read chat speech credentials"); }
    }
}
