package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.network.chat.Component;

final class VoiceGainSlider extends AbstractSliderButton {
    static final int HEIGHT = 34;
    private static final int KNOB = 8;
    private final VoiceChat voice;


    VoiceGainSlider(VoiceChat voice, int x, int y, int width) {
        super(x, y, width, HEIGHT, Component.empty(),
                voice.settings().microphoneGain() / (double) VoiceSettings.MAX_GAIN);
        this.voice = voice;
        updateMessage();
    }

    private int percent() { return (int) Math.round(value * VoiceSettings.MAX_GAIN); }

    @Override protected void updateMessage() {
        setMessage(VoiceChat.label("gain_value", percent()));
    }

    @Override protected void applyValue() { voice.microphoneGain(percent()); }

    @Override public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        if (!active || !isFocused()) return false;
        int max = VoiceSettings.MAX_GAIN;
        int next = StudioNavigation.sliderPercent(event.key(), (int) Math.round(value * max), max, event.hasShiftDown());
        if (next < 0) return super.keyPressed(event);
        value = next / (double) max;
        applyValue();
        updateMessage();
        return true;
    }

    @Override public void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = getX(), y = getY(), width = getWidth();

        var font = StudioNanoVG.get();
        String percent = percent() + "%";
        float right = x + width - font.width(percent, StudioNanoVG.SMALL);
        String title = VoiceChat.label("gain").getString();
        font.draw(g, font.fit(title, right - x - 10, StudioNanoVG.SMALL), x, y + 7,
                StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        font.draw(g, percent, right, y + 7, StudioPalette.LABEL, StudioNanoVG.SMALL);
        int start = x + KNOB / 2, length = width - KNOB;
        int knob = start + (int) Math.round(length * value);
        int centerY = y + 25;
        StudioSkin.drawTinted(g, "hud_progress", start, centerY - 2, length, 4, isHovered() ? 0x49000000 : 0x30000000);
        StudioSkin.drawTinted(g, "hud_progress", start, centerY - 2, knob - start, 4, StudioPalette.ACCENT);
        StudioSkin.draw(g, "voice_knob", knob - KNOB / 2, centerY - KNOB / 2, KNOB, KNOB);
        if (isFocused()) g.fill(x, y + HEIGHT - 1, x + width, y + HEIGHT, StudioSkin.modulate(0x66000000));
    }
}
