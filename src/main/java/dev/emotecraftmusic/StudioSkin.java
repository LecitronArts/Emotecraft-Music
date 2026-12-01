package dev.emotecraftmusic;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.resources.metadata.gui.GuiMetadataSection;
import net.minecraft.client.resources.metadata.gui.GuiSpriteScaling;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3x2f;

import java.util.HashMap;
import java.util.Map;

/** Shared continuous-corner shapes and glyphs, composed in Minecraft's GUI atlas batch. */
final class StudioSkin {
    private static final Map<String, SpriteId> SPRITES = new HashMap<>();
    private static float opacity = 1;

    private StudioSkin() {}

    static float alpha() { return opacity; }

    static float opacity(float value) {
        float previous = opacity;
        opacity = value;
        return previous;
    }

    static int modulate(int color) {
        return (color & 0xffffff) | Math.round((color >>> 24) * opacity) << 24;
    }

    static void window(GuiGraphicsExtractor g, int x, int y, int width, int height) {
        shadow(g, x, y, width, height);
        draw(g, "panel", x, y, width, height);
    }

    static void popover(GuiGraphicsExtractor g, int x, int y, int width, int height) {
        draw(g, "search_history_popover", x, y, width, height);
    }

    static void shadow(GuiGraphicsExtractor g, int x, int y, int width, int height) {
        int padding = 14; // Matches the baked extent around the window silhouette.
        draw(g, "window_shadow", x - padding, y - padding + 4, width + 2 * padding, height + 2 * padding);
    }

    static void control(GuiGraphicsExtractor g, int x, int y, int width, int height, boolean active, boolean filled) {
        draw(g, !active ? "disabled" : filled ? "action" : "outline", x, y, width, height);
    }

    static void draw(GuiGraphicsExtractor g, String name, int x, int y, int width, int height) {
        draw(g, name, x, y, width, height, 1);
    }

    static void draw(GuiGraphicsExtractor g, String name, int x, int y, int width, int height, float alpha) {
        drawTinted(g, name, x, y, width, height, Math.round(255 * alpha) << 24 | 0xffffff);
    }

    static void drawTinted(GuiGraphicsExtractor g, String name, int x, int y, int width, int height, int color) {
        int tint = modulate(color);
        if (width <= 0 || height <= 0 || (tint >>> 24) == 0) return;
        var sprite = g.getSprite(SPRITES.computeIfAbsent(name, key -> new SpriteId(Sheets.GUI_SHEET,
                Identifier.fromNamespaceAndPath("emotecraft_music", "material/" + key))));
        var texture = Minecraft.getInstance().getTextureManager().getTexture(sprite.atlasLocation()).getTextureView();
        var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        var setup = TextureSetup.singleTexture(texture, sampler);
        var contents = sprite.contents();
        var scaling = contents.getAdditionalMetadata(GuiMetadataSection.TYPE).orElse(GuiMetadataSection.DEFAULT).scaling();
        float du = (sprite.getU1() - sprite.getU0()) / contents.width() * .5f;
        float dv = (sprite.getV1() - sprite.getV0()) / contents.height() * .5f;
        float u0 = sprite.getU0() + du, u3 = sprite.getU1() - du;
        float v0 = sprite.getV0() + dv, v3 = sprite.getV1() - dv;
        var pose = new Matrix3x2f(g.pose());
        if (!(scaling instanceof GuiSpriteScaling.NineSlice slice)) {
            blit(g, setup, pose, x, y, x + width, y + height, u0, u3, v0, v3, tint);
            return;
        }
        var border = slice.border();
        int x1 = x + Math.min(border.left(), width / 2), x2 = x + width - Math.min(border.right(), width / 2);
        int y1 = y + Math.min(border.top(), height / 2), y2 = y + height - Math.min(border.bottom(), height / 2);
        float u1 = sprite.getU(border.left() / (float) slice.width()), u2 = sprite.getU(1 - border.right() / (float) slice.width());
        float v1 = sprite.getV(border.top() / (float) slice.height()), v2 = sprite.getV(1 - border.bottom() / (float) slice.height());
        strip(g, setup, pose, x, x1, x2, x + width, y, y1, u0, u1, u2, u3, v0, v1, tint);
        strip(g, setup, pose, x, x1, x2, x + width, y1, y2, u0, u1, u2, u3, v1, v2, tint);
        strip(g, setup, pose, x, x1, x2, x + width, y2, y + height, u0, u1, u2, u3, v2, v3, tint);
    }

    private static void strip(GuiGraphicsExtractor g, TextureSetup setup, Matrix3x2f pose,
                              int x0, int x1, int x2, int x3, int y0, int y1,
                              float u0, float u1, float u2, float u3, float v0, float v1, int tint) {
        if (y0 >= y1) return;
        blit(g, setup, pose, x0, y0, x1, y1, u0, u1, v0, v1, tint);
        blit(g, setup, pose, x1, y0, x2, y1, u1, u2, v0, v1, tint);
        blit(g, setup, pose, x2, y0, x3, y1, u2, u3, v0, v1, tint);
    }

    private static void blit(GuiGraphicsExtractor g, TextureSetup setup, Matrix3x2f pose,
                             int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1, int tint) {
        if (x0 >= x1) return;
        g.guiRenderState.addGuiElement(new BlitRenderState(RenderPipelines.GUI_TEXTURED, setup, pose,
                x0, y0, x1, y1, u0, u1, v0, v1, tint, g.scissorStack.peek()));
    }

    static void image(GuiGraphicsExtractor g, Identifier id, int x, int y, int w, int h, FilterMode filter) {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(id).getTextureView();
        var sampler = RenderSystem.getSamplerCache().getClampToEdge(filter);
        blit(g, TextureSetup.singleTexture(texture, sampler), new Matrix3x2f(g.pose()),
                x, y, x + w, y + h, 0, 1, 0, 1, modulate(0xffffffff));
    }
}
