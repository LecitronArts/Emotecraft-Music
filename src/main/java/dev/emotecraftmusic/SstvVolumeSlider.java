package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.network.chat.Component;

final class SstvVolumeSlider extends AbstractSliderButton {
    private final StudioMotion.Control motion = new StudioMotion.Control();
    private final StudioMotion.Value knobSize = new StudioMotion.Value(7);

    SstvVolumeSlider(int x, int y, int width) {
        super(x, y, width, StudioLayout.CONTROL_HEIGHT, Component.empty(), MusicControls.imageVolume());
        updateMessage();
    }

    @Override protected void updateMessage() {
        setMessage(MusicText.tr("emotecraft_music.sstv.volume", Math.round(value * 100)));
    }

    @Override protected void applyValue() { MusicControls.imageVolume((float) value); }

    @Override public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        if (!active || !isFocused()) return false;
        int max = 100;
        int next = StudioNavigation.sliderPercent(event.key(), (int) Math.round(value * max), max, event.hasShiftDown());
        if (next < 0) return super.keyPressed(event);
        value = next / (double) max;
        applyValue();
        updateMessage();
        return true;
    }

    @Override public void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = getX(), y = getY(), w = getWidth();
        motion.overlay(g, x, y, w, getHeight(), isHovered(), isFocused());
        StudioSkin.draw(g, "volume", x + 4, y + 2, 13, 13);
        var type = StudioNanoVG.get();
        String label = MusicText.tr("emotecraft_music.sstv.volume", Math.round(value * 100)).getString();
        type.draw(g, type.fit(label, w - 25, StudioNanoVG.SMALL), x + 23, y + 8,
                StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        int start = x + 4, end = x + w - 4;
        int knob = start + (int) Math.round((end - start) * value);
        int size = Math.round(knobSize.approach(isHovered() || isFocused() ? 8 : 7, 140_000_000L));
        StudioSkin.draw(g, "slider_track", start, y + 16, end - start, 3);
        StudioSkin.draw(g, "slider_fill", start, y + 16, knob - start, 3);
        StudioSkin.draw(g, "slider_knob", knob - size / 2, y + 17 - size / 2, size, size);
    }
}
