package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.MusicMod;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MusicPauseMixin {
    @Inject(method = "runTick", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/DeltaTracker$Timer;updatePauseState(Z)V"))
    private void emusic$syncPauseClock(boolean renderLevel, CallbackInfo ci) {
        MusicMod.syncPauseClock((Minecraft) (Object) this);
    }
}
