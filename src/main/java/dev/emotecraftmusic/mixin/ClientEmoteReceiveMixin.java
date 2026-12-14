package dev.emotecraftmusic.mixin;

import com.zigythebird.playeranimcore.animation.Animation;
import dev.emotecraftmusic.MusicMod;
import io.github.kosmx.emotes.main.network.BaseClientNetwork;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

@Mixin(value = BaseClientNetwork.class, remap = false)
abstract class ClientEmoteReceiveMixin {
    @Inject(method = "receivePlayPacket", at = @At("HEAD"), cancellable = true)
    private static void emusic$ignoreLocalEcho(Animation animation, UUID player, float tick, boolean forced,
                                                CallbackInfo callback) {
        if (dev.emotecraftmusic.OpusFileTransfer.receive(animation, player)) {
            callback.cancel();
            return;
        }
        if (MusicMod.isLocalPlaybackEcho(player, animation, forced) || MusicMod.hideRemoteVoice(player, animation)
                || MusicMod.isDuplicateRemoteMusic(player, animation, forced)) {
            callback.cancel();
        }
    }
}
