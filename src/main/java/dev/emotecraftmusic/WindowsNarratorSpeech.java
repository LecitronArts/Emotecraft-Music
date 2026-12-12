package dev.emotecraftmusic;

import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** The Windows Runtime (OneCore) voice catalog, shared with Narrator's built-in voices. */
final class WindowsNarratorSpeech {
    private static final String KEY = "emotecraft_music.chat_speech.";
    private static final int MAX_CATALOG = 128 * 1024;
    private static final String SCRIPT = """
            $ErrorActionPreference = 'Stop'
            $ProgressPreference = 'SilentlyContinue'
            [Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
            Add-Type -AssemblyName System.Runtime.WindowsRuntime
            $null = [Windows.Media.SpeechSynthesis.SpeechSynthesizer, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
            $voices = [Windows.Media.SpeechSynthesis.SpeechSynthesizer]::AllVoices
            if ($env:EMUSIC_NARRATOR_MODE -eq 'list') {
                $items = @($voices | ForEach-Object { @{ id = $_.Id; name = $_.DisplayName; language = $_.Language } })
                [IO.File]::WriteAllText($env:EMUSIC_SPEECH_WAVE, (ConvertTo-Json -InputObject $items -Compress), [Text.UTF8Encoding]::new($false))
                exit 0
            }
            $message = [Console]::In.ReadToEnd()
            $synthesisType = [Windows.Media.SpeechSynthesis.SpeechSynthesisStream, Windows.Media.SpeechSynthesis, ContentType=WindowsRuntime]
            $speech = [Windows.Media.SpeechSynthesis.SpeechSynthesizer]::new()
            try {
                if ($env:EMUSIC_NARRATOR_VOICE) {
                    $voice = $voices | Where-Object { $_.Id -ceq $env:EMUSIC_NARRATOR_VOICE } | Select-Object -First 1
                    if ($null -eq $voice) { exit 17 }
                    $speech.Voice = $voice
                } elseif ($message -match '[\\u3400-\\u9fff]') {
                    $voice = $voices | Where-Object { $_.Language -eq 'zh-CN' } | Select-Object -First 1
                    if ($null -eq $voice) { $voice = $voices | Where-Object { $_.Language -like 'zh-*' } | Select-Object -First 1 }
                    if ($null -ne $voice) { $speech.Voice = $voice }
                }
                $asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
                    $_.Name -eq 'AsTask' -and $_.IsGenericMethodDefinition -and $_.GetGenericArguments().Length -eq 1 -and
                    $_.GetParameters().Length -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
                } | Select-Object -First 1
                $task = $asTask.MakeGenericMethod($synthesisType).Invoke($null, @($speech.SynthesizeTextToStreamAsync($message)))
                $stream = $task.GetAwaiter().GetResult()
                try {
                    $read = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream)
                    try {
                        $output = [IO.File]::Create($env:EMUSIC_SPEECH_WAVE)
                        try { $read.CopyTo($output) } finally { $output.Dispose() }
                    } finally { $read.Dispose() }
                } finally { $stream.Dispose() }
            } finally { $speech.Dispose() }
            """;

    record Voice(String id, String name, String language) { }

    private WindowsNarratorSpeech() { }

    static boolean validVoiceId(String id) {
        return id.length() <= 512 && id.codePoints().noneMatch(Character::isISOControl);
    }

    static List<Voice> voices() throws IOException, InterruptedException {
        var catalog = Files.createTempFile("emusic-narrator-voices-", ".json");
        try {
            if (ChatSpeech.runScript(SCRIPT, "", catalog, Map.of("EMUSIC_NARRATOR_MODE", "list")) != 0)
                throw new MusicText.Failure(KEY + "narrator_list_failed");
            try (var input = Files.newInputStream(catalog)) {
                byte[] bytes = input.readNBytes(MAX_CATALOG + 1);
                if (bytes.length > MAX_CATALOG) throw new MusicText.Failure(KEY + "narrator_list_failed");
                var entries = JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonArray();
                var result = new ArrayList<Voice>();
                for (var entry : entries) {
                    var item = entry.getAsJsonObject();
                    String id = item.get("id").getAsString();
                    if (!id.isBlank() && validVoiceId(id))
                        result.add(new Voice(id, item.get("name").getAsString(), item.get("language").getAsString()));
                }
                result.sort(Comparator.comparing(Voice::language).thenComparing(Voice::name).thenComparing(Voice::id));
                return List.copyOf(result);
            }
        } catch (MusicText.Failure e) { throw e; }
        catch (IOException | RuntimeException e) { throw new MusicText.Failure(KEY + "narrator_list_failed"); }
        finally { Files.deleteIfExists(catalog); }
    }

    static boolean render(String message, String voice, Path wave) throws IOException, InterruptedException {
        ChatSpeech.validateText(message);
        if (!validVoiceId(voice)) throw new MusicText.Failure(KEY + "narrator_voice_missing");
        try {
            int result = ChatSpeech.runScript(SCRIPT, message, wave,
                    Map.of("EMUSIC_NARRATOR_MODE", "render", "EMUSIC_NARRATOR_VOICE", voice));
            if (result == 17) throw new MusicText.Failure(KEY + "narrator_voice_missing");
            if (result != 0) throw new MusicText.Failure(KEY + "narrator_render_failed");
            return ChatSpeech.hasAudibleSamples(wave);
        } catch (MusicText.Failure e) { throw e; }
        catch (IOException | javax.sound.sampled.UnsupportedAudioFileException | RuntimeException e) {
            throw new MusicText.Failure(KEY + "narrator_render_failed");
        }
    }
}
