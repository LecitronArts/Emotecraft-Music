package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import static dev.emotecraftmusic.MusicText.tr;

/** Small task menu shared by the studio toolbar and the trailing track action. */
final class MusicActionsScreen extends StudioListPanel {
    private final TrackSource track;
    private Component status;
    private boolean error;
    private Button playback;
    private SstvScreen sstvScreen;
    private boolean showsCancel;

    MusicActionsScreen(Screen parent, MusicMod music, TrackSource track) {
        super(parent, music, track == null ? tr("emotecraft_music.actions.tools") : MusicText.title(track));
        this.track = track;
    }

    @Override protected void init() {
        super.init();
        span = Math.min(286, span);
        left = (width - span) / 2;
        int panelHeight = Math.min(track == null ? 233 : 198, height - 12);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        int half = (span - 6) / 2;
        int actions = top + 36;
        if (track == null) {
            action("queue", left, actions, half, this::showQueue);
            action("presets", left + half + 6, actions, span - half - 6, () -> show(new MusicPresetScreen(this, music)));
            action("settings", left, actions + 28, half, () -> show(new MusicPreferencesScreen(this, music)));
            playback = button(tr("emotecraft_music.actions.demo"), left + half + 6, actions + 28, span - half - 6,
                    this::playOrCancel);
            var speechSettings = button(tr("emotecraft_music.chat_speech.settings"), left, actions + 56, half,
                    () -> show(new ChatSpeechScreen(this, music)));
            tooltip(speechSettings, tr(music.chatSpeechSettings().enabled() ? "emotecraft_music.chat_speech.on"
                    : "emotecraft_music.chat_speech.off"));
            var sstv = button(SstvPanel.label("tab"), left + half + 6, actions + 56, span - half - 6,
                    this::showSstv);
            tooltip(sstv, SstvPanel.label("title"));
            button(VoiceChat.label("settings"), left, actions + 84, half,
                    () -> show(new VoiceSettingsScreen(this, music)));
            button(tr("emotecraft_music.mute.title"), left + half + 6, actions + 84, span - half - 6,
                    () -> show(new MutedPlayersScreen(this, music)));
            button(FileTransferScreen.label("title"), left, actions + 112, span,
                    () -> show(new FileTransferScreen(this, music)));
        } else {
            action("append", left, actions, half, () -> add(false));
            action("play_next", left + half + 6, actions, span - half - 6, () -> add(true));
            action("presets", left, actions + 28, half, () -> show(new MusicPresetScreen(this, music, track)));
            action("queue", left + half + 6, actions + 28, span - half - 6, this::showQueue);
            boolean details = track.isOnlineSong() && !(parent instanceof OnlineSongScreen);
            MusicScreen studio = studioParent();
            boolean clip = track.kind() == TrackSource.Kind.NETEASE_ONLINE && studio != null;
            int slot = (span - (details && clip ? 12 : details || clip ? 6 : 0)) / (1 + (details ? 1 : 0) + (clip ? 1 : 0));
            playback = button(tr("emotecraft_music.actions.play"), left, actions + 56, slot, this::playOrCancel);
            if (details) button(tr("emotecraft_music.song.lyrics"), left + slot + 6, actions + 56, slot,
                    () -> show(new OnlineSongScreen(this, music, track)));
            if (clip) action("clip", left + (slot + 6) * (details ? 2 : 1), actions + 56, slot,
                    () -> studio.openClip(track));
            button(MusicLocalPlaylistPanel.label("add_to"), left, actions + 81, span,
                    () -> show(new PlaylistPickerScreen(this, music, track)));
        }
        button(tr("emotecraft_music.studio.back"), left, bottom - 29, Math.min(64, span), this::onClose);
        tickWindow();
    }

    private boolean preparingThisTrack() {
        var pending = music.preparing();
        if (pending == null) return false;
        return track == null ? pending.kind() == TrackSource.Kind.DEMO
                : track.kind() == pending.kind() && track.value().equals(pending.value());
    }

    private void playOrCancel() {
        if (preparingThisTrack()) music.cancelLoading(minecraft, this::report);
        else if (!music.busy()) music.start(minecraft, track == null ? TrackSource.demo() : track, this::report);
        tickWindow();
    }

    @Override protected void tickWindow() {
        showsCancel = preparingThisTrack();
        playback.active = showsCancel || !music.busy();
        playback.setMessage(tr(showsCancel ? "emotecraft_music.studio.cancel"
                : track == null ? "emotecraft_music.actions.demo" : "emotecraft_music.actions.play"));
    }

    private void action(String label, int x, int y, int w, Runnable press) {
        button(tr("emotecraft_music.actions." + label), x, y, w, press);
    }

    private MusicScreen studioParent() {
        Screen source = parent;
        while (source instanceof StudioListPanel panel) source = panel.parent;
        return source instanceof MusicScreen studio ? studio : null;
    }

    private void showQueue() {
        MusicScreen studio = studioParent();
        (studio == null ? new MusicScreen(music) : studio).showQueue(minecraft);
    }

    private void showSstv() {
        if (sstvScreen == null) sstvScreen = new SstvScreen(this, music);
        show(sstvScreen);
    }

    private void show(Screen screen) { minecraft.gui.setScreen(screen); }

    private void add(boolean next) {
        if (next) music.queue().playNext(track);
        else music.queue().append(track);
        report(tr("emotecraft_music.actions.queued", music.queue().entries().size()), false);
    }

    void report(Component message, boolean failed) {
        status = message;
        error = failed;
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 19, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        if (status != null) text(g, status, left + 70, bottom - 18, span - 70, error ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }
}
