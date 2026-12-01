package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.emotecraftmusic.StudioLayout.BADGE_SIZE;
import static dev.emotecraftmusic.StudioLayout.CONTENT_TEXT_INSET;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;
import static dev.emotecraftmusic.StudioLayout.HEADER_CENTER_Y;
import static dev.emotecraftmusic.StudioLayout.centeredTop;
import static dev.emotecraftmusic.StudioLayout.GAP;
import static dev.emotecraftmusic.StudioLayout.PLAYER_HEIGHT;
import static dev.emotecraftmusic.StudioLayout.RAIL_WIDTH;

import static dev.emotecraftmusic.MusicText.tr;

final class MusicScreen extends StudioWindow {
    private static final int ON_SURFACE = StudioPalette.LABEL;
    private static final int MUTED = StudioPalette.SECONDARY;
    private static final int PRIMARY = StudioPalette.ACCENT;
    private static final int ERROR = StudioPalette.ERROR;
    private static final int MAX_TRACKS = 1000;
    private static final int DIVIDER = StudioPalette.SEPARATOR;
    private static final int DISABLED = StudioPalette.TERTIARY;
    private static final int ON_PRIMARY = StudioPalette.ON_ACCENT;
    private static final int ICON_SIZE = 16;
    private static final String LINK_ICON = "rail_link";
    private static final int FIELD_TEXT_X = 23;
    private static final int FIELD_END_INSET = 8;
    private final MusicMod music;
    private CustomMusicSourceScreen.Snapshot sources;
    private Component sourceError;
    private boolean loadingSources;
    private StudioButton manageSources, importPlaylist, addTrack;
    private static final int SUGGESTION_HEADER = 15;
    private static final int SUGGESTION_GAP = 3;
    private static final int SUGGESTION_BLOCK = 0x1271606c;
    private static final int SUGGESTION_HOVER = 0x2171606c;
    private static final int SUGGESTION_SELECTED = 0x2da72b4d;
    private static final int SUGGESTION_DELETE_SIZE = 12;
    private static final int MAX_SUGGESTIONS = 5;
    private StudioInputFont studioFont;
    private final List<StudioButton> navigation = new ArrayList<>();
    private final List<StudioButton> rows = new ArrayList<>();
    private final List<StudioActionButton> rowActions = new ArrayList<>();
    private StudioActionButton tools;
    private List<String> library = List.of();
    private List<TrackSource> filtered = List.of();
    private List<TrackSource> results = List.of();
    private CustomMusicSources.PlaylistImport lastPlaylist;
    private final StudioMotion.Value selectedTab = new StudioMotion.Value(0);
    private long tabChanged, listChanged;
    private final int[] tabOffsets = new int[Tab.values().length];
    private Tab tab = Tab.LOCAL;
    private String keywords = "", link = "";
    private EditBox input;
    private List<String> searchSuggestions = List.of();
    private boolean suggestionsDismissed;
    private int selectedSuggestion = -1;
    private StudioButton submit, clearFilter;
    private boolean searching, picking, confirmingClear;

    private String submittedSearch = "";
    private long searchRevision, sourceRefreshRevision;
    private Component searchError;
    private String query = "";
    private Component status;
    private TrackSource playing;
    private boolean statusError;
    private boolean truncated;
    private StudioLayout layout;
    private int x, y, bodyX, bodyWidth, searchY, rowY, pagerY, playerY, offset;
    private StudioButton previous, next, stop, pause, cancelClear;
    private final MusicQueuePanel queuePanel;
    private MusicVolumeSlider volume;
    private MusicSeekBar seekBar;

    MusicScreen(MusicMod music) {
        super(tr("emotecraft_music.studio.screen"));
        this.music = music;
        queuePanel = new MusicQueuePanel(music, this::tooltip);
    }

    @Override
    protected void init() {
        if (studioFont == null) studioFont = new StudioInputFont(font);
        if (tab == Tab.LOCAL) readLibrary();
        layout = StudioLayout.fit(width, height);
        x = (width - layout.width()) / 2;
        y = (height - layout.height()) / 2;
        bodyX = x + layout.bodyX();
        bodyWidth = layout.bodyWidth();
        searchY = y + layout.toolbarY();
        rowY = y + (tab == Tab.QUEUE ? MusicQueuePanel.listY(layout) : layout.listY());
        pagerY = y + layout.pagerY();
        playerY = y + layout.playerY();
        rows.clear();
        rowActions.clear();
        navigation.clear();
        previous = null;

        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) {
            Tab target = tabs[i];
            int available = bodyWidth - (tabs.length - 1) * (GAP / 2);
            int left = layout.rail() ? x + 9 : bodyX + i * available / tabs.length + i * (GAP / 2);
            int top = y + layout.navY(i);
            int span = layout.rail() ? RAIL_WIDTH - 18 : (i + 1) * available / tabs.length - i * available / tabs.length;
            var nav = button(left, top, span, CONTROL_HEIGHT, target.label, Kind.NAV, () -> switchTab(target));
            nav.selected = tab == target;
            if (target == Tab.QUEUE) tooltip(nav, target.title);
            navigation.add(nav);
        }
        boolean custom = tab == Tab.SOURCE;
        var active = custom ? activeSource() : null;
        boolean showSearch = active != null && active.canSearch();
        Component actionLabel = custom && !showSearch ? tr("emotecraft_music.source.manage") : tab.action;
        int actionWidth = Math.clamp((int) Math.ceil(StudioNanoVG.get().width(actionLabel.getString(), StudioNanoVG.BODY))
                + 18, 44, 60);
        int right = bodyX + bodyWidth;
        int fieldRight = right - actionWidth - GAP;
        int sourceActionsY = y + (showSearch ? layout.sourceActionsY() : layout.toolbarY());
        int sourceActionsHeight = showSearch ? layout.sourceActionsHeight() : CONTROL_HEIGHT;
        if (showSearch) rowY = y + layout.sourceListY();
        int fieldLeft = bodyX;
        input = null;
        searchSuggestions = List.of();
        selectedSuggestion = -1;
        clearFilter = null;
        manageSources = null;
        importPlaylist = null;
        addTrack = null;
        if ((!custom && tab != Tab.HISTORY && tab != Tab.QUEUE) || showSearch) {
            int clearInset = tab == Tab.LOCAL ? CONTROL_HEIGHT : 0;
            input = addRenderableWidget(new EditBox(studioFont, fieldLeft + FIELD_TEXT_X, searchY + CONTROL_HEIGHT / 2 - StudioInputFont.CENTER_OFFSET,
                    Math.max(1, fieldRight - fieldLeft - FIELD_TEXT_X - FIELD_END_INSET - clearInset), 13,
                    showSearch ? tab.action : tab.title));
            input.setBordered(false);
            input.setMaxLength(tab == Tab.LINK ? 8192 : SearchHistory.MAX_QUERY_LENGTH);
            input.setHint(tab.hint.copy().withStyle(style -> style.withColor(MUTED)));
            input.setValue(switch (tab) { case LOCAL -> query; case SOURCE -> keywords; case LINK -> link; default -> ""; });
            input.setTextColor(ON_SURFACE);
            input.setTextShadow(false);
            if (showSearch) refreshSuggestions();
            input.setResponder(value -> {
                switch (tab) {
                    case LOCAL -> { query = value; offset = 0; filter(); }
                    case SOURCE -> {
                        keywords = value;
                        suggestionsDismissed = false;
                        refreshSuggestions();
                        update();
                    }
                    case LINK -> link = value;
                    default -> { }
                }
            });
            if (tab == Tab.LOCAL) {
                Component label = tr("emotecraft_music.studio.clear_filter");
                clearFilter = button(fieldRight - CONTROL_HEIGHT, searchY, CONTROL_HEIGHT, CONTROL_HEIGHT,
                        label, Kind.CLEAR_FILTER, this::clearLocalFilter);
                tooltip(clearFilter, label);
            }
        }
        if (custom) {
            submit = showSearch ? button(right - actionWidth, searchY, actionWidth, CONTROL_HEIGHT,
                    tab.action, Kind.PRIMARY, this::submit) : null;
            if (showSearch && !active.searchable()) {
                tooltip(submit, tr("emotecraft_music.source.catalog_hint"));
            }
            Component manageLabel = tr("emotecraft_music.source.manage");
            if (active != null) {
                int gap = bodyWidth < 240 ? 4 : GAP;
                int available = bodyWidth - 2 * gap;
                int addWidth = available * 3 / 10;
                int importWidth = available * 4 / 10;
                int manageWidth = available - addWidth - importWidth;
                addTrack = button(bodyX, sourceActionsY, addWidth, sourceActionsHeight,
                        tr("emotecraft_music.source.add_track"), showSearch ? Kind.OUTLINE : Kind.PRIMARY,
                        this::addSourceTrack);
                importPlaylist = button(bodyX + addWidth + gap, sourceActionsY, importWidth, sourceActionsHeight,
                        tr("emotecraft_music.source.import_playlist"), Kind.OUTLINE, this::openPlaylistImport);
                tooltip(importPlaylist, tr("emotecraft_music.playlist.title"));
                manageSources = button(right - manageWidth, sourceActionsY, manageWidth, sourceActionsHeight,
                        manageLabel, Kind.OUTLINE, this::openSourceManager);
            } else {
                manageSources = button(right - actionWidth, searchY, actionWidth, CONTROL_HEIGHT,
                        manageLabel, Kind.PRIMARY, this::openSourceManager);
            }
        } else if (tab == Tab.QUEUE) {
            submit = null;
            queuePanel.mount(bodyX, bodyWidth, searchY, rowY, y + layout.listBottom(), layout.rowHeight(), this::addRenderableWidget);
        } else {
            submit = button(right - actionWidth, searchY, actionWidth, CONTROL_HEIGHT, tab.action,
                    tab == Tab.HISTORY ? Kind.OUTLINE : Kind.PRIMARY, this::submit);
        }
        cancelClear = tab == Tab.HISTORY ? button(right - actionWidth - 53, searchY, 49, CONTROL_HEIGHT,
                tr("emotecraft_music.studio.cancel"), Kind.TEXT, () -> { confirmingClear = false; update(); }) : null;
        int rowCount = tab == Tab.QUEUE ? 0 : StudioLayout.rowsBetween(rowY, y + layout.listBottom(), layout.rowHeight());
        for (int i = 0; i < rowCount; i++) {
            int index = i;
            int rowTop = rowY + layout.rowHeight() * i;
            int actionSpan = Math.min(48, bodyWidth / 4);
            rows.add(button(bodyX, rowTop, bodyWidth - actionSpan - 13, layout.rowHeight() - 3, tr("emotecraft_music.studio.track"), Kind.ROW, () -> {
                int selected = offset + index;
                if (selected >= filtered.size()) return;
                var source = filtered.get(selected);
                if (source.kind() == TrackSource.Kind.SOURCE) minecraft.gui.setScreen(new OnlineSongScreen(this, music, source));
                else music.start(minecraft, source, this::report);
            }));
            rowActions.add(addRenderableWidget(new StudioActionButton(right - actionSpan - 8, rowTop,
                    actionSpan, layout.rowHeight() - 3, tr("emotecraft_music.actions.more"), false, null, ignored -> {
                        int selected = offset + index;
                        if (selected < filtered.size()) openActions(filtered.get(selected));
                    })));
        }
        int toolsWidth = layout.rail() ? RAIL_WIDTH - 18 : 53;
        int toolsX = layout.rail() ? x + 9 : right - toolsWidth;
        int toolsY = layout.rail() ? y + layout.railToolsY()
                : y + centeredTop(HEADER_CENTER_Y, CONTROL_HEIGHT);
        tools = addRenderableWidget(new StudioActionButton(toolsX, toolsY, toolsWidth,
                tr("emotecraft_music.actions.tools"), false, ignored -> openActions(null)));
        int pagerRight = layout.compactHeight() ? toolsX - 5 : right;
        int pagerButtonWidth = layout.compactHeight() ? CONTROL_HEIGHT : 24;
        previous = button(pagerRight - 2 * pagerButtonWidth - 4, pagerY, pagerButtonWidth, CONTROL_HEIGHT,
                tr("emotecraft_music.studio.previous"), Kind.PREVIOUS, () -> page(-1));
        next = button(pagerRight - pagerButtonWidth, pagerY, pagerButtonWidth, CONTROL_HEIGHT,
                tr("emotecraft_music.studio.next"), Kind.NEXT, () -> page(1));
        int transportX = layout.rail() ? bodyX : right - 55;
        int transportY = playerY + centeredTop(PLAYER_HEIGHT / 2, CONTROL_HEIGHT);
        stop = button(transportX, transportY, 55, CONTROL_HEIGHT, tr("emotecraft_music.studio.stop"), Kind.TRANSPORT,
                () -> music.stop(minecraft, this::report));
        pause = button(transportX, transportY, 26, CONTROL_HEIGHT, Component.empty(), Kind.PAUSE,
                () -> music.togglePause(minecraft, (message, error) -> {
                    if (error) minecraft.gui.chatListener().handleSystemMessage(message, false);
                }));
        tooltip(stop, stop.getMessage());
        int volumeX = (layout.rail() ? right : transportX - GAP) - 56;
        volume = addRenderableWidget(new MusicVolumeSlider(music, volumeX, transportY, 56));
        int seekX = playerLeft() + BADGE_SIZE + (layout.rail() ? 7 : 3);
        int seekWidth = volumeX - GAP - seekX - (layout.rail() ? 3 : 0);
        seekBar = seekWidth >= 28 ? addRenderableWidget(new MusicSeekBar(seekX, playerY + PLAYER_HEIGHT / 2 + 1,
                seekWidth, true, (revision, millis) -> music.seek(minecraft, revision, millis, (message, error) -> {
                    if (error) minecraft.gui.chatListener().handleSystemMessage(message, false);
                }))) : null;
        if (seekBar != null) seekBar.visible = false;
        filter();
    }

    private void openActions(TrackSource source) {
        minecraft.gui.setScreen(new MusicActionsScreen(this, music, source));
    }

    private CustomMusicSources.Source activeSource() {
        return sources == null ? null : sources.active();
    }

    private void openSourceManager() {
        minecraft.gui.setScreen(new CustomMusicSourceScreen(this, music.sources().custom(), this::refreshSources));
    }

    private void clearSourceResults() {
        searchRevision++;
        searching = false;
        submittedSearch = "";
        searchError = null;
        results = List.of();
        tabOffsets[Tab.SOURCE.ordinal()] = 0;
        if (tab == Tab.SOURCE) offset = 0;
    }

    private void refreshSources() {
        loadingSources = true;
        sourceError = null;
        if (tab == Tab.SOURCE) filter();
        var client = minecraft;
        var backend = music.sources().custom();
        long revision = ++sourceRefreshRevision;
        CustomMusicSourceScreen.runAsync(client, () -> CustomMusicSourceScreen.read(backend), (snapshot, failure) -> {
            if (sourceRefreshRevision != revision) return;
            loadingSources = false;
            sourceError = failure == null ? null : tr("emotecraft_music.source.list_failed");
            var prior = activeSource();
            sources = snapshot;
            if (!java.util.Objects.equals(prior, activeSource())) {
                lastPlaylist = null;
                clearSourceResults();
            }
            if (client.gui.screen() == this && tab == Tab.SOURCE) {
                boolean editing = input != null && input.isFocused();
                boolean managing = manageSources != null && manageSources.isFocused();
                rebuildWidgets();
                if (editing && input != null) setInitialFocus(input);
                else if (managing) setInitialFocus(manageSources);
                else if (client.getLastInputType().isKeyboard()) setInitialFocus(navigation.get(Tab.SOURCE.ordinal()));
            }
        });
    }


    private void openPlaylistImport() {
        var source = activeSource();
        if (tab != Tab.SOURCE || loadingSources || source == null) return;
        minecraft.gui.setScreen(new MusicPlaylistImportScreen(this, music.sources().custom(), source, lastPlaylist, playlist -> {
            if (tab != Tab.SOURCE || !source.equals(activeSource())) return;
            clearSourceResults();
            lastPlaylist = playlist;
            results = playlist.tracks();
            listChanged = System.nanoTime();
        }));
    }

    private void addSourceTrack() {
        var source = activeSource();
        if (tab != Tab.SOURCE || loadingSources || source == null) return;
        minecraft.gui.setScreen(new CustomMusicTrackScreen(this, music.sources().custom(), source, track -> {
            if (tab != Tab.SOURCE || !source.equals(activeSource())) return;
            clearSourceResults();
            results = List.of(track);
            listChanged = System.nanoTime();
        }));
    }

    private StudioButton button(int x, int y, int w, int h, Component text, Kind kind, Runnable action) {
        return addRenderableWidget(new StudioButton(x, y, w, h, text, kind, action));
    }

    void showQueue(Minecraft client) {
        if (client.gui.screen() == this) {
            switchTab(Tab.QUEUE);
        } else {
            selectTab(Tab.QUEUE);
            client.gui.setScreen(this);
        }
    }

    private void switchTab(Tab target) {
        if (!selectTab(target)) return;
        boolean keyboard = minecraft.getLastInputType().isKeyboard();
        rebuildWidgets();
        if (keyboard) setInitialFocus(navigation.get(target.ordinal()));
        if (target == Tab.SOURCE) refreshSources();
    }

    private boolean selectTab(Tab target) {
        if (tab == target) return false;
        if (tab == Tab.QUEUE && queuePanel.cancelDrag()) setDragging(false);
        tabOffsets[tab.ordinal()] = offset;
        tab = target;
        suggestionsDismissed = false;
        tabChanged = System.nanoTime();
        offset = tabOffsets[target.ordinal()];
        confirmingClear = false;
        return true;
    }

    private void clearLocalFilter() {
        input.setValue("");
        setInitialFocus(input);
    }

    private void submit() {
        switch (tab) {
            case LOCAL -> chooseLocal();
            case QUEUE -> { }
            case SOURCE -> searchOnline();
            case LINK -> {
                try { openActions(AudioSources.link(link)); }
                catch (MusicText.Failure e) { report(e.message(), true); }
            }
            case HISTORY -> {
                if (!confirmingClear) { confirmingClear = true; update(); return; }
                confirmingClear = false;
                var saved = music.history().clear();
                offset = 0;
                filter();
                saved.whenCompleteAsync((ignored, error) -> report(tr(error == null
                        ? "emotecraft_music.studio.history_cleared" : "emotecraft_music.studio.history_clear_failed"),
                        error != null), minecraft::execute);
            }
        }
    }

    private void searchOnline() {
        String term = keywords.strip();
        var source = activeSource();
        if (term.isEmpty() || searching || loadingSources || source == null || !source.canSearch()) return;
        music.recordSearch(term);
        dismissSuggestions();
        String sourceId = source.id();
        long revision = ++searchRevision;
        submittedSearch = term;
        searching = true;
        searchError = null;
        results = List.of();
        offset = 0;
        tabOffsets[Tab.SOURCE.ordinal()] = 0;
        filter();
        var client = minecraft;
        CustomMusicSourceScreen.runAsync(client, () -> music.sources().search(term, sourceId), (loaded, failure) -> {
            if (searchRevision != revision) return;
            searching = false;
            results = failure == null ? List.copyOf(loaded) : List.of();
            searchError = failure == null ? null : MusicText.failure(failure, tr("emotecraft_music.studio.search_failed"));
            listChanged = System.nanoTime();
            if (client.gui.screen() == this && tab == Tab.SOURCE) filter();
        });
    }

    private void openClip(TrackSource track) {
        var client = minecraft;
        client.gui.setScreen(new MusicClipScreen(this, track, new MusicClipScreen.Hooks() {
            @Override public long durationMillis(TrackSource source) throws IOException, InterruptedException {
                return music.sources().clipDuration(source);
            }
            @Override public MusicClipScreen.PreparedClip prepare(TrackSource source, AudioClip clip) throws IOException, InterruptedException {
                return music.sources().prepareClip(source, clip);
            }
            @Override public Runnable preview(MusicClipScreen.PreparedClip prepared) throws IOException {
                return MusicClipPreview.play(client, MusicTracks.sound(prepared.animation()));
            }
            @Override public void apply(TrackSource source, AudioClip clip, MusicClipScreen.PreparedClip prepared) {
                try {
                    var saved = music.tracks().saveClip(source, prepared.animation());
                    readLibrary();
                    filter();
                    music.startPrepared(client, saved, prepared.animation(), MusicScreen.this::report);
                } catch (IOException e) {
                    report(MusicText.failure(e, tr("emotecraft_music.actions.clip_save_failed")), true);
                }
            }
        }));
    }

    private void chooseLocal() {
        if (picking || music.busy()) return;
        picking = true;
        var client = minecraft;
        try {
            var labels = new LocalFilePicker.Labels(tr("emotecraft_music.picker.title").getString(),
                    tr("emotecraft_music.picker.audio").getString(), tr("emotecraft_music.picker.all").getString());
            LocalFilePicker.choose(labels, (file, failure) -> client.execute(() -> {
                picking = false;
                if (client.gui.screen() != this) return;
                if (failure) report(tr("emotecraft_music.studio.picker_failed"), true);
                else if (file != null) openClip(new TrackSource(TrackSource.Kind.FILE, file.getAbsolutePath(), file.getName()));
            }));
        } catch (RuntimeException | LinkageError | java.awt.AWTError e) {
            picking = false;
            report(tr("emotecraft_music.studio.picker_failed"), true);
        }
    }

    private void readLibrary() {
        try {
            var names = music.tracks().list(MAX_TRACKS + 1);
            truncated = names.size() > MAX_TRACKS;
            library = names.subList(0, Math.min(MAX_TRACKS, names.size()));
        } catch (IOException | java.io.UncheckedIOException e) {
            library = List.of();
            truncated = false;
            report(tr("emotecraft_music.studio.library_failed"), true);
        }
    }

    private void report(Component message, boolean error) {
        status = message;
        statusError = error;
    }

    private void filter() {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        filtered = switch (tab) {
            case LOCAL -> library.stream().filter(id -> id.toLowerCase(Locale.ROOT).contains(needle)).map(TrackSource::library).toList();
            case SOURCE -> loadingSources ? List.of() : results;
            case LINK, QUEUE -> List.of();
            case HISTORY -> music.history().entries().stream().map(PlaybackHistory.Entry::source).toList();
        };
        update();
    }

    private void page(int direction) {
        scroll(direction * rows.size());
    }

    private void scroll(int tracks) {
        int previousOffset = offset;
        offset += tracks;
        update();
        if (previousOffset != offset) listChanged = System.nanoTime();
    }

    private void update() {
        if (previous == null) return;
        playing = music.playing(minecraft);
        int pageSize = rows.size();
        int last = StudioLayout.maxOffset(filtered.size(), pageSize);
        offset = Math.clamp(offset, 0, last);
        boolean canStart = !music.busy();
        previous.visible = next.visible = last > 0;
        previous.active = offset > 0;
        next.active = offset < last;
        if (tab == Tab.QUEUE) queuePanel.tick();
        if (clearFilter != null) clearFilter.visible = !query.isEmpty();
        if (addTrack != null) addTrack.active = !loadingSources;
        if (importPlaylist != null) importPlaylist.active = !loadingSources;
        if (cancelClear != null) {
            cancelClear.visible = confirmingClear;
            submit.setMessage(confirmingClear ? tr("emotecraft_music.studio.confirm") : tab.action);
        }
        if (submit != null) {
            if (tab == Tab.SOURCE)
                submit.setMessage(searching ? tr("emotecraft_music.studio.searching") : tab.action);
            submit.active = switch (tab) {
                case LOCAL -> canStart && !picking;
                case SOURCE -> !loadingSources && !searching && !keywords.isBlank();
                case LINK -> !link.isBlank() && canStart;
                case HISTORY -> !filtered.isEmpty();
                case QUEUE -> false;
            };
        }
        updateTransport();
        for (int i = 0; i < pageSize; i++) {
            StudioButton row = rows.get(i);
            int index = offset + i;
            row.visible = index < filtered.size();
            rowActions.get(i).visible = row.visible;
            row.followedByRow = i + 1 < pageSize && index + 1 < filtered.size();
            row.active = canStart && row.visible;
            row.track = row.visible ? filtered.get(index) : null;
            if (row.visible) {
                TrackSource source = row.track;
                Component title = MusicText.title(source);
                if (!title.equals(row.getMessage())) row.setMessage(title);
                if (tab == Tab.SOURCE) tooltip(row, title);
                row.selected = playing != null && source.kind() == playing.kind() && source.value().equals(playing.value());
            }
        }
    }

    private void updateTransport() {
        boolean busy = music.busy();
        var playback = music.playback(minecraft);
        pause.visible = !busy && playing != null;
        pause.active = pause.visible && playback != null && playback.position() >= 0;
        boolean paused = playback != null && playback.paused();
        var pauseLabel = tr(paused ? "emotecraft_music.player.resume" : "emotecraft_music.player.pause");
        if (!pauseLabel.equals(pause.getMessage())) pause.setMessage(pauseLabel);
        tooltip(pause, pauseLabel);
        stop.setX(pause.getX() + (busy ? 0 : 29));
        stop.setWidth(busy ? 55 : 26);
        stop.active = stop.visible = busy || playing != null;
        var stopLabel = tr(busy ? "emotecraft_music.studio.cancel" : "emotecraft_music.studio.stop");
        if (!stopLabel.equals(stop.getMessage())) stop.setMessage(stopLabel);
    }

    @Override
    protected void tickWindow() {
        if (tab == Tab.HISTORY) filter();
        else update();
    }

    private void refreshSuggestions() {
        int available = suggestionsAbove() ? searchY - SUGGESTION_GAP - y : suggestionSpaceBelow();
        int limit = Math.clamp((available - SUGGESTION_HEADER - 2 * suggestionPadding()) / suggestionRowHeight(), 0, MAX_SUGGESTIONS);
        searchSuggestions = music.searchHistory().matching(keywords, limit);
        selectedSuggestion = -1;
    }

    private void dismissSuggestions() {
        suggestionsDismissed = true;
        selectedSuggestion = -1;
    }

    private boolean suggestionsVisible() {
        return tab == Tab.SOURCE && input != null && input.isFocused() && !searching
                && !loadingSources && !suggestionsDismissed && !searchSuggestions.isEmpty();
    }

    private int suggestionRowHeight() { return layout.compactHeight() ? 16 : 17; }
    private int suggestionPadding() { return layout.compactHeight() ? 3 : 4; }

    private int suggestionSpaceBelow() { return y + layout.listBottom() - (searchY + CONTROL_HEIGHT + SUGGESTION_GAP); }

    private boolean suggestionsAbove() {
        return suggestionSpaceBelow() < 2 * suggestionPadding() + SUGGESTION_HEADER + suggestionRowHeight();
    }

    private int suggestionTop() { return suggestionsAbove() ? searchY - SUGGESTION_GAP - suggestionPopupHeight() : searchY + CONTROL_HEIGHT + SUGGESTION_GAP; }
    private int suggestionWidth() { return input.getWidth() + FIELD_TEXT_X + FIELD_END_INSET; }
    private int suggestionRowsTop() { return suggestionTop() + suggestionPadding() + SUGGESTION_HEADER; }
    private int suggestionPopupHeight() { return 2 * suggestionPadding() + SUGGESTION_HEADER + searchSuggestions.size() * suggestionRowHeight(); }
    private int suggestionLeft() { return bodyX + suggestionPadding(); }
    private int suggestionRight() { return bodyX + suggestionWidth() - suggestionPadding(); }
    private int suggestionDeleteX() { return suggestionRight() - suggestionRowHeight(); }
    private int suggestionClearX() {
        int labelWidth = (int) Math.ceil(StudioNanoVG.get().width(historyLabel("clear").getString(), StudioNanoVG.SMALL));
        return Math.max(bodyX + suggestionWidth() / 2, suggestionRight() - labelWidth - 12);
    }

    private boolean overSuggestions(double x, double y) {
        return suggestionsVisible() && x >= bodyX && x < bodyX + suggestionWidth()
                && y >= suggestionTop() && y < suggestionTop() + suggestionPopupHeight();
    }

    private int suggestionAt(double y) {
        double local = y - suggestionRowsTop();
        return local < 0 || local >= searchSuggestions.size() * suggestionRowHeight()
                ? -1 : (int) (local / suggestionRowHeight());
    }

    private void chooseSuggestion(int index) {
        input.setValue(searchSuggestions.get(index));
        searchOnline();
    }

    private static Component historyLabel(String key) { return tr("emotecraft_music.search_history." + key); }

    private void deleteSuggestion(int index) {
        try {
            music.searchHistory().remove(searchSuggestions.get(index));
            refreshSuggestions();
            if (!searchSuggestions.isEmpty()) selectedSuggestion = Math.min(index, searchSuggestions.size() - 1);
        } catch (IOException e) {
            report(MusicText.failure(e, historyLabel("delete_failed")), true);
        }
    }

    private void confirmClearSuggestions() {
        var client = minecraft;
        client.gui.setScreen(new StudioConfirmation(historyLabel("clear_title"), historyLabel("clear_detail"),
                historyLabel("clear"), tr("emotecraft_music.studio.cancel"), confirmed -> {
                    if (confirmed) {
                        try {
                            music.searchHistory().clear();
                        } catch (IOException e) {
                            report(MusicText.failure(e, historyLabel("delete_failed")), true);
                        }
                    }
                    client.gui.setScreen(this);
                    if (tab == Tab.SOURCE && input != null) {
                        suggestionsDismissed = false;
                        refreshSuggestions();
                        setInitialFocus(input);
                    }
                }, () -> {}));
    }

    @Override
    protected boolean handleKey(net.minecraft.client.input.KeyEvent event) {
        if (suggestionsVisible()) {
            if (event.isEscape()) {
                dismissSuggestions();
                return true;
            }
            int key = event.key();
            if (key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN) {
                int count = searchSuggestions.size();
                selectedSuggestion = selectedSuggestion < 0 ? (key == InputConstants.KEY_DOWN ? 0 : count - 1)
                        : Math.floorMod(selectedSuggestion + (key == InputConstants.KEY_DOWN ? 1 : -1), count);
                return true;
            }
            if (key == InputConstants.KEY_DELETE && selectedSuggestion >= 0) {
                if (event.hasShiftDown()) confirmClearSuggestions();
                else deleteSuggestion(selectedSuggestion);
                return true;
            }
            if (event.isConfirmation() && selectedSuggestion >= 0) {
                chooseSuggestion(selectedSuggestion);
                return true;
            }
        }
        if (input != null && input.isFocused()
                && event.isConfirmation()
                && tab != Tab.LOCAL && submit != null && submit.active) {
            submit();
            return true;
        }
        if (tab == Tab.QUEUE && event.isEscape() && queuePanel.cancelDrag()) {
            setDragging(false);
            return true;
        }
        if (tab == Tab.HISTORY && confirmingClear && event.isEscape()) {
            confirmingClear = false;
            update();
            setInitialFocus(submit);
            return true;
        }
        if (tab == Tab.LOCAL && event.keycode() == InputConstants.KEYCODE_F5) {
            readLibrary();
            filter();
            return true;
        }
        return super.handleKey(event);
    }

    @Override
    protected boolean scrollWindow(double mx, double my, double scrollX, double scrollY) {
        if (overSuggestions(mx, my)) return true;
        if (tab == Tab.QUEUE && queuePanel.scroll(mx, my, scrollY)) return true;
        if (scrollY != 0 && mx >= bodyX && mx < bodyX + bodyWidth && my >= rowY && my < rowY + rows.size() * layout.rowHeight() && next.visible) {
            scroll(scrollY < 0 ? 1 : -1);
            return true;
        }
        return super.scrollWindow(mx, my, scrollX, scrollY);
    }

    @Override protected StudioBackdrop.Region sidebarRegion(float shift, float alpha) {
        if (!layout.rail()) return null;
        return new StudioBackdrop.Region(x, y + shift, RAIL_WIDTH, layout.height(), alpha);
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int w = layout.width();
        int left = x + layout.inset();
        int right = bodyX + bodyWidth;
        int headerCenter = y + HEADER_CENTER_Y;
        int logoSize = 18;
        if (layout.rail()) {
            StudioSkin.shadow(g, x, y, w, layout.height());
            sprite(g, "sidebar", x, y, RAIL_WIDTH, layout.height());
            sprite(g, "pane", x + RAIL_WIDTH, y, w - RAIL_WIDTH, layout.height());
            g.fill(x + RAIL_WIDTH, y + 1, x + RAIL_WIDTH + 1, y + layout.height() - 1, StudioSkin.modulate(DIVIDER));
            text(g, tr("emotecraft_music.studio.title"), left, y + 37, ON_SURFACE,
                    RAIL_WIDTH - 2 * layout.inset(), StudioNanoVG.TITLE);
            if (layout.showRailSubtitle()) {
                text(g, tr("emotecraft_music.studio.sources"), left, y + 55, MUTED,
                        RAIL_WIDTH - 2 * layout.inset(), StudioNanoVG.SMALL);
            }
        } else {
            StudioSkin.window(g, x, y, w, layout.height());
            sprite(g, "group", bodyX - 2, navigation.getFirst().getY() - 2, bodyWidth + 4, CONTROL_HEIGHT + 4);
            int titleX = left + logoSize + GAP;
            int titleEnd = next.visible && layout.compactHeight() ? previous.getX() : tools.getX();
            text(g, layout.compactHeight() ? pageTitle() : tr("emotecraft_music.studio.title"), titleX, headerCenter,
                    ON_SURFACE, titleEnd - titleX - GAP, StudioNanoVG.SECTION);
        }
        sprite(g, "studio_logo", left, centeredTop(headerCenter, logoSize), logoSize, logoSize);
        float selection = selectedTab.approach(tab.ordinal(), 245_000_000L);
        int index = Math.min(navigation.size() - 1, (int) selection);
        var first = navigation.get(index);
        var second = navigation.get(Math.min(index + 1, navigation.size() - 1));
        float mix = selection - index;
        sprite(g, layout.rail() ? "nav_selected" : "segment_selected",
                lerp(first.getX(), second.getX(), mix), lerp(first.getY(), second.getY(), mix),
                lerp(first.getWidth(), second.getWidth(), mix), CONTROL_HEIGHT);
        if (!layout.compactHeight()) {
            text(g, pageTitle(), bodyX, y + layout.headingY() + 5, ON_SURFACE, bodyWidth, StudioNanoVG.TITLE);
        }
        float windowOpacity = StudioSkin.alpha();
        float tabOpacity = StudioMotion.reduced() ? 1 : .40f + .60f * StudioMotion.ease(StudioMotion.elapsed(tabChanged, 215_000_000L));
        StudioSkin.opacity(windowOpacity * tabOpacity);
        if (tab == Tab.QUEUE) {
            queuePanel.extractToolbar(g);
            if (queuePanel.empty()) emptyMessage(g, tr("emotecraft_music.queue.empty"), MUTED);
        } else {
            extractTrackPage(g, right);
        }
        StudioSkin.opacity(windowOpacity);
        extractPlayer(g);
        extractControls(g, mx, my, delta);
        extractSearchSuggestions(g, mx, my);
    }

    private void extractTrackPage(GuiGraphicsExtractor g, int right) {
        if (input != null) {
            int fieldWidth = input.getWidth() + FIELD_TEXT_X + FIELD_END_INSET
                    + (clearFilter == null ? 0 : CONTROL_HEIGHT);
            int fieldX = input.getX() - FIELD_TEXT_X;
            sprite(g, input.isFocused() ? "search_focus" : "search", fieldX, searchY, fieldWidth, CONTROL_HEIGHT);
            int iconX = fieldX + 6, iconY = searchY + (CONTROL_HEIGHT - ICON_SIZE) / 2;
            if (tab == Tab.LINK) StudioSkin.drawTinted(g, LINK_ICON, iconX, iconY, ICON_SIZE, ICON_SIZE, MUTED);
            else sprite(g, "search_icon", iconX, iconY, ICON_SIZE, ICON_SIZE);
        } else if (tab == Tab.SOURCE) {
            if (activeSource() == null) {
                text(g, sourceLabel(), bodyX + CONTENT_TEXT_INSET, searchY + CONTROL_HEIGHT / 2f,
                        sourceError == null ? MUTED : ERROR,
                        manageSources.getX() - bodyX - GAP - CONTENT_TEXT_INSET, StudioNanoVG.SMALL);
            }
        } else {
            text(g, confirmingClear ? tr("emotecraft_music.studio.clear_prompt") : tr("emotecraft_music.studio.recent"), bodyX + CONTENT_TEXT_INSET, searchY + CONTROL_HEIGHT / 2f,
                    confirmingClear ? ERROR : MUTED, (confirmingClear ? cancelClear.getX() : submit.getX()) - bodyX - 8);
        }
        if (!layout.compactHeight() && tab == Tab.SOURCE && !filtered.isEmpty() && !submittedSearch.isEmpty()) {
            text(g, tr("emotecraft_music.studio.tracks", filtered.size()), bodyX + CONTENT_TEXT_INSET,
                    rowY - 6, MUTED, bodyWidth - CONTENT_TEXT_INSET, StudioNanoVG.SMALL);
        } else if (!layout.compactHeight() && tab != Tab.SOURCE && tab != Tab.LINK && !filtered.isEmpty() && !rows.isEmpty()) {
            Component count = tr("emotecraft_music.studio.tracks", filtered.size() + (tab == Tab.LOCAL && truncated ? "+" : ""));
            text(g, count, bodyX + CONTENT_TEXT_INSET, rowY - 6, MUTED, bodyWidth, StudioNanoVG.SMALL);
        }
        if (filtered.isEmpty() && rowY + 13 <= y + layout.listBottom()) {
            emptyMessage(g, switch (tab) {
                case LOCAL -> query.isBlank() ? tr("emotecraft_music.studio.local_empty") : tr("emotecraft_music.studio.local_no_match");
                case SOURCE -> sourceMessage();
                case LINK -> tr("emotecraft_music.studio.link_prompt");
                case HISTORY -> tr("emotecraft_music.studio.history_empty");
                case QUEUE -> Component.empty();
            }, tab == Tab.SOURCE && (searchError != null || sourceError != null) ? ERROR : MUTED);
        }
        if (next.visible) {
            if (!layout.compactHeight()) text(g, tr("emotecraft_music.studio.page_range", offset + 1, Math.min(offset + rows.size(), filtered.size()), filtered.size()),
                    bodyX + CONTENT_TEXT_INSET, pagerY + CONTROL_HEIGHT / 2f, MUTED, bodyWidth - 58);
            int trackHeight = rows.size() * layout.rowHeight() - 3;
            int thumb = Math.min(trackHeight, Math.max(8, trackHeight * rows.size() / filtered.size()));
            int top = rowY + (trackHeight - thumb) * offset / StudioLayout.maxOffset(filtered.size(), rows.size());
            g.fill(right - 3, rowY, right - 1, rowY + trackHeight, StudioSkin.modulate(StudioPalette.SEPARATOR));
            g.fill(right - 3, top, right - 1, top + thumb, StudioSkin.modulate(PRIMARY));
        }
    }

    private void extractSearchSuggestions(GuiGraphicsExtractor g, int mx, int my) {
        if (!suggestionsVisible()) return;
        int top = suggestionTop();
        int width = suggestionWidth();
        boolean over = overSuggestions(mx, my);
        int hovered = over ? suggestionAt(my) : -1;
        if (over) obscureWidgetTooltips();
        g.nextStratum();
        sprite(g, "search_history_popover", bodyX, top, width, suggestionPopupHeight());

        int headerY = top + suggestionPadding();
        int rowsTop = suggestionRowsTop();
        int left = suggestionLeft();
        int right = suggestionRight();
        int clearX = suggestionClearX();
        boolean clearHovered = mx >= clearX && mx < right && my >= headerY && my < rowsTop;
        if (clearHovered) sprite(g, "nav_selected", clearX, headerY, right - clearX, SUGGESTION_HEADER - 2);
        float headerCenter = headerY + (SUGGESTION_HEADER - 2) / 2f;
        text(g, historyLabel("title"), left + 5, headerCenter, MUTED, clearX - left - 8, StudioNanoVG.SMALL);
        var type = StudioNanoVG.get();
        String clearLabel = type.fit(historyLabel("clear").getString(), right - clearX - 6, StudioNanoVG.SMALL);
        type.draw(g, clearLabel, clearX + (right - clearX - type.width(clearLabel, StudioNanoVG.SMALL)) / 2f,
                headerCenter, ERROR, StudioNanoVG.SMALL);

        int deleteX = suggestionDeleteX();
        int rowHeight = suggestionRowHeight();
        int textX = left + 5;
        for (int i = 0; i < searchSuggestions.size(); i++) {
            int rowTop = rowsTop + i * rowHeight;
            float center = rowTop + rowHeight / 2f;
            boolean deleting = i == hovered && mx >= deleteX && mx < right;
            boolean selected = i == selectedSuggestion;
            boolean rowHovered = i == hovered && mx >= left && mx < deleteX;
            StudioSkin.drawTinted(g, "search_history_block", left, rowTop, right - left, rowHeight - 1,
                    selected ? SUGGESTION_SELECTED : rowHovered ? SUGGESTION_HOVER : SUGGESTION_BLOCK);
            if (deleting) StudioSkin.drawTinted(g, "search_history_block", deleteX + 1, rowTop + 1,
                    rowHeight - 2, rowHeight - 3, SUGGESTION_SELECTED);
            text(g, Component.literal(searchSuggestions.get(i)), textX, center,
                    selected ? PRIMARY : ON_SURFACE, deleteX - textX - 4);
            int iconInset = (rowHeight - SUGGESTION_DELETE_SIZE) / 2;
            StudioSkin.drawTinted(g, "delete", deleteX + iconInset, rowTop + iconInset,
                    SUGGESTION_DELETE_SIZE, SUGGESTION_DELETE_SIZE, deleting ? ERROR : DISABLED);
            if (deleting) {
                offerTooltip(new StudioTooltip.Anchor(null, historyLabel("delete"), deleteX, top,
                        rowHeight, suggestionPopupHeight(), false, !suggestionsAbove()));
            }
        }
    }

    private static void drawCloseMark(GuiGraphicsExtractor g, int cx, int cy, int color) {
        int ink = StudioSkin.modulate(color);
        for (int d = -3; d <= 3; d++) {
            g.fill(cx + d, cy + d, cx + d + 1, cy + d + 1, ink);
            g.fill(cx + d, cy - d, cx + d + 1, cy - d + 1, ink);
        }
    }

    private Component pageTitle() {
        return tab == Tab.SOURCE && activeSource() != null ? sourceLabel() : tab.title;
    }

    private Component sourceLabel() {
        if (loadingSources) return tr("emotecraft_music.source.loading");
        if (sourceError != null) return sourceError;
        var source = activeSource();
        return source == null ? tr("emotecraft_music.source.none_active")
                : tr("emotecraft_music.source.active", source.name());
    }

    private Component sourceMessage() {
        if (loadingSources) return tr("emotecraft_music.source.loading");
        if (sourceError != null) return tr("emotecraft_music.source.open_manage_retry");
        var source = activeSource();
        if (source == null) return tr(sources == null || sources.entries().isEmpty()
                ? "emotecraft_music.source.empty_prompt" : "emotecraft_music.source.select_prompt");
        if (!source.canSearch()) return tr("emotecraft_music.source.resolve_prompt");
        if (searching) return tr("emotecraft_music.studio.looking");
        if (searchError != null) return searchError;
        if (!submittedSearch.isEmpty()) return tr("emotecraft_music.studio.search_empty");
        return tr(source.searchable() ? "emotecraft_music.studio.search_prompt" : "emotecraft_music.source.catalog_hint");
    }

    @Override public void onClose() { dismiss(() -> minecraft.gui.setScreen(null)); }

    private static int lerp(int a, int b, float t) { return Math.round(a + (b - a) * t); }

    private String tabIcon() {
        return switch (tab) {
            case LOCAL -> "local";
            case SOURCE -> "online";
            case LINK -> LINK_ICON;
            case HISTORY -> "history";
            case QUEUE -> "rail_queue";
        };
    }

    private void emptyMessage(GuiGraphicsExtractor g, Component message, int color) {
        int bottom = y + layout.listBottom() - 4;
        var type = StudioNanoVG.get();
        var lines = type.wrap(StudioTypography.separateScripts(message.getString()), bodyWidth - 20, StudioNanoVG.BODY, 2);
        int space = bottom - rowY;
        int middle = bodyX + bodyWidth / 2;
        int content = 13 * lines.size();
        boolean showIcon = space >= content + 42;
        int start = rowY + Math.max(0, (space - content - (showIcon ? 38 : 0)) / 2);
        if (showIcon) {
            if (searching && tab == Tab.SOURCE) StudioMotion.activity(g, middle - 8, start + 13);
            else if (tab == Tab.LINK && color != ERROR)
                StudioSkin.drawTinted(g, tabIcon(), middle - 15, start, 30, 30, (MUTED & 0x00ffffff) | 0xa3000000);
            else StudioSkin.draw(g, color == ERROR ? "warning" : tabIcon(), middle - 15, start, 30, 30, .64f);
            start += 38;
        }
        for (String line : lines) {
            if (start + 13 > bottom) break;
            type.draw(g, line, middle - type.width(line, StudioNanoVG.BODY) / 2, start + 6, color, StudioNanoVG.BODY);
            start += 13;
        }
    }

    private int playerLeft() { return layout.rail() ? pause.getX() + 55 + GAP : bodyX; }
    private int playerRight() { return volume.getX() - GAP; }

    @Override protected boolean clickWindow(MouseButtonEvent event, boolean doubleClick) {
        if (overSuggestions(event.x(), event.y())) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                int index = suggestionAt(event.y());
                double mx = event.x();
                if (index >= 0) {
                    if (mx >= suggestionDeleteX() && mx < suggestionRight()) deleteSuggestion(index);
                    else if (mx >= suggestionLeft() && mx < suggestionDeleteX()) chooseSuggestion(index);
                } else if (event.y() >= suggestionTop() + suggestionPadding() && event.y() < suggestionRowsTop()
                        && mx >= suggestionClearX() && mx < suggestionRight()) {
                    confirmClearSuggestions();
                }
            }
            return true;
        }
        boolean onSearch = tab == Tab.SOURCE && input != null && event.x() >= bodyX
                && event.x() < bodyX + suggestionWidth() && event.y() >= searchY && event.y() < searchY + CONTROL_HEIGHT;
        if (onSearch && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            suggestionsDismissed = false;
            refreshSuggestions();
            if (!super.clickWindow(event, doubleClick)) setInitialFocus(input);
            return true;
        }
        if (!onSearch) dismissSuggestions();
        if (super.clickWindow(event, doubleClick)) return true;
        var playback = music.playback(minecraft);
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT || playback == null) return false;
        if (seekBar != null && seekBar.visible && seekBar.isMouseOver(event.x(), event.y())) return false;
        int center = playerY + PLAYER_HEIGHT / 2;
        int top = layout.rail() ? center - 15 : playerY;
        int bottom = layout.rail() ? center + 15 : playerY + PLAYER_HEIGHT;
        if (event.x() < playerLeft() || event.x() >= playerRight() || event.y() < top || event.y() >= bottom) return false;
        minecraft.gui.setScreen(new OnlineSongScreen(this, music, playback.source()));
        return true;
    }

    private void extractPlayer(GuiGraphicsExtractor g) {
        int center = playerY + PLAYER_HEIGHT / 2;
        int playerLeft = playerLeft();
        int playerRight = playerRight();
        int contentWidth = playerRight - playerLeft;
        if (layout.rail()) {
            sprite(g, "player", playerLeft, center - 15, contentWidth, 30);
            g.fill(x + RAIL_WIDTH + 1, playerY + PLAYER_HEIGHT + 1,
                    x + layout.width() - 1, playerY + PLAYER_HEIGHT + 2, StudioSkin.modulate(DIVIDER));
        } else {
            g.fill(bodyX, playerY, bodyX + bodyWidth, playerY + 1, StudioSkin.modulate(DIVIDER));
        }
        int badgeX = playerLeft + (layout.rail() ? 4 : 0);
        int textX = badgeX + BADGE_SIZE + 6;
        boolean busy = music.busy();
        var playback = music.playback(minecraft);
        boolean paused = playback != null && playback.paused();
        if (!music.hud().drawCover(g, playing, badgeX, centeredTop(center, BADGE_SIZE), BADGE_SIZE)) {
            sprite(g, "badge", badgeX, centeredTop(center, BADGE_SIZE), BADGE_SIZE, BADGE_SIZE);
            if (busy || (playing != null && !paused)) StudioMotion.activity(g, badgeX + 4, center - 2);
            else sprite(g, "note_accent", badgeX + (BADGE_SIZE - ICON_SIZE) / 2,
                    centeredTop(center, ICON_SIZE), ICON_SIZE, ICON_SIZE);
        }
        Component title = playing != null ? MusicText.title(playing) : busy ? tr("emotecraft_music.studio.preparing")
                : picking ? tr("emotecraft_music.studio.picking") : tr("emotecraft_music.studio.ready");
        int available = playerRight - textX - (layout.rail() ? 5 : 0);
        text(g, title, textX, center - 5, ON_SURFACE, available);
        Component progress = music.preparingStatus();
        Component detail = progress != null ? progress
                : statusError && status != null ? status
                : playing != null ? tr("emotecraft_music.studio.now_playing")
                : status != null && !busy && !picking ? status : tr("emotecraft_music.studio.play_info");
        if (seekBar != null) {
            seekBar.update(playback, -1, busy);
            seekBar.visible = playback != null && playback.seekable() && progress == null;
        }
        if (seekBar == null || !seekBar.visible) {
            text(g, detail, textX, center + 7, progress == null && statusError ? ERROR : playing != null ? PRIMARY : MUTED,
                    available, StudioNanoVG.SMALL);
        }
    }

    private void text(GuiGraphicsExtractor g, Component value, int x, float centerY, int color, int maxWidth) {
        text(g, value, x, centerY, color, maxWidth, StudioNanoVG.BODY);
    }

    private void text(GuiGraphicsExtractor g, Component value, int x, float centerY, int color, int maxWidth, int size) {
        var type = StudioNanoVG.get();
        String visible = type.fit(StudioTypography.separateScripts(value.getString()), maxWidth, size);
        type.draw(g, visible, x, centerY, color, size);
    }

    private static void sprite(GuiGraphicsExtractor g, String name, int x, int y, int w, int h) {
        StudioSkin.draw(g, name, x, y, w, h);
    }

    private enum Tab {
        LOCAL(tr("emotecraft_music.studio.local"), tr("emotecraft_music.studio.local_library"), tr("emotecraft_music.studio.filter"), tr("emotecraft_music.studio.browse")), SOURCE(tr("emotecraft_music.source.tab"), tr("emotecraft_music.source.title"), tr("emotecraft_music.studio.keyword"), tr("emotecraft_music.studio.search")),
        LINK(tr("emotecraft_music.studio.link"), tr("emotecraft_music.studio.link_title"), tr("emotecraft_music.studio.link_hint"), tr("emotecraft_music.studio.play")), HISTORY(tr("emotecraft_music.studio.history"), tr("emotecraft_music.studio.history_title"), Component.empty(), tr("emotecraft_music.studio.clear")),
        QUEUE(tr("emotecraft_music.actions.queue_short"), tr("emotecraft_music.queue.title"), Component.empty(), Component.empty());
        final Component label, title, hint, action;
        Tab(Component label, Component title, Component hint, Component action) {
            this.label = label;
            this.title = title;
            this.hint = hint;
            this.action = action;
        }
    }

    private enum Kind { PRIMARY, OUTLINE, ROW, NAV, TEXT, TRANSPORT, PAUSE, PREVIOUS, NEXT, CLEAR_FILTER }

    private final class StudioButton extends AbstractButton {
        private final Kind kind;
        private final Runnable action;
        private final StudioMotion.Control motion = new StudioMotion.Control();
        private boolean selected, followedByRow;
        private TrackSource track;

        StudioButton(int x, int y, int w, int h, Component label, Kind kind, Runnable action) {
            super(x, y, w, h, label);
            this.kind = kind;
            this.action = action;
        }

        @Override
        public void onPress(InputWithModifiers modifiers) {
            motion.press();
            action.run();
        }

        @Override
        public boolean shouldTakeFocusAfterInteraction() {
            // A click may hide this button or rebuild the whole toolbar.
            return visible && children().contains(this) && super.shouldTakeFocusAfterInteraction();
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            float alpha = StudioSkin.alpha();
            long changed = kind == Kind.ROW ? Math.max(tabChanged, listChanged) : tabChanged;
            boolean inContent = kind == Kind.ROW || getY() == searchY
                    || this == addTrack || this == importPlaylist || this == manageSources;
            if (inContent && !StudioMotion.reduced()) {
                StudioSkin.opacity(alpha * (.42f + .58f * StudioMotion.ease(StudioMotion.elapsed(changed, 180_000_000L))));
            }
            try {
                extractControl(g);
            } finally {
                StudioSkin.opacity(alpha);
            }
        }

        private void extractControl(GuiGraphicsExtractor g) {
            int x = getX(), y = getY(), w = getWidth(), h = getHeight();
            boolean focused = active && isFocused();
            boolean hot = active && isHovered();
            float labelY = y + h / 2f;
            if (kind == Kind.CLEAR_FILTER) {
                motion.overlay(g, x, y, w, h, hot, focused);
                drawCloseMark(g, x + w / 2, y + h / 2, hot || focused ? ON_SURFACE : MUTED);
                return;
            }
            if (kind == Kind.PREVIOUS || kind == Kind.NEXT) {
                motion.overlay(g, x, y, w, h, hot, focused);
                String icon = (kind == Kind.PREVIOUS ? "previous" : "next") + (active ? "" : "_disabled");
                sprite(g, icon, x + (w - ICON_SIZE) / 2, y + (h - ICON_SIZE) / 2, ICON_SIZE, ICON_SIZE);
                return;
            }
            if (kind == Kind.PAUSE || (this == stop && w == 26)) {
                motion.overlay(g, x, y, w, h, hot, focused);
                int cx = x + w / 2, cy = y + h / 2;
                if (this == stop || getMessage().equals(tr("emotecraft_music.player.resume"))) {
                    sprite(g, this == stop ? "stop" : "play", cx - ICON_SIZE / 2, y + (h - ICON_SIZE) / 2, ICON_SIZE, ICON_SIZE);
                } else {
                    int color = StudioSkin.modulate(active ? ON_SURFACE : DISABLED);
                    g.fill(cx - 4, cy - 5, cx - 1, cy + 5, color);
                    g.fill(cx + 1, cy - 5, cx + 4, cy + 5, color);
                }
                return;
            }
            if (kind == Kind.TRANSPORT) {
                motion.overlay(g, x, y, w, h, hot, focused);
                sprite(g, this == stop ? "stop" : "next", x + 1, y + (h - ICON_SIZE) / 2, ICON_SIZE, ICON_SIZE);
                text(g, getMessage(), x + ICON_SIZE + 2, labelY, active ? ON_SURFACE : DISABLED, w - ICON_SIZE - 3,
                        StudioNanoVG.SMALL);
                return;
            }
            if (kind == Kind.ROW) {
                if (selected) sprite(g, "nav_selected", x, y, w, h);
                if (followedByRow)
                    g.fill(x + 30, y + h + 1, x + w - 7, y + h + 2, StudioSkin.modulate(DIVIDER));
                motion.overlay(g, x, y, w, h, hot, focused);
                int iconY = y + (h - ICON_SIZE) / 2;
                StudioTrackArtwork.draw(g, track, x + 7, y + (h - StudioTrackArtwork.ROW_SIZE) / 2,
                        StudioTrackArtwork.ROW_SIZE, selected);
                int titleX = x + 30;
                int trailingEdge = x + w - 7;
                int titleEnd = trailingEdge;
                if (selected) {
                    var type = StudioNanoVG.get();
                    String label = tr("emotecraft_music.studio.playing").getString();
                    int labelX = trailingEdge - (int) Math.ceil(type.width(label, StudioNanoVG.SMALL));
                    type.draw(g, label, labelX, labelY, PRIMARY, StudioNanoVG.SMALL);
                    titleEnd = labelX - GAP;
                } else if (active) {
                    int iconX = trailingEdge - ICON_SIZE;
                    sprite(g, "play", iconX, iconY, ICON_SIZE, ICON_SIZE);
                    titleEnd = iconX - GAP;
                }
                text(g, getMessage(), titleX, labelY, active || selected ? ON_SURFACE : DISABLED, titleEnd - titleX);
                return;
            }
            if (kind == Kind.NAV || kind == Kind.TEXT) {
                motion.overlay(g, x, y, w, h, hot, focused);
                if (kind != Kind.TEXT && layout.rail()) {
                    int index = navigation.indexOf(this);
                    String icon = switch (index) {
                        case 0 -> "rail_library";
                        case 1 -> "rail_source";
                        case 2 -> LINK_ICON;
                        case 3 -> "rail_history";
                        default -> "rail_queue";
                    };
                    StudioSkin.drawTinted(g, icon, x + 8, y + (h - ICON_SIZE) / 2, ICON_SIZE, ICON_SIZE,
                            selected ? PRIMARY : MUTED);
                    int labelEnd = x + w - 6;
                    int count = index == Tab.QUEUE.ordinal() ? music.queue().size() : 0;
                    if (count > 0) {
                        String value = count > 99 ? "99+" : Integer.toString(count);
                        var type = StudioNanoVG.get();
                        int countX = x + w - 5 - (int) Math.ceil(type.width(value, StudioNanoVG.SMALL));
                        type.draw(g, value, countX, labelY, MUTED, StudioNanoVG.SMALL);
                        labelEnd = countX - 3;
                    }
                    text(g, getMessage(), x + 30, labelY, selected ? PRIMARY : ON_SURFACE, labelEnd - x - 30);
                } else centered(g, x, labelY, w, selected ? PRIMARY : ON_SURFACE);
                return;
            }
            boolean filled = active && kind == Kind.PRIMARY;
            StudioSkin.control(g, x, y, w, h, active, filled);
            motion.overlay(g, x, y, w, h, hot, focused);
            centered(g, x, labelY, w, filled ? ON_PRIMARY : active ? ON_SURFACE : DISABLED);
        }

        private void centered(GuiGraphicsExtractor g, int x, float y, int width, int color) {
            var type = StudioNanoVG.get();
            String value = type.fit(getMessage().getString(), width - 10, StudioNanoVG.BODY);
            type.draw(g, value, x + (width - type.width(value, StudioNanoVG.BODY)) / 2f, y, color, StudioNanoVG.BODY);
        }
    }
}
