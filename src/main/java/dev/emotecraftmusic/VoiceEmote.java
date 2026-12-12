package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class VoiceEmote {
    static final int RATE = 16_000;
    static final int MAX_SECONDS = 10;
    static final int MAX_SAMPLES = MAX_SECONDS * RATE;
    // The stream packet preserves the animation UUID. A random lower half gives each clip its own ID.
    private static final long VOICE_NAMESPACE = 0x656d766f69634101L;
    private static final int OPUS_RATE = 48_000;

    private VoiceEmote() {}

    static UUID newId() { return new UUID(VOICE_NAMESPACE, UUID.randomUUID().getLeastSignificantBits()); }

    static boolean matches(Animation animation) {
        return animation != null && animation.uuid().getMostSignificantBits() == VOICE_NAMESPACE
                && animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound
                && sound.loopStart() == OpusSound.NO_LOOP && sound.playable() > 0
                && sound.playable() <= (MAX_SECONDS + 1) * OPUS_RATE;
    }

    static float progress(Animation animation, float seconds) {
        var sound = (OpusSound) animation.data().getRaw(SongPacket.OPUS_KEY);
        return Math.clamp(seconds * OPUS_RATE / sound.playable(), 0, 1);
    }

    static PreparedMusic prepare(short[] pcm, FfmpegRuntime ffmpeg) throws IOException, InterruptedException {
        String executable = ffmpeg.executable();
        var raw = Files.createTempFile("emusic-voice-", ".pcm");
        try {
            var opus = Files.createTempFile("emusic-voice-", ".opus");
            try {
                var bytes = ByteBuffer.allocate(pcm.length * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
                bytes.asShortBuffer().put(pcm);
                Files.write(raw, bytes.array());
                var process = new ProcessBuilder(executable, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                        "-f", "s16le", "-ar", Integer.toString(RATE), "-ac", "1", "-i", raw.toString(),
                        "-c:a", "libopus", "-application", "voip", "-b:a", "24k", "-vbr", "off", opus.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try {
                    if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) {
                        throw new IOException("Could not encode voice as Opus");
                    }
                } finally {
                    if (process.isAlive()) process.destroyForcibly().onExit().join();
                }
                return PreparedMusic.decode(MusicTracks.voice(opus));
            } finally { Files.deleteIfExists(opus); }
        } finally { Files.deleteIfExists(raw); }
    }
}
