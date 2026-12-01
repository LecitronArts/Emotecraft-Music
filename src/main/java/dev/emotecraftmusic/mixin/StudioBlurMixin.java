package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.StudioWindow;
import dev.emotecraftmusic.MusicMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class StudioBlurMixin {
    @Inject(method = "render", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void emusic$hudBackdrop(CallbackInfo ci) {
        MusicMod.renderHudBackdrop((GameRenderer) (Object) this);
    }

    @Inject(method = "processBlurEffect", at = @At("HEAD"), cancellable = true)
    private void emusic$sidebarBackdrop(CallbackInfo ci) {
        if (Minecraft.getInstance().gui.screen() instanceof StudioWindow studio) {
            studio.renderSidebarBackdrop();
            ci.cancel();
        }
    }
}
