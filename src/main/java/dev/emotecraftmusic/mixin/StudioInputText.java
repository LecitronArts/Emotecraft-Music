package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.StudioInputFont;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiGraphicsExtractor.class)
abstract class StudioInputText {
    @Inject(method = "text(Lnet/minecraft/client/gui/Font;Ljava/lang/String;IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void emusic$studioString(Font font, String text, int x, int y, int color, boolean shadow, CallbackInfo ci) {
        if (font instanceof StudioInputFont studio) {
            studio.draw((GuiGraphicsExtractor) (Object) this, text, x, y, color);
            ci.cancel();
        }
    }

    @Inject(method = "text(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void emusic$studioFormatted(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow, CallbackInfo ci) {
        if (font instanceof StudioInputFont studio) {
            studio.draw((GuiGraphicsExtractor) (Object) this, text, x, y, color);
            ci.cancel();
        }
    }
}
