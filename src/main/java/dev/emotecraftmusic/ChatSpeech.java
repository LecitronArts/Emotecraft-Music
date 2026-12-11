package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Renders local Windows speech without sending chat text to a shell or a service. */
final class ChatSpeech {
    private static final int MAX_LENGTH = 256;
    private static final String SCRIPT = """
            $ErrorActionPreference = 'Stop'
            [Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
            $message = [Console]::In.ReadToEnd()
            Add-Type -AssemblyName System.Speech
            $speech = [System.Speech.Synthesis.SpeechSynthesizer]::new()
            try {
                if ($message -match '[\\u3400-\\u9fff]') {
                    $voice = $speech.GetInstalledVoices() | Where-Object {
                        $_.Enabled -and $_.VoiceInfo.Culture.TwoLetterISOLanguageName -eq 'zh'
                    } | Select-Object -First 1
                    if ($null -ne $voice) { $speech.SelectVoice($voice.VoiceInfo.Name) }
                }
                $speech.SetOutputToWaveFile($env:EMUSIC_SPEECH_WAVE)
                $speech.Speak($message)
            } finally {
                $speech.Dispose()
            }
            """;

    private ChatSpeech() {}

    private static Path powershell() {
        String windows = System.getenv("SystemRoot");
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows") && windows != null
                ? Path.of(windows, "System32", "WindowsPowerShell", "v1.0", "powershell.exe") : null;
    }

    static boolean hasSpeakableText(String message) {
        // Punctuation and standalone symbols can produce a WAV header with no samples.
        return message.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    static boolean supported() {
        Path executable = powershell();
        return executable != null && Files.isRegularFile(executable);
    }

    static void render(String message, Path wave) throws IOException, InterruptedException {
        Path executable = powershell();
        if (executable == null || !Files.isRegularFile(executable)) {
            throw new MusicText.Failure("emotecraft_music.chat_speech.unavailable");
        }
        if (message.isBlank() || message.length() > MAX_LENGTH) {
            throw new MusicText.Failure("emotecraft_music.chat_speech.invalid_text");
        }
        if (Thread.interrupted()) throw new InterruptedException();
        // Encode the fixed script only. The message is plain UTF-8 on stdin and Speak treats it as text.
        String command = Base64.getEncoder().encodeToString(SCRIPT.getBytes(StandardCharsets.UTF_16LE));
        var builder = new ProcessBuilder(executable.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
                "-EncodedCommand", command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("EMUSIC_SPEECH_WAVE", wave.toAbsolutePath().toString());
        try {
            var process = builder.start();
            try {
                try (var stdin = process.getOutputStream()) {
                    stdin.write(message.getBytes(StandardCharsets.UTF_8));
                }
                if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(wave) <= 44) {
                    throw new MusicText.Failure("emotecraft_music.chat_speech.render_failed");
                }
            } finally {
                if (process.isAlive()) process.destroyForcibly().onExit().join();
            }
        } catch (MusicText.Failure e) {
            throw e;
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.chat_speech.render_failed");
        }
    }
}
