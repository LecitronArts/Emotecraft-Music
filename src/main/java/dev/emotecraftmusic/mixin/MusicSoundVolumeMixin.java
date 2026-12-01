package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.MusicMod;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.main.emotePlay.instances.EmoteSoundInstance;
import net.minecraft.world.entity.Avatar;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EmoteSoundInstance.class)
abstract class MusicSoundVolumeMixin {
    @Shadow @Final private Avatar avatar;
    @Shadow @Final private OpusSound sound;

    @Inject(method = "getVolume", at = @At("RETURN"), cancellable = true)
    private void adjustMusicVolume(CallbackInfoReturnable<Float> result) {
        float gain = MusicMod.trackGain(avatar, sound);
        if (gain != 1f) result.setReturnValue(result.getReturnValueF() * gain);
    }
}
