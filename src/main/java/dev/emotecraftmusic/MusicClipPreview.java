package dev.emotecraftmusic;

import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.main.emotePlay.PcmAudioStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractSoundInstance;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.client.sounds.SoundBufferLibrary;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.valueproviders.ConstantFloat;

import java.util.concurrent.CompletableFuture;

/** Uses a dedicated local sound instance without entering Emotecraft's playback state. */
final class MusicClipPreview extends AbstractSoundInstance {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("emotecraft_music", "clip_preview");
    private static final Sound STREAM = new Sound(ID, ConstantFloat.of(1), ConstantFloat.of(1),
            1, Sound.Type.FILE, true, false, 0);
    private final OpusSound opus;
    private volatile boolean stopped;

    private MusicClipPreview(OpusSound opus) {
        super(ID, SoundSource.PLAYERS, SoundInstance.createUnseededRandom());
        this.opus = opus;
        relative = true;
        attenuation = Attenuation.NONE;
        volume = MusicControls.volume();
    }

    static Runnable play(Minecraft client, OpusSound opus) throws java.io.IOException {
        var preview = new MusicClipPreview(opus);
        var manager = client.getSoundManager();
        if (manager.play(preview) == net.minecraft.client.sounds.SoundEngine.PlayResult.NOT_STARTED) {
            throw new MusicText.Failure("emotecraft_music.clip.preview_failed");
        }
        return () -> {
            preview.stopped = true;
            manager.stop(preview);
        };
    }

    @Override public WeighedSoundEvents getOrResolve(SoundManager manager) {
        sound = STREAM;
        soundEvent = new WeighedSoundEvents(ID, null);
        soundEvent.addSound(STREAM);
        return soundEvent;
    }

    @Override public CompletableFuture<AudioStream> getAudioStream(SoundBufferLibrary library, Identifier id, boolean looping) {
        return opus.decoded(() -> stopped).thenApply(decoded ->
                new PcmAudioStream(decoded.samples(), 0, OpusSound.NO_LOOP));
    }
}
