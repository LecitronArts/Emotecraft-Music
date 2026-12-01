package dev.emotecraftmusic.mixin;

import com.zigythebird.playeranimcore.animation.Animation;
import dev.emotecraftmusic.MusicMod;
import io.github.kosmx.emotes.main.network.ClientEmotePlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = ClientEmotePlay.class, remap = false)
abstract class ClientEmotePlayMixin {
    @Inject(method = "clientStartLocalEmote(Lcom/zigythebird/playeranimcore/animation/Animation;F)Z", at = @At("HEAD"), cancellable = true)
    private static void emusic$confirmSwitch(Animation animation, float tick, CallbackInfoReturnable<Boolean> callback) {
        if (MusicMod.deferEmote(animation, tick)) callback.setReturnValue(false);
    }
}
