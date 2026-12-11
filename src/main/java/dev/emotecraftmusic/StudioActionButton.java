package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.network.chat.Component;

final class StudioActionButton extends Button {
    private final boolean primary;
    private final String leadingIcon;
    private TrackSource track;
    private boolean selected;
    private final StudioMotion.Control motion = new StudioMotion.Control();

    StudioActionButton(int x, int y, int width, Component name, boolean primary, OnPress action) {
        this(x, y, width, StudioLayout.CONTROL_HEIGHT, name, primary, null, action);
    }

    StudioActionButton(int x, int y, int width, int height, Component name, boolean primary, String leadingIcon, OnPress action) {
        super(x, y, width, height, name, action, DEFAULT_NARRATION);
        this.primary = primary;
        this.leadingIcon = leadingIcon;
    }

    void setTrackArtwork(TrackSource track) { this.track = track; }

    void setChoiceSelected(boolean selected) { this.selected = selected; }

    @Override public void onPress(InputWithModifiers event) {
        motion.press();
        super.onPress(event);
    }

    @Override protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = getX(), y = getY(), w = getWidth(), h = getHeight();
        boolean filled = selected || (active && primary);
        if (leadingIcon != null) StudioSkin.draw(g, "row", x, y, w, h);
        else if (selected && !active) StudioSkin.draw(g, "action", x, y, w, h, 0.65f);
        else StudioSkin.control(g, x, y, w, h, active, filled);
        motion.overlay(g, x, y, w, h, active && isHovered(), active && isFocused());
        var text = StudioNanoVG.get();
        int color = filled ? StudioPalette.ON_ACCENT : active ? StudioPalette.LABEL : StudioPalette.TERTIARY;
        String label = getMessage().getString();
        String arrow = switch (label) { case "<", "<<" -> "previous"; case ">", ">>" -> "next"; default -> null; };
        if (arrow != null) {
            if (!active) arrow += "_disabled";
            int middle = x + (w - 15) / 2;
            int iconY = y + (h - 15) / 2;
            if (label.length() == 2) {
                StudioSkin.draw(g, arrow, middle - 3, iconY, 15, 15);
                StudioSkin.draw(g, arrow, middle + 3, iconY, 15, 15);
            } else StudioSkin.draw(g, arrow, middle, iconY, 15, 15);
            return;
        }
        String value = text.fit(StudioTypography.separateScripts(label), w - (leadingIcon == null ? 10 : 55), StudioNanoVG.BODY);
        if (leadingIcon != null) {
            if (track != null) {
                StudioTrackArtwork.draw(g, track, x + 8, y + (h - 18) / 2, 18, false);
            } else {
                StudioSkin.draw(g, leadingIcon, x + 8, y + (h - 18) / 2, 18, 18);
            }
            StudioSkin.draw(g, "next", x + w - 24, y + (h - 15) / 2, 15, 15);
        }
        float labelX = leadingIcon == null ? x + (w - text.width(value, StudioNanoVG.BODY)) / 2f : x + 32;
        text.draw(g, value, labelX, y + h / 2f, color, StudioNanoVG.BODY);
    }
}
