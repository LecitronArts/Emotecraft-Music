package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;

import static dev.emotecraftmusic.VoiceChat.label;

final class VoiceSettingsScreen extends StudioListPanel {
    private static final int PANEL_WIDTH = 306;
    private static final int GAP = 8;
    private static final int HEADER_CENTER = 24;
    private static final int REFRESH_WIDTH = 86;
    private static final int TOGGLE_WIDTH = 110;
    private int inputLabelY, deviceY, gainY, hintY;
    private List<String> microphones = List.of();
    private boolean scanned;
    private Component status;

    VoiceSettingsScreen(Screen parent, MusicMod music) {
        super(parent, music, label("settings"));
    }

    @Override protected void init() {
        super.init();
        span = Math.min(PANEL_WIDTH, span);
        left = (width - span) / 2;
        int panelHeight = Math.min(196, height - 12);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        boolean compact = panelHeight < 180;
        int footerY = bottom - 34;
        gainY = Math.min(top + (compact ? 82 : 95), footerY - VoiceGainSlider.HEIGHT - 2);
        deviceY = gainY - StudioLayout.CONTROL_HEIGHT - (compact ? 5 : 12);
        inputLabelY = deviceY - 11;
        hintY = gainY + VoiceGainSlider.HEIGHT + 12;

        var settings = music.voice().settings();
        int toggleWidth = Math.min(TOGGLE_WIDTH, (span - GAP) / 2);
        button(label(settings.enabled() ? "enabled" : "disabled"), left + span - toggleWidth,
                top + HEADER_CENTER - StudioLayout.CONTROL_HEIGHT / 2, toggleWidth, () -> {
                    var current = music.voice().settings();
                    apply(new VoiceSettings(!current.enabled(), current.microphone(), current.microphoneGain()));
                });
        int refreshWidth = Math.min(REFRESH_WIDTH, (span - GAP) / 2);
        int deviceWidth = span - refreshWidth - GAP;
        var mic = button(currentMicrophone(settings), left, deviceY, deviceWidth, () -> {
            int index = microphones.indexOf(settings.microphone()) + 1;
            String next = index < microphones.size() ? microphones.get(index) : "";
            var current = music.voice().settings();
            apply(new VoiceSettings(current.enabled(), next, current.microphoneGain()));
        });
        tooltip(mic, label("microphone", currentMicrophone(settings)));
        var refresh = button(label("refresh"), left + deviceWidth + GAP, deviceY, refreshWidth, () -> {
            scan();
            rebuildWidgets();
        });
        if (!scanned && !loading()) scan();
        refresh.active = !loading();
        mic.active = !loading() && (!microphones.isEmpty() || !settings.microphone().isEmpty());
        addRenderableWidget(new VoiceGainSlider(music.voice(), left, gainY, span));
        button(MusicText.tr("emotecraft_music.studio.back"), left, bottom - 29, Math.min(64, span), this::onClose);
    }

    private Component currentMicrophone(VoiceSettings settings) {
        if (settings.microphone().isEmpty()) return label("default_mic");
        if (scanned && !microphones.contains(settings.microphone())) return label("missing_mic", settings.microphone());
        return Component.literal(settings.microphone());
    }

    @Override protected boolean handleKey(net.minecraft.client.input.KeyEvent event) {
        if (event.keycode() == com.mojang.blaze3d.platform.InputConstants.KEYCODE_F5) {
            if (!loading()) { scan(); rebuildWidgets(); }
            return true;
        }
        return super.handleKey(event);
    }

    private void scan() {
        status = label("scanning");
        load(() -> {
            try { return VoiceAudio.microphones(); }
            catch (LinkageError e) { throw new IOException("OpenAL capture is unavailable", e); }
        }, devices -> {
            microphones = devices;
            scanned = true;
            status = devices.isEmpty() ? label("no_mics") : null;
        }, failure -> {
            scanned = true;
            status = label("scan_failed");
        });
    }

    private void apply(VoiceSettings settings) {
        try {
            music.voice().settings(settings);
            status = null;
        } catch (IOException e) {
            status = label("save_failed");
        }
        rebuildWidgets();
    }

    @Override public void removed() {
        music.voice().flushGain();
        super.removed();
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int toggleWidth = Math.min(TOGGLE_WIDTH, (span - GAP) / 2);
        text(g, getTitle(), left, top + HEADER_CENTER, span - toggleWidth - GAP, StudioPalette.LABEL, StudioNanoVG.SECTION);
        text(g, label("input_device"), left, inputLabelY, span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        if (hintY + 7 < bottom - 34) {
            text(g, label("hint", music.voice().key(), music.voice().cancelKey(), VoiceEmote.MAX_SECONDS), left, hintY, span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
        if (status != null) text(g, status, left + 70, bottom - 18, span - 70,
                StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }
}
