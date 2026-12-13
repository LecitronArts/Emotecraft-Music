package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.PreeditEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import static dev.emotecraftmusic.MusicText.tr;

final class ChatSpeechScreen extends StudioListPanel {
    private static final String KEY = "emotecraft_music.chat_speech.";
    private ChatSpeechSettings.Backend backend;
    private boolean enabled;
    private String doubaoVoice, doubaoResource, deepSeekVoice, qwenVoice, qwenModel;
    private ChatSpeechSettings.Credentials credentials;
    private ChatSpeechSettings.QwenRegion qwenRegion;
    private String doubaoRate, qwenWorkspace, azureRegion, azureVoice, azureRate;
    private String narratorVoice;
    private List<WindowsNarratorSpeech.Voice> narratorVoices = List.of();
    private Button save, preview;
    private Component status;
    private boolean error;
    private Runnable stopPreview;
    private long previewUntil;
    private final ChatSpeechSettings original;

    ChatSpeechScreen(Screen parent, MusicMod music) {
        super(parent, music, tr(KEY + "settings"));
        var current = music.chatSpeechSettings();
        enabled = current.enabled();
        backend = current.backend();
        doubaoVoice = current.doubaoVoice();
        doubaoResource = current.doubaoResource();
        deepSeekVoice = current.deepSeekVoice();
        qwenVoice = current.qwenVoice();
        qwenModel = current.qwenModel();
        qwenRegion = current.qwenRegion();
        qwenWorkspace = current.qwenWorkspace();
        doubaoRate = Integer.toString(current.doubaoRate());
        credentials = current.credentials();
        azureRegion = current.azure().region();
        azureVoice = current.azure().voice();
        azureRate = Integer.toString(current.azure().rate());
        narratorVoice = current.narratorVoice();
        original = draft();
    }

    @Override protected void init() {
        super.init();
        span = Math.min(span, 330);
        left = (width - span) / 2;
        int panelHeight = Math.min(height - 12, backend.cloud() ? 214
                : backend == ChatSpeechSettings.Backend.NARRATOR ? 165 : 131);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        int half = (span - 6) / 2, right = left + half + 6;
        var toggle = button(tr(KEY + (enabled ? "on" : "off")), left, top + 27, half, () -> {
            enabled = !enabled;
            rebuildWidgets();
        });
        var provider = button(tr(KEY + "provider." + backend.id()), right, top + 27, span - half - 6, () -> {
            stopSample();
            status = null;
            var providers = ChatSpeechSettings.Backend.values();
            backend = providers[(backend.ordinal() + 1) % providers.length];
            rebuildWidgets();
        });
        tooltip(provider, tr(KEY + "choose_provider"));
        toggle.active = provider.active = !loading();
        if (backend.cloud()) field("api_key", credentials.forBackend(backend), left, top + 62, span, true,
                value -> credentials = credentials.with(backend, value));
        switch (backend) {
            case LOCAL -> { }
            case NARRATOR -> {
                var current = narratorLabel();
                int scanWidth = Math.min(94, span / 3);
                var voice = button(current, left, top + 57, span - scanWidth - 6, this::cycleNarratorVoice);
                tooltip(voice, current.copy().append(" — ").append(tr(KEY + "narrator_cycle")));
                voice.active = !loading() && !narratorVoices.isEmpty();
                var scan = button(tr(KEY + "narrator_scan"), left + span - scanWidth, top + 57, scanWidth, this::scanNarratorVoices);
                scan.active = !loading() && ChatSpeech.supported();
            }
            case DOUBAO -> {
                field("voice", doubaoVoice, left, top + 94, half, false, value -> doubaoVoice = value);
                field("resource", doubaoResource, right, top + 94, span - half - 6, false, value -> doubaoResource = value);
                field("rate", doubaoRate, left, top + 126, half, false, value -> doubaoRate = value);
            }
            case DEEPSEEK -> {
                var voice = button(tr(KEY + "voice." + deepSeekVoice), left, top + 93, span, () -> {
                    deepSeekVoice = "stella".equals(deepSeekVoice) ? "tide" : "stella";
                    rebuildWidgets();
                });
                voice.active = !loading();
            }
            case AZURE -> {
                field("azure_region", azureRegion, left, top + 94, half, false, value -> azureRegion = value);
                field("rate", azureRate, right, top + 94, span - half - 6, false, value -> azureRate = value);
                field("voice", azureVoice, left, top + 126, span, false, value -> azureVoice = value);
            }
            case QWEN -> {
                field("voice", qwenVoice, left, top + 94, half, false, value -> qwenVoice = value);
                field("model", qwenModel, right, top + 94, span - half - 6, false, value -> qwenModel = value);
                var region = button(tr(KEY + "region." + qwenRegion.id()), left, top + 125, half, () -> {
                    var values = ChatSpeechSettings.QwenRegion.values();
                    qwenRegion = values[(qwenRegion.ordinal() + 1) % values.length];
                    status = null;
                    rebuildWidgets();
                });
                region.active = !loading();
                if (qwenRegion != ChatSpeechSettings.QwenRegion.PUBLIC)
                    field("workspace", qwenWorkspace, right, top + 126, span - half - 6, false, value -> qwenWorkspace = value);
            }
        }
        int third = (span - 12) / 3;
        button(tr("emotecraft_music.studio.back"), left, bottom - 29, third, this::onClose);
        preview = button(tr(KEY + "preview"), left + third + 6, bottom - 29, third, this::preview);
        save = button(tr(KEY + "save"), left + third * 2 + 12, bottom - 29, span - third * 2 - 12, this::save);
        refreshButtons();
    }

    private Component narratorLabel() {
        if (narratorVoice.isEmpty()) return tr(KEY + "narrator_auto");
        for (var voice : narratorVoices) {
            if (voice.id().equals(narratorVoice)) return Component.literal(voice.name() + " · " + voice.language());
        }
        return tr(KEY + "narrator_saved_voice");
    }

    private void cycleNarratorVoice() {
        stopSample();
        int index = -1;
        for (int i = 0; i < narratorVoices.size(); i++) {
            if (narratorVoices.get(i).id().equals(narratorVoice)) { index = i; break; }
        }
        narratorVoice = index + 1 == narratorVoices.size() ? "" : narratorVoices.get(index + 1).id();
        status = null;
        rebuildWidgets();
    }

    private void scanNarratorVoices() {
        stopSample();
        status = tr(KEY + "narrator_scanning");
        error = false;
        load(WindowsNarratorSpeech::voices, voices -> {
            narratorVoices = voices;
            error = voices.isEmpty();
            status = error ? tr(KEY + "narrator_no_voices") : tr(KEY + "narrator_found", voices.size());
            if (!narratorVoice.isEmpty() && voices.stream().noneMatch(v -> v.id().equals(narratorVoice))) {
                error = true;
                status = tr(KEY + "narrator_voice_missing");
            }
        }, failure -> {
            status = MusicText.failure(failure, tr(KEY + "narrator_list_failed"));
            error = true;
        });
        rebuildWidgets();
    }

    private void field(String label, String initial, int x, int y, int width, boolean secret, Consumer<String> write) {
        Component name = tr(KEY + label);
        var inputFont = new StudioInputFont(font);
        EditBox input = secret ? new EditBox(inputFont, x + 5, y, width - 10, 15, name) {
            @Override public boolean keyPressed(KeyEvent event) {
                if (isFocused() && (event.isCopy() || event.isCut())) return true;
                return super.keyPressed(event);
            }
            @Override public boolean preeditUpdated(PreeditEvent event) { return false; }
            @Override protected net.minecraft.network.chat.MutableComponent createNarrationMessage() {
                return getMessage().copy();
            }
        } : new EditBox(inputFont, x + 5, y, width - 10, 15, name);
        if (secret) input.addFormatter((text, offset) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
        input.setBordered(false);
        input.setTextColor(StudioPalette.LABEL);
        input.setTextShadow(false);
        input.setMaxLength(secret ? 512 : 100);
        input.setValue(initial);
        if (secret || label.equals("azure_region")) input.setHint(tr(KEY + (secret ? "key_hint" : "azure_region_hint"))
                .withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        input.setEditable(!loading());
        input.active = !loading();
        input.setResponder(value -> { write.accept(value); status = null; refreshButtons(); });
        addRenderableWidget(input);
    }

    private static int parseRate(String value) {
        try { return Integer.parseInt(value.strip()); }
        catch (NumberFormatException e) { return Integer.MIN_VALUE; }
    }

    private ChatSpeechSettings draft() {
        var keys = ChatSpeechSettings.Credentials.EMPTY;
        for (var provider : ChatSpeechSettings.Backend.values())
            keys = keys.with(provider, credentials.forBackend(provider).strip());
        return new ChatSpeechSettings(enabled, backend, doubaoVoice.strip(), doubaoResource.strip(), deepSeekVoice,
                qwenVoice.strip(), qwenModel.strip(), parseRate(doubaoRate), qwenRegion, qwenWorkspace.strip(),
                new ChatSpeechSettings.AzureOptions(azureRegion.strip().toLowerCase(java.util.Locale.ROOT),
                        azureVoice.strip(), parseRate(azureRate)), narratorVoice, keys);
    }

    private void refreshButtons() {
        if (save == null || preview == null) return;
        boolean valid = draft().valid();
        save.active = !loading() && valid;
        preview.setMessage(tr(stopPreview == null ? KEY + "preview" : "emotecraft_music.clip.stop"));
        preview.active = stopPreview != null || (!loading() && valid && available());
    }

    private boolean available() {
        return !backend.cloud() ? ChatSpeech.supported() : !credentials.forBackend(backend).isBlank();
    }

    private void save() {
        var settings = draft();
        if (!settings.valid()) { status = tr(KEY + "invalid_settings"); error = true; return; }
        if (settings.enabled() && !available()) {
            status = backend.cloud() ? tr(KEY + "missing_key") : tr(KEY + "unavailable");
            error = true;
            return;
        }
        try {
            music.saveChatSpeechSettings(settings);
            stopSample();
            super.onClose();
        } catch (IOException e) { status = tr(KEY + "save_failed"); error = true; }
    }

    private void preview() {
        if (stopPreview != null) { stopSample(); refreshButtons(); return; }
        var settings = draft();
        String sample = tr(KEY + "sample").getString();
        load(() -> music.sources().synthesizeChat(settings, sample, ignored -> {}), animation -> {
            try {
                if (animation == null) throw new IOException("No audible speech");
                var sound = MusicTracks.sound(animation);
                stopPreview = MusicClipPreview.play(minecraft, sound);
                previewUntil = System.nanoTime() + sound.playable() * 1_000_000_000L / 48_000;
                status = tr(KEY + "preview_playing");
                error = false;
            } catch (IOException e) { previewFailed(e); }
        }, this::previewFailed);
        status = tr(KEY + "preview_loading");
        error = false;
        rebuildWidgets();
    }

    private void previewFailed(Exception e) {
        status = MusicText.failure(e, tr(KEY + "preview_failed"));
        error = true;
    }

    private void stopSample() {
        if (stopPreview == null) return;
        stopPreview.run();
        stopPreview = null;
        if (tr(KEY + "preview_playing").equals(status)) status = null;
    }

    @Override protected void tickWindow() {
        if (stopPreview != null && System.nanoTime() - previewUntil >= 0) {
            stopSample();
            refreshButtons();
        }
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (event.isEscape() && stopPreview != null) { stopSample(); refreshButtons(); return true; }
        if (event.isConfirmation() && event.hasControlDownWithQuirk() && save.active) {
            save();
            return true;
        }
        return super.handleKey(event);
    }

    @Override public void onClose() {
        stopSample();
        if (draft().equals(original)) super.onClose();
        else {
            if (loading()) status = null;
            confirmAction(tr(KEY + "discard_title"), tr(KEY + "discard_detail"), tr(KEY + "discard"), super::onClose);
        }
    }
    @Override public void removed() { stopSample(); super.removed(); }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, title, left, top + 15, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        int half = (span - 6) / 2, right = left + half + 6;
        if (backend.cloud()) fieldLabel(g, "api_key", left, top + 62, span);
        if (backend == ChatSpeechSettings.Backend.DOUBAO || backend == ChatSpeechSettings.Backend.QWEN) {
            fieldLabel(g, "voice", left, top + 94, half);
            fieldLabel(g, backend == ChatSpeechSettings.Backend.DOUBAO ? "resource" : "model", right, top + 94, span - half - 6);
        }
        if (backend == ChatSpeechSettings.Backend.AZURE) {
            fieldLabel(g, "azure_region", left, top + 94, half);
            fieldLabel(g, "rate", right, top + 94, span - half - 6);
            fieldLabel(g, "voice", left, top + 126, span);
        }
        if (backend == ChatSpeechSettings.Backend.DOUBAO) fieldLabel(g, "rate", left, top + 126, half);
        if (backend == ChatSpeechSettings.Backend.QWEN && qwenRegion != ChatSpeechSettings.QwenRegion.PUBLIC)
            fieldLabel(g, "workspace", right, top + 126, span - half - 6);
        boolean narrator = backend == ChatSpeechSettings.Backend.NARRATOR;
        var hint = backend.cloud() ? tr(KEY + "privacy_cloud") : tr(KEY + (!available() ? "unavailable"
                : narrator ? "narrator_hint" : "privacy_local"));
        text(g, hint, left, top + (backend.cloud() ? 152 : narrator ? 87 : 57), span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        var detail = status;
        if (detail == null && backend == ChatSpeechSettings.Backend.AZURE && azureRegion.isBlank())
            detail = tr(KEY + "azure_region_required");
        if (detail == null && !draft().valid()) detail = tr(KEY + "invalid_settings");
        if (detail == null && backend.cloud() && !available()) detail = tr(KEY + "missing_key");
        if (detail != null) text(g, detail, left, top + (backend.cloud() ? 167 : narrator ? 105 : 73), span,
                status != null && error ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }

    private void fieldLabel(GuiGraphicsExtractor g, String key, int x, int y, int width) {
        text(g, tr(KEY + key), x + 5, y - 6, width - 10, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        g.fill(x, y + 15, x + width, y + 16, StudioSkin.modulate(StudioPalette.SEPARATOR));
    }
}
