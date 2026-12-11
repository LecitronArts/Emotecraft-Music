package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Time-based, saturating motion. Only moving controls have state to update. */
final class StudioMotion {
    static final long OPEN = 230_000_000L;
    static final long LIST_SCROLL = 180_000_000L;
    static final long ROW_REORDER = 145_000_000L;
    static final long CLOSE = 150_000_000L;
    private static final boolean PREFER_REDUCED = Boolean.getBoolean("emotecraft_music.reduceMotion");

    private StudioMotion() {}

    static boolean reduced() {
        var client = Minecraft.getInstance();
        return PREFER_REDUCED || client.options.screenEffectScale().get() == 0;
    }

    static float elapsed(long start, long duration) {
        return Math.clamp((System.nanoTime() - start) / (float) duration, 0, 1);
    }

    static float ease(float t) {
        float remaining = 1 - t;
        return 1 - remaining * remaining * remaining;
    }

    static void activity(GuiGraphicsExtractor g, int x, int y) {
        boolean still = reduced();
        float phase = still ? 0 : (System.nanoTime() % 840_000_000L) / 840_000_000f;
        for (int i = 0; i < 3; i++) {
            float wave = still ? (i == 1 ? 1 : 0) : .5f + .5f * (float) Math.cos((phase - i / 3f) * (2 * Math.PI));
            StudioSkin.draw(g, "dot", x + i * 6, y, 4, 4, .30f + .70f * wave * wave);
        }
    }

    static final class Value {
        private float from, target;
        private long started, duration;

        Value(float initial) { from = target = initial; }

        void snap(float value) { from = target = value; }

        float approach(float next, long duration) {
            return approach(next, duration, duration);
        }

        float approach(float next, long grow, long shrink) {
            if (reduced()) return from = target = next;
            if (target != next) {
                from = position();
                target = next;
                duration = next > from ? grow : shrink;
                started = System.nanoTime();
            }
            return position();
        }

        private float position() {
            if (from == target) return target;
            float t = elapsed(started, duration);
            if (t >= 1) return from = target;
            return Math.fma(target - from, ease(t), from);
        }
    }

    static final class Control {
        private final Value hover = new Value(0);
        private long pressed;

        void press() { pressed = System.nanoTime(); }

        void overlay(GuiGraphicsExtractor g, int x, int y, int w, int h, boolean hot, boolean focused) {
            float emphasis = hover.approach(hot ? 1 : 0, 135_000_000L);
            float release = reduced() ? 0 : 1 - elapsed(pressed, 190_000_000L);
            StudioSkin.draw(g, "emphasis", x, y, w, h, Math.min(1, emphasis * .55f + release));
            if (focused) StudioSkin.draw(g, "focus_ring", x, y, w, h);
        }
    }
}
