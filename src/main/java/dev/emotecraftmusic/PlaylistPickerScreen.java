package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;

import static dev.emotecraftmusic.MusicText.tr;

final class PlaylistPickerScreen extends StudioListPanel {
    private final MusicLocalPlaylistPanel panel;
    private final TrackSource track;

    PlaylistPickerScreen(MusicActionsScreen parent, MusicMod music, TrackSource track) {
        super(parent, music, MusicLocalPlaylistPanel.label("add_to"));
        this.track = track;
        panel = new MusicLocalPlaylistPanel(music, this, this::rebuildWidgets, this::addRenderableWidget, this::tooltip, this::setInitialFocus,
                track, success -> {
            var store = music.localPlaylists();
            String result = success ? "added" : store.readFailed() ? "restore_failed" : "save_failed";
            parent.report(MusicLocalPlaylistPanel.label(result), !success);
            onClose();
        }, null);
    }

    @Override protected void init() {
        super.init();
        int toolbar = top + 42;
        panel.mount(left, span, toolbar, toolbar + 30, bottom - 35, StudioLayout.TRACK_STRIDE);
        button(tr("gui.cancel"), left, bottom - 29, 70, this::onClose);
    }

    @Override public void onClose() { if (!panel.savingPick()) super.onClose(); }

    @Override protected boolean scrollWindow(double x, double y, double sx, double sy) {
        return panel.scroll(x, y, sy) || super.scrollWindow(x, y, sx, sy);
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 14, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        text(g, MusicText.title(track), left, top + 29, span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        panel.extractStatus(g);
    }
}
