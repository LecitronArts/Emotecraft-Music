package dev.emotecraftmusic;

import dev.emotecraftmusic.mixin.FontAccessor;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;

/** Keeps vanilla editing, keyboard navigation and IME on the same metrics as NanoVG. */
public final class StudioInputFont extends Font {
    static final int CENTER_OFFSET = 4;

    StudioInputFont(Font original) {
        super(((FontAccessor) original).emusic$getProvider());
    }

    @Override public int width(String value) {
        return Math.round(StudioNanoVG.get().width(value, StudioNanoVG.BODY));
    }

    @Override public int width(FormattedText value) { return width(value.getString()); }
    @Override public int width(FormattedCharSequence value) { return width(flatten(value)); }
    @Override public String plainSubstrByWidth(String value, int width) { return plainSubstrByWidth(value, width, false); }
    @Override public String plainSubstrByWidth(String value, int width, boolean reverse) {
        return StudioNanoVG.get().prefix(value, width, StudioNanoVG.BODY, reverse);
    }

    public int selectionColor() {
        return StudioSkin.modulate(0x40d95879);
    }

    public void draw(GuiGraphicsExtractor g, String value, int x, int y, int color) {
        if (value == null) return;
        StudioNanoVG.get().draw(g, value, x, y + CENTER_OFFSET + 0.5f, color, StudioNanoVG.BODY);
    }

    public void draw(GuiGraphicsExtractor g, FormattedCharSequence value, int x, int y, int color) {
        var run = new StringBuilder();
        int[] current = {color};
        float[] left = {x};
        var type = StudioNanoVG.get();
        value.accept((index, style, cp) -> {
            int next = style.getColor() == null ? color : (color & 0xff000000) | style.getColor().getValue();
            if (next != current[0] && !run.isEmpty()) {
                String part = run.toString();
                type.draw(g, part, left[0], y + CENTER_OFFSET + 0.5f, current[0], StudioNanoVG.BODY);
                left[0] += type.width(part, StudioNanoVG.BODY);
                run.setLength(0);
            }
            current[0] = next;
            run.appendCodePoint(cp);
            return true;
        });
        type.draw(g, run.toString(), left[0], y + CENTER_OFFSET + 0.5f, current[0], StudioNanoVG.BODY);
    }

    private static String flatten(FormattedCharSequence value) {
        var text = new StringBuilder();
        value.accept((index, style, cp) -> { text.appendCodePoint(cp); return true; });
        return text.toString();
    }
}
