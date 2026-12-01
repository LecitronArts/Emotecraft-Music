package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import java.util.Objects;

/** Studio-styled action hint, anchored to the control rather than the cursor. */
final class StudioTooltip {
    private static final long HOVER_DELAY = 320_000_000L;
    private static final long REVEAL_TIME = 120_000_000L;
    private static final int MARGIN = 4, GAP = 5, PAD_X = 6, HEIGHT = 15;
    private static final int MAX_WIDTH = 160;
    private static final int INK = 0xfffaf6f8;

    record Anchor(AbstractWidget widget, Component label, int x, int y, int width, int height, boolean keyboard, boolean preferBelow) {
        static Anchor of(AbstractWidget widget, Component label, boolean keyboard) {
            return new Anchor(widget, label, widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight(), keyboard, false);
        }
    }

    private Anchor target;
    private long entered;

    void extract(GuiGraphicsExtractor g, Anchor next) {
        long now = System.nanoTime();
        if (!Objects.equals(target, next)) {
            target = next;
            entered = now;
        }
        if (target == null) return;

        long age = now - entered - (target.keyboard() ? 0 : HOVER_DELAY);
        if (age < 0) return;
        float alpha = StudioMotion.reduced() ? 1 : StudioMotion.ease(Math.min(1, age / (float) REVEAL_TIME));
        if (alpha <= 0) return;

        int maxWidth = Math.min(MAX_WIDTH, g.guiWidth() - 2 * MARGIN);
        if (maxWidth <= 2 * PAD_X) return;
        var type = StudioNanoVG.get();
        int size = StudioNanoVG.SMALL;
        String label = target.label().getString();
        if (label.isBlank()) return;

        // StudioWindow translates its contents vertically during open/close.
        float shift = g.pose().m21();
        int top = (int) Math.ceil(MARGIN - shift);
        int edge = (int) Math.floor(g.guiHeight() - MARGIN - shift);
        int lineHeight = StudioNanoVG.studioLineHeight(size, 3);
        if (edge - top < HEIGHT) return;
        int maxLines = Math.min(5, 1 + (edge - top - HEIGHT) / lineHeight);
        var lines = type.wrap(label, maxWidth - 2 * PAD_X, size, maxLines).stream()
                .map(line -> type.fit(line, maxWidth - 2 * PAD_X, size)).toList();
        if (lines.isEmpty()) return;
        int textWidth = (int) Math.ceil(lines.stream().mapToDouble(line -> type.width(line, size)).max().orElse(0));
        int w = Math.min(maxWidth, textWidth + 2 * PAD_X);
        int h = HEIGHT + (lines.size() - 1) * lineHeight;
        int x = Math.clamp(target.x() + (target.width() - w) / 2, MARGIN, g.guiWidth() - MARGIN - w);
        int above = target.y() - GAP - h;
        int below = target.y() + target.height() + GAP;
        int y = Math.clamp((target.preferBelow() && below + h <= edge) || above < top ? below : above,
                top, edge - h);

        g.nextStratum();
        float opacity = StudioSkin.opacity(StudioSkin.alpha() * alpha);
        try {
            StudioSkin.draw(g, "tooltip", x, y, w, h);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                type.draw(g, line, x + (w - type.width(line, size)) / 2, y + HEIGHT / 2f + i * lineHeight, INK, size);
            }
        } finally {
            StudioSkin.opacity(opacity);
        }
    }
}
