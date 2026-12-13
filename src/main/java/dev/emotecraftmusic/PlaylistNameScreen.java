package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.emotecraftmusic.MusicText.tr;

final class PlaylistNameScreen extends StudioListPanel {
    private final UUID editing;
    private final Supplier<List<TrackSource>> tracks;
    private final Consumer<UUID> saved;
    private String name;
    private EditBox input;
    private Button save, cancel;
    private Component error;
    private boolean saving;

    PlaylistNameScreen(Screen parent, MusicMod music, LocalPlaylists.Playlist playlist,
                       Supplier<List<TrackSource>> tracks, Consumer<UUID> saved) {
        super(parent, music, MusicLocalPlaylistPanel.label(playlist == null ? "new" : "rename"));
        this.editing = playlist == null ? null : playlist.id();
        this.name = playlist == null ? "" : playlist.name();
        this.tracks = tracks;
        this.saved = saved;
    }

    @Override protected void init() {
        super.init();
        span = Math.min(span, 286);
        left = (width - span) / 2;
        int panelHeight = Math.min(height - 12, 142);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        var description = MusicLocalPlaylistPanel.label("name");
        input = addRenderableWidget(new EditBox(new StudioInputFont(font), left + 8,
                fieldY() + 10 - StudioInputFont.CENTER_OFFSET, span - 16, 13, description));
        fieldPadding(input, 8);
        input.setBordered(false);
        input.setMaxLength(LocalPlaylists.MAX_NAME);
        input.setHint(description.copy().withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        input.setTextColor(StudioPalette.LABEL);
        input.setTextShadow(false);
        input.setValue(name);
        cancel = button(tr("gui.cancel"), left, bottom - 29, 72, this::onClose);
        save = addRenderableWidget(new StudioActionButton(left + span - 72, bottom - 29, 72,
                MusicLocalPlaylistPanel.label("save"), true, ignored -> save()));
        input.setResponder(value -> {
            name = value;
            validateName();
        });
        validateName();
    }

    @Override protected void setInitialFocus() { setFocused(input); }

    private int fieldY() { return top + 35; }

    private void validateName() {
        error = null;
        try {
            if (music.localPlaylists().nameTaken(LocalPlaylists.cleanName(name), editing)) {
                error = MusicLocalPlaylistPanel.label("duplicate");
            }
        } catch (IllegalArgumentException e) {
            if (!name.isEmpty()) error = MusicLocalPlaylistPanel.label("invalid_name");
        }
        cancel.active = input.active = !saving;
        input.setEditable(!saving);
        save.active = !saving && !name.isBlank() && error == null;
    }

    private void save() {
        if (!save.active) return;
        var store = music.localPlaylists();
        if (editing != null) {
            if (store.rename(editing, name)) finish(editing);
            return;
        }
        saving = true;
        validateName();
        var result = new CompletableFuture<Boolean>();
        UUID id = store.create(name, tracks.get(), result);
        result.thenAccept(success -> minecraft.execute(() -> {
            if (minecraft.gui.screen() == this) finish(success ? id : null);
        }));
    }

    private void finish(UUID result) {
        dismiss(() -> {
            minecraft.gui.setScreen(parent);
            saved.accept(result);
        });
    }

    @Override public void onClose() { if (!saving) super.onClose(); }

    @Override protected boolean handleKey(KeyEvent event) {
        if (event.isConfirmation() && getFocused() instanceof EditBox && save.active) {
            save();
            return true;
        }
        return super.handleKey(event);
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 18, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        StudioSkin.draw(g, input.isFocused() ? "search_focus" : "search", left, fieldY(), span, StudioLayout.CONTROL_HEIGHT);
        if (error != null) text(g, error, left, fieldY() + 34, span, StudioPalette.ERROR, StudioNanoVG.SMALL);
    }
}
