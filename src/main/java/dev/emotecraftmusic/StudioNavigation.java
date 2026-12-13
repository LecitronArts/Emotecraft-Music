package dev.emotecraftmusic;

import static com.mojang.blaze3d.platform.InputConstants.*;

/** Local list navigation. Home/End belong to the caret while editing text. */
final class StudioNavigation {
    private StudioNavigation() {}

    /** Pointer coordinates are relative to the track; keep the original grab point inside the thumb. */
    static final class Scrollbar {
        private double grab = -1;

        void press(double y, double top, int thumb) {
            grab = y >= top && y < top + thumb ? y - top : thumb / 2.0;
        }

        boolean dragging() { return grab >= 0; }
        void release() { grab = -1; }

        int position(double y, int height, int thumb, int last) {
            if (height <= thumb || last <= 0) return 0;
            return Math.clamp(Math.round((y - grab) * last / (height - thumb)), 0, last);
        }
    }

    static int sliderPercent(int key, int value, int max, boolean fine) {
        int step = fine ? 1 : 5;
        return switch (key) {
            case KEY_LEFT -> Math.max(0, value - step);
            case KEY_RIGHT -> Math.min(max, value + step);
            case KEY_HOME -> 0;
            case KEY_END -> max;
            default -> -1;
        };
    }

    static int target(int key, int offset, int visible, int last, boolean editing) {
        if (visible <= 0) return -1;
        return switch (key) {
            case KEY_PAGEUP -> Math.max(0, offset - visible);
            case KEY_PAGEDOWN -> Math.min(last, offset + visible);
            case KEY_HOME -> editing ? -1 : 0;
            case KEY_END -> editing ? -1 : last;
            default -> -1;
        };
    }

    static int remoteStep(int key, int offset, int last, boolean previous, boolean next) {
        if (key == KEY_PAGEUP && offset == 0 && previous) return -1;
        if (key == KEY_PAGEDOWN && offset == last && next) return 1;
        return 0;
    }
}
