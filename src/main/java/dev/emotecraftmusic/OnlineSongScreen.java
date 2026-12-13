package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;

import static dev.emotecraftmusic.MusicText.tr;

/** Song details and synchronized lyrics, shared by all online sources. */
final class OnlineSongScreen extends StudioListPanel {
    private static final Identifier COVER = Identifier.fromNamespaceAndPath("emotecraft_music", "details_cover");
    private final TrackSource track;
    private OnlineTrackDetails.Track metadata;
    private OnlineTrackDetails.Lyrics lyrics;
    private int[] cover;
    private boolean lyricsLoaded, lyricsFailed, coverLoaded, textured;
    private Button play, stop, follow;
    private MusicSeekBar seekBar;
    private SongLyricView lyricView;
    private int coverSize, coverY, infoX, titleSize, lyricHeading, lyricY, lyricHeight, timelineY;
    private boolean footerStatus;
    private List<String> titleLines = List.of();
    private String subtitle = "";
    private final Component origin;
    private Component status = Component.empty();
    private boolean statusError;

    OnlineSongScreen(Screen parent, MusicMod music, TrackSource track) {
        super(parent, music, tr("emotecraft_music.song.title"));
        this.track = track;
        origin = MusicText.trackMetadata(track);
        if (!track.isOnlineSong()) {
            lyricsLoaded = true;
            return;
        }
        try { metadata = OnlineTrackDetails.track(track); }
        catch (java.io.IOException e) { lyricsLoaded = lyricsFailed = true; }
    }

    @Override protected void init() {
        super.init();
        int footer = bottom - 31;
        timelineY = footer - 33;
        int panelHeight = bottom - top;
        coverY = top + 13;
        coverSize = Math.min(span / 4, panelHeight >= 260 ? 56 : panelHeight >= 200 ? 38 : 0);
        lyricHeading = coverY + Math.max(29, coverSize) + 5;
        lyricY = lyricHeading + 22;
        footerStatus = span >= 378;
        lyricHeight = Math.max(0, timelineY - lyricY - (footerStatus ? 4 : 15));
        infoX = coverSize > 0 ? left + coverSize + 12 : left;
        titleSize = span >= 270 ? 16 : 13;
        titleLines = StudioNanoVG.get().wrap(StudioTypography.separateScripts(MusicText.title(track).getString()),
                Math.max(1, left + span - infoX), titleSize, coverSize >= 56 ? 2 : 1);
        if (metadata != null) {
            String artists = OnlineTrackDetails.field(metadata.info(), "singer");
            String album = OnlineTrackDetails.field(metadata.info(), "albumName");
            subtitle = artists.isBlank() ? album : album.isBlank() ? artists : artists + " · " + album;
        }

        int w = Math.min(70, Math.max(28, (span - 84) / 3));
        seekBar = addRenderableWidget(new MusicSeekBar(left, timelineY, span, false, this::seek));
        button(tr("emotecraft_music.actions.more"), left, footer, w,
                () -> minecraft.gui.setScreen(new MusicActionsScreen(this, music, track)));
        play = addRenderableWidget(new StudioActionButton(left + w + 6, footer, w,
                tr("emotecraft_music.song.play"), true, ignored -> toggle()));
        stop = button(tr("emotecraft_music.studio.stop"), left + 2 * (w + 6), footer, w,
                () -> music.stop(minecraft, this::report));
        if (span >= 3 * w + 78) addRenderableWidget(new MusicVolumeSlider(music, left + span - 60, footer, 60));

        follow = null;
        if (lyricHeight > 15 && lyrics != null && !lyrics.empty()) {
            float offset = lyricView == null ? 0 : lyricView.offset();
            boolean following = lyricView == null || lyricView.following();
            lyricView = addRenderableWidget(new SongLyricView(left, lyricY, span, lyricHeight, lyrics, following, offset, this::seek));
            int followWidth = Math.min(100, span / 2);
            follow = button(tr("emotecraft_music.song.follow"), left + span - followWidth, lyricHeading,
                    followWidth, lyricView::resume);
        } else {
            lyricView = null;
            if (lyricHeight > 15 && lyricsFailed && metadata != null) {
                int retryWidth = Math.min(72, span / 2);
                button(tr("emotecraft_music.song.lyrics_retry"), left + span - retryWidth, lyricHeading,
                        retryWidth, () -> {
                            lyricsLoaded = lyricsFailed = false;
                            requestLyrics();
                            rebuildWidgets();
                        });
            }
        }
        if (cover != null && !textured) uploadCover();
        if (metadata != null && !loading()) {
            if (!lyricsLoaded) requestLyrics();
            else if (!coverLoaded && coverSize > 0) {
                load(() -> OnlineTrackDetails.coverPrepared(track, OnlineTrackDetails.presentation(metadata), music.sources()), pixels -> {
                    cover = pixels;
                    coverLoaded = true;
                }, failure -> coverLoaded = true);
            }
        }
        tickWindow();
    }

    private void requestLyrics() {
        load(() -> OnlineTrackDetails.loadLyrics(track, metadata, music.sources()), result -> {
            lyrics = result;
            lyricsLoaded = true;
        }, failure -> lyricsLoaded = lyricsFailed = true);
    }

    private void uploadCover() {
        int size = OnlineTrackDetails.COVER_SIZE;
        var image = new NativeImage(size, size, false);
        DynamicTexture texture = null;
        try {
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) image.setPixel(x, y, cover[y * size + x]);
            }
            texture = new DynamicTexture(() -> "Emotecraft Music details cover", image);
            minecraft.getTextureManager().register(COVER, texture);
            textured = true;
        } catch (RuntimeException e) {
            if (texture == null) image.close();
            else texture.close();
            cover = null;
        }
    }

    private boolean isCurrent(TrackSource other) {
        return other != null && track.kind() == other.kind() && track.value().equals(other.value());
    }

    private MusicMod.Playback currentPlayback() {
        var playback = music.playback(minecraft);
        return playback != null && isCurrent(playback.source()) ? playback : null;
    }

    private boolean seek(long revision, long millis) {
        boolean moved = music.seek(minecraft, revision, millis, this::report);
        if (moved) report(Component.empty(), false);
        tickWindow();
        return moved;
    }

    private void toggle() {
        if (isCurrent(music.preparing())) music.stop(minecraft, this::report);
        else if (!music.busy()) {
            if (currentPlayback() != null) {
                if (music.togglePause(minecraft, this::report)) report(Component.empty(), false);
            } else {
                if (lyricView != null) lyricView.resume();
                music.start(minecraft, track, (message, failed) -> report(failed ? message : Component.empty(), failed));
            }
        }
        tickWindow();
    }

    private void report(Component message, boolean error) {
        status = message;
        statusError = error;
    }

    @Override protected void tickWindow() { updateTransport(currentPlayback()); }

    private void updateTransport(MusicMod.Playback playback) {
        boolean busy = music.busy();
        boolean preparing = isCurrent(music.preparing());
        play.active = preparing || !busy && (playback == null || playback.position() >= 0);
        play.setMessage(tr(preparing ? "emotecraft_music.studio.cancel" : playback == null ? "emotecraft_music.song.play"
                : playback.paused() ? "emotecraft_music.player.resume" : "emotecraft_music.player.pause"));
        stop.active = stop.visible = playback != null && !busy;
        seekBar.update(playback, -1, busy);
        if (lyricView != null) {
            lyricView.update(playback, playback == null ? 0 : music.hud().lyricOffset(playback.source()), busy);
            follow.active = follow.visible = lyricView.canFollow() && !lyricView.following();
        }
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (lyricView != null) {
            if (event.isEscape() && lyricView.canFollow() && !lyricView.following()) {
                lyricView.resume();
                return true;
            }
            if (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN) {
                lyricView.scrollBy((event.key() == InputConstants.KEY_PAGEUP ? -1 : 1) * Math.max(29, lyricHeight - 17));
                return true;
            }
        }
        if (event.key() == InputConstants.KEY_SPACE && (getFocused() == null || getFocused() == lyricView)) {
            if (play.active) toggle();
            return true;
        }
        return super.handleKey(event);
    }

    @Override protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        return lyricView != null && sy != 0 && mx >= left && mx < left + span && my >= lyricY && my < lyricY + lyricHeight
                && lyricView.scrollBy(-Math.clamp(sy, -3, 3) * 29);
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        if (coverSize > 0) {
            StudioSkin.draw(g, "emphasis", left, coverY, coverSize, coverSize);
            if (textured) StudioSkin.image(g, COVER, left, coverY, coverSize, coverSize, FilterMode.LINEAR);
            else if (!music.hud().drawCover(g, track, left, coverY, coverSize) && coverSize >= 18) {
                int inset = (coverSize - 18) / 2;
                StudioSkin.draw(g, "note", left + inset, coverY + inset, 18, 18);
            }
        }
        var type = StudioNanoVG.get();
        int y = coverY + 11;
        for (String line : titleLines) {
            type.draw(g, line, infoX, y, StudioPalette.LABEL, titleSize);
            y += titleSize + 3;
        }
        var byline = origin.copy();
        if (!subtitle.isBlank()) byline.append(" · ").append(subtitle);
        text(g, byline, infoX, y, left + span - infoX, StudioPalette.SECONDARY, 9);

        var playback = currentPlayback();
        updateTransport(playback);
        if (lyricHeight > 15) {
            g.fill(left, lyricHeading - 3, left + span, lyricHeading - 2, StudioSkin.modulate(StudioPalette.SEPARATOR));
            text(g, tr("emotecraft_music.song.lyrics"), left, lyricHeading + 10, span / 2, StudioPalette.LABEL, 13);
            if (lyricView != null && lyricView.canJump() && !follow.visible && span >= 260) {
                String hint = tr("emotecraft_music.song.lyrics_seek_hint").getString();
                float hintWidth = type.width(hint, 9);
                if (hintWidth <= span / 2f) type.draw(g, hint, left + span - hintWidth, lyricHeading + 10, StudioPalette.SECONDARY, 9);
            }
            if (lyricView == null) {
                String key = !lyricsLoaded ? "loading" : lyricsFailed ? "lyrics_failed" : "no_lyrics";
                text(g, tr("emotecraft_music.song." + key), left + 2, lyricY + Math.min(18, lyricHeight / 2),
                        span - 4, StudioPalette.SECONDARY, 10);
            }
        }
        Component progress = isCurrent(music.preparing()) ? music.preparingStatus() : null;
        Component message = progress != null ? progress : status;
        if (progress == null && !statusError && playback != null) {
            message = tr(playback.position() < 0 ? "emotecraft_music.player.starting_audio"
                    : playback.paused() ? "emotecraft_music.player.paused" : "emotecraft_music.player.playing");
        }
        int statusX = footerStatus ? (stop.visible ? stop.getRight() : play.getRight()) + 10 : left + 4;
        int statusY = footerStatus ? play.getY() + play.getHeight() / 2 : timelineY - 7;
        text(g, message, statusX, statusY, left + span - statusX - (footerStatus ? 70 : 4),
                progress == null && statusError ? StudioPalette.ERROR : StudioPalette.SECONDARY, 9);
    }

    @Override public void removed() {
        super.removed();
        if (textured) minecraft.getTextureManager().release(COVER);
        textured = false;
    }
}
