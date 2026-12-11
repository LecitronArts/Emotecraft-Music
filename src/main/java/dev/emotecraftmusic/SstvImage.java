package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** GUI-thread texture for a scan image or digital photo. */
final class SstvImage {
    private final Identifier id;
    private final int radius;
    private DynamicTexture texture;

    SstvImage(String name) { this(name, 0); }

    SstvImage(String name, int radius) {
        id = Identifier.fromNamespaceAndPath("emotecraft_music", name);
        this.radius = radius;
    }

    void upload(Minecraft client, int[] argb, int start, int end, boolean reset, int width, int height) {
        if (texture != null && (texture.getPixels().getWidth() != width || texture.getPixels().getHeight() != height)) {
            release(client);
        }
        if (texture == null) {
            var image = new NativeImage(width, height, true);
            DynamicTexture next = null;
            try {
                write(image, argb, 0, end);
                clearUnread(image, end);
                next = new DynamicTexture(() -> id.toString(), image);
                client.getTextureManager().register(id, next);
                texture = next;
            } catch (RuntimeException | Error failure) {
                if (next == null) image.close();
                else next.close();
                throw failure;
            }
        } else if (reset || start < end) {
            var pixels = texture.getPixels();
            write(pixels, argb, start, end);
            if (reset) clearUnread(pixels, end);
            texture.upload();
        }
    }

    private void write(NativeImage image, int[] argb, int start, int end) {
        int width = image.getWidth();
        for (int row = start; row < end; row++) {
            for (int col = 0; col < width; col++) {
                image.setPixel(col, row, roundedPixel(image, col, row, argb[row * width + col]));
            }
        }
    }

    private void clearUnread(NativeImage image, int start) {
        int width = image.getWidth(), height = image.getHeight();
        if (start >= height) return;
        image.fillRect(0, start, width, height - start, radius == 0 ? 0 : 0xff222734);
        int radius = pixelRadius(image);
        if (radius == 0) return;
        for (int corner : new int[]{0, height - radius}) {
            for (int row = Math.max(start, corner); row < corner + radius; row++) {
                for (int col = 0; col < radius; col++) {
                    image.setPixel(col, row, roundedPixel(image, col, row, 0xff222734));
                    int other = width - 1 - col;
                    image.setPixel(other, row, roundedPixel(image, other, row, 0xff222734));
                }
            }
        }
    }

    private int roundedPixel(NativeImage image, int x, int y, int argb) {
        int radius = pixelRadius(image);
        if (radius == 0) return argb;
        int dx = radius - Math.min(x, image.getWidth() - 1 - x);
        int dy = radius - Math.min(y, image.getHeight() - 1 - y);
        if (dx <= 0 || dy <= 0) return argb;
        // Smooth the mask across a few source texels before the HUD downsamples the image.
        float feather = Math.max(1, radius / 6f);
        float coverage = Math.clamp((float) (radius + feather / 2 - Math.hypot(dx - .5, dy - .5)) / feather, 0, 1);
        return (argb & 0xffffff) | (Math.round((argb >>> 24) * coverage) << 24);
    }

    private int pixelRadius(NativeImage image) {
        return Math.round(radius * (Math.min(image.getWidth(), image.getHeight()) / (float) SstvTransfer.HEIGHT));
    }

    void draw(GuiGraphicsExtractor g, int x, int y, int width, int height) {
        if (texture == null || width <= 0 || height <= 0) return;
        var pixels = texture.getPixels();
        float scale = Math.min(width / (float) pixels.getWidth(), height / (float) pixels.getHeight());
        int w = Math.max(1, Math.round(pixels.getWidth() * scale));
        int h = Math.max(1, Math.round(pixels.getHeight() * scale));
        StudioSkin.image(g, id, x + (width - w) / 2, y + (height - h) / 2, w, h, FilterMode.LINEAR);
    }

    void release(Minecraft client) {
        if (texture == null) return;
        client.getTextureManager().release(id);
        texture = null;
    }
}
