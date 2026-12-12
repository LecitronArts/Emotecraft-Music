package dev.emotecraftmusic;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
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

    static boolean supported() {
        Path executable = powershell();
        return executable != null && Files.isRegularFile(executable);
    }

    // True only when the selected Windows voice actually produced a non-silent waveform.
    static boolean render(String message, Path wave) throws IOException, InterruptedException {
        validateText(message);
        try {
            if (runScript(SCRIPT, message, wave, Map.of()) != 0)
                throw new MusicText.Failure("emotecraft_music.chat_speech.render_failed");
            return hasAudibleSamples(wave);
        } catch (MusicText.Failure e) { throw e; }
        catch (IOException | UnsupportedAudioFileException | IllegalArgumentException e) {
            throw new MusicText.Failure(e, "emotecraft_music.chat_speech.render_failed");
        }
    }

    static void validateText(String message) throws IOException {
        if (message.isBlank() || message.length() > MAX_LENGTH)
            throw new MusicText.Failure("emotecraft_music.chat_speech.invalid_text");
    }

    // Only fixed scripts are encoded as commands. The message and voice ID are data, not evaluated as script.
    static int runScript(String script, String message, Path output, Map<String, String> parameters)
            throws IOException, InterruptedException {
        Path executable = powershell();
        if (executable == null || !Files.isRegularFile(executable))
            throw new MusicText.Failure("emotecraft_music.chat_speech.unavailable");
        if (Thread.interrupted()) throw new InterruptedException();
        String command = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        var builder = new ProcessBuilder(executable.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
                "-EncodedCommand", command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().putAll(parameters);
        builder.environment().put("EMUSIC_SPEECH_WAVE", output.toAbsolutePath().toString());
        var process = builder.start();
        try {
            try (var stdin = process.getOutputStream()) { stdin.write(message.getBytes(StandardCharsets.UTF_8)); }
            return process.waitFor(20, TimeUnit.SECONDS) ? process.exitValue() : -1;
        } finally {
            if (process.isAlive()) process.destroyForcibly().onExit().join();
        }
    }

    static boolean hasAudibleSamples(Path wave) throws IOException, UnsupportedAudioFileException {
        try (var audio = AudioSystem.getAudioInputStream(wave.toFile());
             var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, audio)) {
            // WAV headers can exceed 44 bytes even with zero frames. Signed PCM silence is all zero.
            byte[] buffer = new byte[1024 * pcm.getFormat().getFrameSize()];
            for (int count; (count = pcm.read(buffer)) != -1;) {
                for (int i = 0; i < count; i++) {
                    if (buffer[i] != 0) return true;
                }
            }
            return false;
        }
    }
}
