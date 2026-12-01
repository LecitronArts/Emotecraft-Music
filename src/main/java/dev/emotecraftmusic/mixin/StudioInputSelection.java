package dev.emotecraftmusic.mixin;

import dev.emotecraftmusic.StudioInputFont;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(EditBox.class)
abstract class StudioInputSelection {
    @Shadow @Final private Font font;

    @Redirect(method = "extractWidgetRenderState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;textHighlight(IIIIZ)V"))
    private void emusic$studioSelection(GuiGraphicsExtractor graphics, int left, int top, int right, int bottom, boolean invert) {
        if (font instanceof StudioInputFont studio) {
            graphics.fill(Math.min(left, right), top, Math.max(left, right), bottom, studio.selectionColor());
        } else {
            graphics.textHighlight(left, top, right, bottom, invert);
        }
    }
}
