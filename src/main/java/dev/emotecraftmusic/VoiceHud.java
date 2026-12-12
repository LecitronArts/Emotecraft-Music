package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Voice rows share the music HUD backdrop, scale and NanoVG batch. */
final class VoiceHud {
    static final int ROW_HEIGHT = 32;
    private static final int PRIMARY = 0xf5ffffff;
    private static final int SECONDARY = 0xb8ffffff;
    private static final int TRACK = 0x36ffffff;
    private static final int INSET = 12;
    private static final int ICON_SIZE = 18;
    private static final int GAP = 10;
    private static final int PROGRESS_WIDTH = 66;
    private static final int ICON_SLOT = 24;
    private static final int TIMER_WIDTH = 52;
    private static final int DOT_SIZE = 4;
    private static final int DOT_STEP = 8;
    private static final int SENDING_WIDTH = DOT_STEP * 2 + DOT_SIZE;
    private static final int CENTER_Y = ROW_HEIGHT / 2;

    enum Kind {
        RECORDING, WAITING, SENDING, PLAYBACK, NOTICE;

        boolean capture() { return this != PLAYBACK && this != NOTICE; }
    }

    record Row(Component title, String trailing, float progress, Kind kind) {
        boolean sameState(Row other) { return kind == other.kind && title.equals(other.title); }
    }

    private static final class Lane {
        private final StudioMotion.Value expansion = new StudioMotion.Value(0);
        private final StudioMotion.Value transition = new StudioMotion.Value(0);
        private Row row, previous;
        private float reveal, blend, signal, previousSignal;

        void update(Row next, float seconds, boolean reduced) {
            if (next != null) {
                if (row != null && !row.sameState(next)) {
                    // Carry the more visible layer forward if another transition interrupts this one.
                    if (previous == null || blend >= .5f) {
                        previous = row;
                        previousSignal = signal;
                    }
                    if (next.sameState(previous)) {
                        signal = previousSignal;
                        previous = null;
                    } else {
                        transition.snap(0);
                        if (row.kind != next.kind || next.kind == Kind.PLAYBACK) signal = 0;
                    }
                }
                row = next;
                float target = switch (row.kind) {
                    case RECORDING -> (float) Math.sqrt(Math.clamp(row.progress, 0, 1));
                    case PLAYBACK -> Math.clamp(row.progress, 0, 1);
                    default -> 0;
                };
                float response = row.kind == Kind.PLAYBACK ? .060f : target > signal ? .034f : .145f;
                float weight = reduced ? 1 : (float) -Math.expm1(-seconds / response);
                signal = Math.fma(target - signal, weight, signal);
            }
            reveal = expansion.approach(next == null ? 0 : 1, StudioMotion.OPEN, StudioMotion.CLOSE);
            blend = previous == null ? 1 : transition.approach(1, 155_000_000L);
            if (blend >= 1) previous = null;
            if (reveal <= 0 && next == null) clear();
        }

        void clear() {
            reveal = signal = 0;
            expansion.snap(0);
            transition.snap(0);
            row = previous = null;
        }

        float height() { return ROW_HEIGHT * reveal; }

        void draw(GuiGraphicsExtractor g, StudioNanoVG font, float top, int width, long now, boolean reduced) {
            if (row == null || height() < 1) return;
            g.enableScissor(0, Math.round(top), width, Math.round(top + height()));
            float inherited = StudioSkin.alpha();
            g.pose().pushMatrix().translate(0, top - (ROW_HEIGHT - height()) * .5f);
            try {
                if (previous != null) drawRow(g, font, previous, width, previousSignal, inherited * reveal * (1 - blend), now, reduced);
                drawRow(g, font, row, width, signal, inherited * reveal * blend, now, reduced);
            } finally {
                g.pose().popMatrix();
                StudioSkin.opacity(inherited);
                g.disableScissor();
            }
        }
    }

    private static void drawRow(GuiGraphicsExtractor g, StudioNanoVG font, Row row, int width, float signal,
                                float opacity, long now, boolean reduced) {
        if (opacity <= 0) return;
        StudioSkin.opacity(opacity);
        String icon = row.kind == Kind.PLAYBACK ? "voice_speaker" : "voice_mic";
        int indicator = row.kind == Kind.NOTICE ? SECONDARY : PRIMARY;
        int iconX = INSET + (ICON_SLOT - ICON_SIZE) / 2;
        StudioSkin.drawTinted(g, icon, iconX, CENTER_Y - ICON_SIZE / 2, ICON_SIZE, ICON_SIZE, indicator);

        int right = width - INSET;
        int titleX = INSET + ICON_SLOT + GAP;
        int titleRight = right;
        if (row.kind.capture()) {
            String timer = font.fit(row.trailing, TIMER_WIDTH, 12);
            float timerX = right - font.width(timer, 12);
            font.draw(g, timer, timerX, CENTER_Y, SECONDARY, 12);
            titleRight -= TIMER_WIDTH + GAP;
        }
        if (row.kind == Kind.RECORDING || row.kind == Kind.PLAYBACK) {
            int progressX = titleRight - PROGRESS_WIDTH;
            drawProgress(g, progressX, signal);
            titleRight = progressX - GAP;
        } else if (row.kind == Kind.SENDING) {
            int dotsX = titleRight - SENDING_WIDTH;
            drawSending(g, dotsX, now, reduced);
            titleRight = dotsX - GAP;
        }
        String title = StudioTypography.separateScripts(row.title.getString());
        font.draw(g, font.fit(title, titleRight - titleX, 14), titleX, CENTER_Y, PRIMARY, 14);
    }

    private static void drawProgress(GuiGraphicsExtractor g, int x, float progress) {
        StudioSkin.drawTinted(g, "hud_progress", x, CENTER_Y - 1, PROGRESS_WIDTH, 3, TRACK);
        if (progress <= 0) return;
        // Preserve a fractional tip on high refresh-rate frames without rounding the bar to GUI units.
        float length = PROGRESS_WIDTH * progress;
        int width = (int) Math.ceil(length);
        g.pose().pushMatrix().translate(x, 0).scale(length / width, 1);
        try {
            StudioSkin.drawTinted(g, "hud_progress", 0, CENTER_Y - 1, width, 3, PRIMARY);
        } finally {
            g.pose().popMatrix();
        }
    }

    private static void drawSending(GuiGraphicsExtractor g, int x, long now, boolean reduced) {
        double phase = (now % 780_000_000L) / 780_000_000.0;
        for (int i = 0; i < 3; i++) {
            float wave = reduced ? .65f : .5f + .5f * (float) Math.cos((phase - i * .18) * 2 * Math.PI);
            int alpha = Math.round(65 + 165 * wave);
            StudioSkin.drawTinted(g, "voice_sending_dot", x + i * DOT_STEP, CENTER_Y - DOT_SIZE / 2,
                    DOT_SIZE, DOT_SIZE, alpha << 24 | 0xffffff);
        }
    }

    private static void divider(GuiGraphicsExtractor g, float top, int width, float opacity) {
        g.pose().pushMatrix().translate(0, top);
        try {
            g.fill(INSET, 0, width - INSET, 1, Math.round(30 * opacity) << 24 | 0xffffff);
        } finally {
            g.pose().popMatrix();
        }
    }

    private final Lane capture = new Lane();
    private final Lane playback = new Lane();
    private long now;

    void frame(VoiceChat voice) {
        long frameTime = System.nanoTime();
        float seconds = now == 0 ? .016f : Math.clamp((frameTime - now) * 1e-9f, 0, .25f);
        now = frameTime;
        boolean reduced = StudioMotion.reduced();
        capture.update(voice.captureRow(), seconds, reduced);
        playback.update(voice.playbackRow(), seconds, reduced);
    }

    void clear() { capture.clear(); playback.clear(); now = 0; }
    float height() { return capture.height() + playback.height(); }
    float reveal() { return Math.max(capture.reveal, playback.reveal); }
    int fullHeight() { return (capture.row == null ? 0 : ROW_HEIGHT) + (playback.row == null ? 0 : ROW_HEIGHT); }

    void draw(GuiGraphicsExtractor g, StudioNanoVG font, float top, int width, float preceding) {
        if (preceding > 0 && height() >= 1) divider(g, top, width, Math.min(preceding, reveal()));
        boolean reduced = StudioMotion.reduced();
        capture.draw(g, font, top, width, now, reduced);
        if (capture.height() >= 1 && playback.height() >= 1) {
            divider(g, top + capture.height(), width, Math.min(capture.reveal, playback.reveal));
        }
        playback.draw(g, font, top + capture.height(), width, now, reduced);
    }
}
