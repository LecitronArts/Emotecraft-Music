package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.MusicMod;
import io.github.kosmx.emotes.main.EmoteHolder;
import net.minecraft.client.player.AbstractClientPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = EmoteHolder.class, remap = false)
abstract class EmoteHolderMixin {
    @Inject(method = "canRunEmote", at = @At("HEAD"), cancellable = true)
    private static void emusic$allowMovement(AbstractClientPlayer player, CallbackInfoReturnable<Boolean> callback) {
        if (MusicMod.ownsPlayback(player)) callback.setReturnValue(true);
    }
}
