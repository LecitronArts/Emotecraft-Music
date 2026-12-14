package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.OpusFileTransfer;
import io.github.kosmx.emotes.main.emotePlay.EmotePlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps file-transfer animations from creating an audio instance after extraction. */
@Mixin(value = EmotePlayer.class, remap = false)
abstract class OpusFileTransferSoundMixin {
    @Inject(method = "startSound", at = @At("HEAD"), cancellable = true)
    private void emusic$skipFileTransferSound(CallbackInfo callback) {
        var controller = (EmotePlayer) (Object) this;
        if (OpusFileTransfer.matches(controller.getCurrentAnimationInstance())) callback.cancel();
    }
}
