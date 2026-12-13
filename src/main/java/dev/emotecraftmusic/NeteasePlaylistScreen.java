package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import java.util.ArrayList;
import java.util.List;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.NeteaseAccountScreen.label;

final class NeteasePlaylistScreen extends StudioListPanel {
    private static final int REMOTE_PAGE = NeteaseMusic.PLAYLIST_PAGE_SIZE;
    private int listY, visibleRows, footerTextWidth;
    private int pagerFocus;
    private PageButton previous, next;
    private final List<AbstractButton> rowButtons = new ArrayList<>();
    private final StudioMotion.Value scrollMotion = new StudioMotion.Value(0);
    private final StudioMotion.Value pageArrival = new StudioMotion.Value(0);
    private final NeteaseMusic provider;
    private final NeteaseMusic.Playlist playlist;
    private List<NeteaseMusic.Playlist> lists = List.of();
    private List<TrackSource> songs = List.of();
    private int page, row, requestedPage;
    private boolean loaded, more;
    private Component error, playbackStatus;
    private boolean playbackFailed;
    private final boolean publicPlaylist;
    NeteasePlaylistScreen(Screen parent, MusicMod music, NeteaseMusic.Playlist playlist) {
        this(parent, music, playlist, false);
    }

    NeteasePlaylistScreen(Screen parent, MusicMod music, NeteaseMusic.Playlist playlist, boolean publicPlaylist) {
        super(parent, music, playlist == null ? label("my_playlists") : Component.literal(playlist.name()));
        this.publicPlaylist = publicPlaylist;
        this.playlist = playlist;
        provider = music.sources().netease();
    }

    @Override protected void init() {
        super.init();
        rowButtons.clear();
        previous = next = null;
        int headerHeight = bottom - top >= 156 ? 68 : 48;
        listY = top + headerHeight;
        int available = bottom - 38 - listY;
        visibleRows = Math.max(0, available / StudioLayout.TRACK_STRIDE);
        footerTextWidth = 0;
        int footerY = bottom - 28, right = left + span;
        int backWidth = Math.min(52, span / 3);
        button(tr("emotecraft_music.studio.back"), left, footerY, backWidth, this::onClose);
        if (!publicPlaylist && provider.account() == null) {
            loaded = false;
            lists = List.of();
            songs = List.of();
            page = row = pagerFocus = 0;
            error = null;
            int signInWidth = Math.min(76, span - backWidth - 6);
            if (signInWidth > 0) {
                var signIn = button(label("sign_in"), right - signInWidth, footerY, signInWidth,
                        () -> minecraft.gui.setScreen(new NeteaseAccountScreen(this, music)));
                signIn.active = NeteaseMusic.supported();
            }
            return;
        }
        if (!loaded && error == null && !loading()) requestPage(0);
        if (error != null) {
            int retryWidth = Math.min(58, span - backWidth - 6);
            if (retryWidth > 0) {
                var retry = button(label("retry"), right - retryWidth, footerY, retryWidth, () -> changePage(requestedPage));
                if (pagerFocus != 0) setInitialFocus(retry);
            }
            return;
        }
        if (playlist != null && loaded && !loading() && playlist.count() > 0) {
            button(tr("emotecraft_music.queue.play_playlist"), left + span - 86,
                    top + (headerHeight - 20) / 2, 86,
                    () -> music.confirmPlaylist(minecraft, this, this::playWholePlaylist));
        }
        if (loading() || !loaded || visibleRows == 0) return;
        int size = size();
        row = Math.clamp(row, 0, lastRow());
        scrollMotion.snap(row);
        for (int index = 0; index < size; index++) {
            if (playlist == null) {
                var entry = lists.get(index);
                addRow(NeteaseLibraryView.Row.playlist(entry), label("playlist_row", entry.name(), entry.count()),
                        () -> minecraft.gui.setScreen(new NeteasePlaylistScreen(this, music, entry, false)), index + 1 < size);
            } else {
                var song = songs.get(index);
                addRow(NeteaseLibraryView.Row.song(song), MusicText.listTitle(song),
                        () -> minecraft.gui.setScreen(new OnlineSongScreen(this, music, song)), index + 1 < size);
            }
        }
        int arrowWidth = Math.min(26, (span - backWidth - 12) / 2);
        if (arrowWidth >= 16 && (size > visibleRows || page > 0 || more)) {
            previous = addRenderableWidget(new PageButton(-1, right - 2 * arrowWidth - 4, footerY, arrowWidth, row > 0 || page > 0));
            next = addRenderableWidget(new PageButton(1, right - arrowWidth, footerY, arrowWidth, row < lastRow() || more));
            tooltip(previous, previous.getMessage());
            tooltip(next, next.getMessage());
            if (pagerFocus != 0) {
                var preferred = pagerFocus < 0 ? previous : next;
                var alternate = pagerFocus < 0 ? next : previous;
                if (preferred.active) setInitialFocus(preferred);
                else if (alternate.active) setInitialFocus(alternate);
            }
            footerTextWidth = span - backWidth - 2 * arrowWidth - 16;
        } else {
            footerTextWidth = span - backWidth - 16;
        }
        pagerFocus = 0;
        positionRows(0);
    }

    private final class PageButton extends AbstractButton {
        private final int direction;
        private final StudioMotion.Control motion = new StudioMotion.Control();

        PageButton(int direction, int x, int y, int width, boolean enabled) {
            super(x, y, width, StudioLayout.CONTROL_HEIGHT, label(direction < 0 ? "prev" : "next"));
            this.direction = direction;
            active = enabled;
        }

        @Override public void onPress(InputWithModifiers event) {
            if (minecraft.getLastInputType().isKeyboard() && isFocused()) pagerFocus = direction;
            step(direction);
        }

        @Override public boolean shouldTakeFocusAfterInteraction() {
            return children().contains(this) && super.shouldTakeFocusAfterInteraction();
        }

        @Override protected void updateWidgetNarration(NarrationElementOutput output) { defaultButtonNarrationText(output); }

        @Override protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            int x = getX(), y = getY(), w = getWidth(), h = getHeight();
            motion.overlay(g, x, y, w, h, active && isHovered(), active && isFocused());
            String icon = direction < 0 ? "previous" : "next";
            StudioSkin.draw(g, active ? icon : icon + "_disabled", x + (w - 15) / 2, y + (h - 15) / 2, 15, 15);
        }
    }

    private void addRow(NeteaseLibraryView.Row rowView, Component narration, Runnable action, boolean divider) {
        var control = addWidget(new AbstractButton(left, listY, span, StudioLayout.TRACK_STRIDE - 3, narration) {
            private final StudioMotion.Control motion = new StudioMotion.Control();

            @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
                return inRows(event.y()) && super.mouseClicked(event, doubleClick);
            }

            @Override public void onPress(InputWithModifiers event) {
                motion.press();
                action.run();
            }

            @Override protected void updateWidgetNarration(NarrationElementOutput output) { defaultButtonNarrationText(output); }

            @Override protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
                if (divider && getY() + StudioLayout.TRACK_STRIDE < rowsBottom()) NeteaseLibraryView.divider(g, getX(), getY(), getWidth(), getHeight());
                motion.overlay(g, getX(), getY(), getWidth(), getHeight(), isHovered(), isFocused());
                rowView.draw(g, getX(), getY(), getWidth(), getHeight(), true, false, true);
            }
        });
        rowButtons.add(control);
        tooltip(control, rowView.overflowHint(span, StudioLayout.TRACK_STRIDE - 3, false, true));
    }

    private int size() { return playlist == null ? lists.size() : songs.size(); }
    private int lastRow() { return StudioLayout.maxOffset(size(), visibleRows); }

    private void step(int direction) {
        if (direction < 0 ? row > 0 : row < lastRow()) moveRow(row + direction * visibleRows);
        else if (direction < 0 ? page > 0 : more) changePage(page + direction);
    }

    private boolean moveRow(int target) {
        int nextRow = Math.clamp(target, 0, lastRow());
        if (nextRow == row) return false;
        row = nextRow;
        pagerFocus = 0;
        if (previous != null) {
            previous.active = row > 0 || page > 0;
            next.active = row < lastRow() || more;
            if (getFocused() == previous && !previous.active && next.active) setInitialFocus(next);
            else if (getFocused() == next && !next.active && previous.active) setInitialFocus(previous);
        }
        return true;
    }

    @Override protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        if (sy == 0 || !loaded || loading() || error != null || visibleRows == 0
                || mx < left || mx >= left + span || !inRows(my)) return false;
        int delta = (int) Math.copySign(Math.ceil(Math.min(3, Math.abs(sy))), -sy);
        if (!moveRow(row + delta)) step(Integer.signum(delta));
        return true;
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (loaded && !loading() && error == null && visibleRows > 0) {
            int direction = StudioNavigation.remoteStep(event.key(), row, lastRow(), page > 0, more);
            if (direction != 0) {
                pagerFocus = direction;
                step(direction);
                return true;
            }
            int target = StudioNavigation.target(event.key(), row, visibleRows, lastRow(), false);
            if (target >= 0) { moveRow(target); return true; }
        }
        if (event.keycode() == InputConstants.KEYCODE_F5 && error != null && !loading()) {
            changePage(requestedPage);
            return true;
        }
        return super.handleKey(event);
    }

    private void changePage(int target) { requestPage(target); rebuildWidgets(); }

    private void requestPage(int target) {
        error = null;
        requestedPage = target;
        int offset = target * REMOTE_PAGE;
        if (playlist == null) load(() -> provider.playlists(offset), result -> {
            lists = result.rows();
            ready(target, result.more());
        }, this::failed);
        else load(() -> provider.playlistSongs(playlist, offset, publicPlaylist), result -> {
            songs = result;
            ready(target, offset + REMOTE_PAGE < playlist.count());
        }, this::failed);
    }

    private void playWholePlaylist() {
        var player = minecraft.player;
        reportPlayback(label("playlist_loading"), false);
        MusicMod.playlistNotice(minecraft, label("playlist_loading"), getTitle());
        load(() -> provider.allPlaylistSongs(playlist, publicPlaylist), tracks -> {
            if (player == null || minecraft.player != player) return;
            music.playPlaylist(minecraft, tracks, this::reportPlayback);
        }, failure -> {
            var message = MusicText.failure(failure, label("unavailable"));
            reportPlayback(message, true);
            MusicMod.playlistNotice(minecraft, tr("emotecraft_music.queue.playlist_notice_failed"), message);
        });
        rebuildWidgets();
    }

    private void reportPlayback(Component status, boolean failed) {
        playbackStatus = status;
        playbackFailed = failed;
        if (failed && minecraft.player != null) minecraft.gui.chatListener().handleSystemMessage(status, false);
    }

    private void ready(int target, boolean next) {
        playbackStatus = null;
        playbackFailed = false;
        pageArrival.snap(loaded ? Integer.compare(target, page) * 12 : 0);
        row = target < page ? lastRow() : 0;
        page = target;
        more = next;
        loaded = true;
    }
    private void failed(Exception failure) {
        var message = MusicText.failure(failure, label("unavailable"));
        if (!loaded) error = message;
        else { // Keep the current page navigable. Repeating the page gesture retries the request.
            playbackStatus = message;
            playbackFailed = true;
        }
    }

    private int rowsBottom() { return listY + visibleRows * StudioLayout.TRACK_STRIDE; }

    private boolean inRows(double y) { return y >= listY && y < rowsBottom(); }

    private void positionRows(int arrival) {
        int scrollPixels = Math.round(scrollMotion.approach(row, StudioMotion.LIST_SCROLL) * StudioLayout.TRACK_STRIDE);
        for (int i = 0; i < rowButtons.size(); i++) {
            var button = rowButtons.get(i);
            int y = listY + i * StudioLayout.TRACK_STRIDE - scrollPixels + arrival;
            button.setY(y);
            button.visible = y < rowsBottom() && y + button.getHeight() > listY;
            if (!button.visible && getFocused() == button) setFocused(null);
        }
    }

    private void extractRows(GuiGraphicsExtractor g, int mx, int my, float delta) {
        positionRows(Math.round(pageArrival.approach(0, StudioMotion.LIST_SCROLL)));
        g.enableScissor(left, listY, left + span, rowsBottom());
        try {
            for (var button : rowButtons) {
                if (button.visible) button.extractRenderState(g, mx, inRows(my) ? my : -1, delta);
            }
        } finally {
            g.disableScissor();
        }
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        var account = provider.account();
        int header = listY - top;
        int artwork = header >= 68 ? 44 : 29;
        int artY = top + (header - artwork) / 2 - 2;
        if (playlist != null) StudioTrackArtwork.drawNetease(g, playlist.cover(), left, artY, artwork, false, "rail_library");
        else StudioTrackArtwork.drawNetease(g, account == null ? "" : account.avatar(), left, artY,
                artwork, account != null, account == null ? "rail_library" : "account");
        int titleX = left + artwork + 10;
        int titleWidth = left + span - titleX - (playlist != null && loaded && !loading() && error == null && playlist.count() > 0 ? 92 : 0);
        text(g, getTitle(), titleX, artY + artwork / 2 - 6, titleWidth, StudioPalette.LABEL,
                header >= 68 ? StudioNanoVG.TITLE : StudioNanoVG.SECTION);
        Component byline = playbackStatus != null ? playbackStatus : playlist != null ? label("song_count", playlist.count())
                : account == null ? label("title") : Component.literal(account.displayName());
        text(g, byline, titleX, artY + artwork / 2 + 8, titleWidth, playbackStatus != null && playbackFailed ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        g.fill(left, listY - 3, left + span, listY - 2, StudioSkin.modulate(StudioPalette.SEPARATOR));

        Component message = !NeteaseMusic.supported() ? label("unsupported")
                : !publicPlaylist && account == null ? label("playlist_sign_in")
                : error != null ? error : loading() ? label("playlist_loading")
                : size() == 0 ? label("playlist_empty") : null;
        if (message != null) {
            boolean failed = error != null || !NeteaseMusic.supported();
            NeteaseLibraryView.state(g, left, listY, span, bottom - 36 - listY, failed ? "warning" : "rail_library",
                    message, Component.empty(), loading(), failed);
        } else if (visibleRows == 0) {
            NeteaseLibraryView.state(g, left, listY, span, bottom - 36 - listY, "rail_library",
                    label("enlarge"), Component.empty(), false, false);
        } else {
            extractRows(g, mx, my, delta);
            if (footerTextWidth <= 0 || size() == 0) return;
            int start = page * REMOTE_PAGE + row + 1;
            int end = start + Math.min(visibleRows, size() - row) - 1;
            var range = playlist == null ? label("item_range", start, end)
                    : tr("emotecraft_music.studio.page_range", start, end, playlist.count());
            text(g, range, left + Math.min(52, span / 3) + 7, bottom - 18, footerTextWidth, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
    }
}
