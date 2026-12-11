package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.MusicMod;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.sounds.SoundSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SoundEngine.class)
abstract class BackgroundMusicGainMixin {
    // Apply after vanilla's own fades and volume settings, both for active channels and new sounds.
    @Inject(method = "calculateVolume(FLnet/minecraft/sounds/SoundSource;)F", at = @At("RETURN"), cancellable = true)
    private void emusic$duckBackgroundMusic(float volume, SoundSource source, CallbackInfoReturnable<Float> result) {
        if (source != SoundSource.MUSIC) return;
        float gain = MusicMod.backgroundMusicGain();
        if (gain != 1f) result.setReturnValue(result.getReturnValueF() * gain);
    }
}
