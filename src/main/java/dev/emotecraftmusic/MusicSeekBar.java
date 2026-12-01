package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import com.mojang.blaze3d.platform.InputConstants;

import static dev.emotecraftmusic.MusicText.tr;

/** A scrubber previews locally and commits only once, when the pointer is released. */
final class MusicSeekBar extends AbstractWidget {
    private final Seek seek;
    private final boolean compact;
    private final StudioMotion.Control motion = new StudioMotion.Control();
    private MusicMod.Playback playback;
    private long duration = -1;
    private long preview = -1;
    private long revision;
    private long dragDuration;
    private int labelSpace;
    private long labelDuration = Long.MIN_VALUE;

    MusicSeekBar(int x, int y, int width, boolean compact, Seek seek) {
        super(x, y, width, compact ? 14 : 28, tr("emotecraft_music.player.timeline"));
        this.seek = seek;
        this.compact = compact;
        active = false;
    }

    void update(MusicMod.Playback playback, long catalogDuration, boolean busy) {
        this.playback = playback;
        duration = playback == null ? catalogDuration : playback.duration();
        active = !busy && playback != null && playback.seekable();
        if (!active || playback.revision() != revision) preview = -1;
    }

    private long position() { return playback == null ? 0 : playback.position(); }
    private int start() { return getX() + 4; }
    private int end() { return getRight() - 4; }
    private int trackEnd() {
        return end() - labelSpace;
    }

    private long at(double x) {
        return Math.round(Math.clamp((x - start()) / Math.max(1, trackEnd() - start()), 0, 1) * dragDuration);
    }

    @Override public void playDownSound(net.minecraft.client.sounds.SoundManager manager) {}

    @Override public void onClick(MouseButtonEvent event, boolean doubleClick) {
        if (!active || playback == null) return;
        revision = playback.revision();
        dragDuration = duration;
        preview = at(event.x());
    }

    @Override protected void onDrag(MouseButtonEvent event, double dx, double dy) {
        if (preview >= 0) preview = at(event.x());
    }

    @Override public void onRelease(MouseButtonEvent event) {
        if (preview < 0) return;
        preview = -1;
        if (active && playback.revision() == revision) seek.apply(revision, at(event.x()));
    }

    @Override public void setFocused(boolean focused) {
        if (!focused) preview = -1;
        super.setFocused(focused);
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (!active || !isFocused()) return false;
        long target = switch (event.key()) {
            case InputConstants.KEY_LEFT -> position() - 5_000;
            case InputConstants.KEY_RIGHT -> position() + 5_000;
            case InputConstants.KEY_HOME -> 0;
            case InputConstants.KEY_END -> duration;
            default -> Long.MIN_VALUE;
        };
        if (target == Long.MIN_VALUE) return false;
        seek.apply(playback.revision(), target);
        return true;
    }

    @Override protected void updateWidgetNarration(NarrationElementOutput output) {
        setMessage(tr("emotecraft_music.player.timeline_value", MusicTimeline.time(position()), MusicTimeline.time(duration)));
        defaultButtonNarrationText(output);
    }

    @Override protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = start(), right = end(), y = getY();
        if (!compact) motion.overlay(g, getX(), y, getWidth(), height, active && isHovered(), active && isFocused());
        else if (isFocused()) motion.overlay(g, getX(), y, getWidth(), height, false, true);
        var type = StudioNanoVG.get();
        long elapsed = preview >= 0 ? preview : position();
        String time = MusicTimeline.time(elapsed), total = MusicTimeline.time(duration);
        int trackY = y + (compact ? 6 : 19);
        if (compact && labelDuration != duration) {
            labelDuration = duration;
            // Reserve width for the longest time label, so the rail never shifts while dragging.
            String widest = "8".repeat(Math.max(1, total.length() - 3)) + ":88";
            int needed = (int) Math.ceil(type.width(widest + " / " + widest, StudioNanoVG.SMALL)) + 8;
            labelSpace = right - x - needed >= 28 ? needed : 0;
        }
        int trackEnd = trackEnd();
        if (compact) {
            String label = time + " / " + total;
            float labelWidth = type.width(label, StudioNanoVG.SMALL);
            if (labelSpace > 0 && labelWidth <= labelSpace - 3) {
                type.draw(g, label, right - labelWidth, y + 7, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            }
        } else {
            type.draw(g, time, x, y + 8, preview >= 0 ? StudioPalette.ACCENT : StudioPalette.LABEL, StudioNanoVG.SMALL);
            type.draw(g, total, right - type.width(total, StudioNanoVG.SMALL), y + 8, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
        double fraction = duration > 0 ? Math.clamp((double) elapsed / duration, 0, 1) : 0;
        int knob = x + (int) Math.round((trackEnd - x) * fraction);
        StudioSkin.draw(g, "slider_track", x, trackY, trackEnd - x, 3);
        StudioSkin.draw(g, "slider_fill", x, trackY, knob - x, 3, active ? 1 : .5f);
        if (active) {
            int size = isHoveredOrFocused() || preview >= 0 ? 8 : 6;
            StudioSkin.draw(g, "slider_knob", knob - size / 2, trackY + 1 - size / 2, size, size);
        }
    }

    @FunctionalInterface interface Seek { boolean apply(long revision, long millis); }
}
