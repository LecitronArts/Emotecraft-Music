package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import static dev.emotecraftmusic.CustomMusicSourceScreen.label;
import static dev.emotecraftmusic.CustomMusicSourceScreen.runAsync;
import static dev.emotecraftmusic.CustomMusicSourceScreen.text;
import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

/** Resolve-only LX input: use the actual platform identifiers and paste one musicInfo object. */
final class CustomMusicTrackScreen extends StudioWindow {
    private final Screen parent;
    private final CustomMusicSources backend;
    private final CustomMusicSources.Source source;
    private final Consumer<TrackSource> added;
    private List<String> platforms = List.of();
    private StudioInputFont studioFont;
    private StudioActionButton back, paste, save, previous, next;
    private EditBox titleField;
    private String titleDraft = "", musicInfo = "";
    private int platformIndex;
    private boolean started, loading, saving;
    private Component error;
    private int left, top, span, panelHeight, platformY, jsonY, titleY;

    CustomMusicTrackScreen(Screen parent, CustomMusicSources backend, CustomMusicSources.Source source,
                           Consumer<TrackSource> added) {
        super(label("add_track"));
        this.parent = parent;
        this.backend = backend;
        this.source = source;
        this.added = added;
    }

    @Override protected void init() {
        if (studioFont == null) studioFont = new StudioInputFont(font);
        if (!started) {
            started = true;
            loadPlatforms();
        }
        span = Math.min(width - 12, 410);
        panelHeight = Math.min(height - 8, 208);
        left = (width - span) / 2;
        top = (height - panelHeight) / 2;
        int content = left + 12, right = left + span - 12;
        platformY = top + 49;
        jsonY = platformY + 28;
        titleY = jsonY + 28;
        back = button(right - 57, top + 9, 57, tr("emotecraft_music.studio.back"), false, this::onClose);
        previous = button(content + 76, platformY, 23, Component.literal("<"), false, () -> stepPlatform(-1));
        next = button(right - 23, platformY, 23, Component.literal(">"), false, () -> stepPlatform(1));
        tooltip(previous, label("platform_previous"));
        tooltip(next, label("platform_next"));
        paste = button(right - 98, jsonY, 98, label("paste_json"), false, this::pasteJson);
        tooltip(paste, label("paste_help"));
        titleField = addRenderableWidget(new EditBox(studioFont, content + 10,
                titleY + CONTROL_HEIGHT / 2 - StudioInputFont.CENTER_OFFSET, Math.max(1, span - 44), 13, label("optional_title")));
        titleField.setMaxLength(180);
        fieldPadding(titleField, 10);
        titleField.setBordered(false);
        titleField.setTextShadow(false);
        titleField.setTextColor(StudioPalette.LABEL);
        titleField.setHint(label("optional_title").copy().withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        titleField.setValue(titleDraft);
        titleField.setResponder(value -> titleDraft = value);
        int footerY = top + panelHeight - CONTROL_HEIGHT - 9;
        save = button(right - 85, footerY, 85, label("add_track"), true, this::submit);
        update();
        if (minecraft.getLastInputType().isKeyboard()) setInitialFocus(back);
    }

    private StudioActionButton button(int x, int y, int w, Component message, boolean primary, Runnable press) {
        return addRenderableWidget(new StudioActionButton(x, y, w, message, primary, ignored -> press.run()));
    }

    private void loadPlatforms() {
        loading = true;
        var client = minecraft;
        runAsync(client, () -> {
            synchronized (backend) {
                checkActive();
                return List.copyOf(backend.platforms());
            }
        }, (result, failure) -> {
            loading = false;
            if (failure != null) error = MusicText.failure(failure, label("platform_failed"));
            else platforms = result;
            if (client.gui.screen() == this) update();
        });
    }

    private void checkActive() throws IOException {
        if (!source.id().equals(backend.activeId())) throw new MusicText.Failure("emotecraft_music.source.source_changed");
    }

    private void stepPlatform(int amount) {
        platformIndex = Math.clamp(platformIndex + amount, 0, platforms.size() - 1);
        error = null;
        update();
    }

    private void pasteJson() {
        String value = minecraft.keyboardHandler.getClipboard().strip();
        musicInfo = "";
        if (value.isEmpty() || value.charAt(0) != '{' || value.charAt(value.length() - 1) != '}')
            error = label("json_required");
        else if (value.length() > 8192) error = label("json_too_large");
        else { musicInfo = value; error = null; }
        update();
    }

    private void submit() {
        String platform = platforms.get(platformIndex), json = musicInfo, title = titleDraft.strip();
        var client = minecraft;
        saving = true;
        error = null;
        update();
        runAsync(client, () -> {
            synchronized (backend) {
                checkActive();
                return backend.importTrack(platform, json, title);
            }
        }, (value, failure) -> {
            saving = false;
            if (client.gui.screen() != this) return;
            if (failure != null) {
                error = MusicText.failure(failure, label("add_failed"));
                update();
            } else {
                added.accept(value);
                dismiss(() -> client.gui.setScreen(parent));
            }
        });
    }

    private void update() {
        if (save == null) return;
        boolean ready = !loading && !saving && !platforms.isEmpty();
        previous.active = ready && platformIndex > 0;
        next.active = ready && platformIndex + 1 < platforms.size();
        paste.active = ready;
        titleField.setEditable(ready);
        save.active = ready && !musicInfo.isEmpty();
        back.active = !saving;
    }

    @Override protected boolean handleKey(net.minecraft.client.input.KeyEvent event) {
        if (titleField.isFocused() && event.isConfirmation() && save.active) { submit(); return true; }
        return super.handleKey(event);
    }

    @Override public void onClose() { if (!saving) dismiss(() -> minecraft.gui.setScreen(parent)); }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, left, top, span, panelHeight);
        int content = left + 12, right = left + span - 12;
        text(g, getTitle(), content, top + 20, span - 92, StudioPalette.LABEL, StudioNanoVG.TITLE);
        text(g, label("active", source.name()), content, top + 36, span - 24, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        text(g, label("platform"), content, platformY + CONTROL_HEIGHT / 2f, 74, StudioPalette.LABEL, StudioNanoVG.BODY);
        Component platform = platforms.isEmpty() ? label(loading ? "loading" : "no_platforms")
                : Component.literal(platforms.get(platformIndex));
        StudioSkin.draw(g, "search", content + 104, platformY, right - content - 132, CONTROL_HEIGHT);
        text(g, platform, content + 111, platformY + CONTROL_HEIGHT / 2f, right - content - 147,
                StudioPalette.SECONDARY, StudioNanoVG.BODY);
        text(g, label(musicInfo.isEmpty() ? "paste_prompt" : "json_ready"), content, jsonY + CONTROL_HEIGHT / 2f,
                span - 134, StudioPalette.LABEL, StudioNanoVG.BODY);
        StudioSkin.draw(g, titleField.isFocused() ? "search_focus" : "search", content, titleY, span - 24, CONTROL_HEIGHT);
        int footerY = save.getY() + CONTROL_HEIGHT / 2;
        Component footer = error != null ? error : saving ? label("adding")
                : label("add_help");
        var type = StudioNanoVG.get();
        var lines = type.wrap(StudioTypography.separateScripts(footer.getString()), span - 119, StudioNanoVG.SMALL, 2);
        for (int i = 0; i < lines.size(); i++)
            type.draw(g, lines.get(i), content, footerY - (lines.size() - 1) * 6 + i * 12,
                    error == null ? StudioPalette.SECONDARY : StudioPalette.ERROR, StudioNanoVG.SMALL);
        if (error != null) offerTooltip(error, content, save.getY(), save.getX() - content, save.getHeight(), mx, my);
        extractControls(g, mx, my, delta);
    }
}
