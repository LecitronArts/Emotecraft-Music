package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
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
    private static final int PROVIDER_CHOICE_ICON_INSET = 8;
    private static final int NAV_LABEL_INSET = 24;
    private static final int NAV_TRAILING_INSET = 10;
    private static final int NAV_MARK_SIZE = 8;
    private static final int PROVIDER_ARROW_WIDTH = 14;
    private static final String LINK_ICON = "rail_link";
    private static final int FIELD_TEXT_X = 23;
    private static final int FIELD_END_INSET = 8;
    private final MusicMod music;
    private CustomMusicSourceScreen.Snapshot sources;
    private Component sourceError;
    private boolean loadingSources;
    private StudioButton manageSources, importPlaylist, addTrack, neteaseAccount, neteasePlaylists;
    private static final int SUGGESTION_HEADER = 15;
    private static final int SUGGESTION_GAP = 3;
    private static final int SUGGESTION_BLOCK = 0x1271606c;
    private static final int SUGGESTION_HOVER = 0x2171606c;
    private static final int SUGGESTION_SELECTED = 0x2da72b4d;
    private static final int SUGGESTION_DELETE_SIZE = 12;
    private static final int MAX_SUGGESTIONS = 5;
    private StudioInputFont studioFont;
    private static final List<Tab> NAV_TABS = List.of(Tab.LOCAL, Tab.SOURCE, Tab.LINK, Tab.HISTORY, Tab.QUEUE);
    private static final int PROVIDER_MENU_INSET = 3;
    private static final int PROVIDER_MENU_GAP = 2;
    private static final long PROVIDER_MENU_MOTION = 160_000_000L;
    private final StudioMotion.Value providerMotion = new StudioMotion.Value(0);
    private boolean providerExpanded;
    private float providerReveal;
    private StudioButton providerArrow;
    private Tab providerTab = Tab.NETEASE;
    private int providerMenuX, providerMenuY, providerMenuWidth;
    private final List<StudioButton> providerMenu = new ArrayList<>();
    private final List<StudioButton> navigation = new ArrayList<>();
    private final List<StudioButton> rows = new ArrayList<>();
    private final List<AbstractWidget> rowActions = new ArrayList<>();
    private StudioActionButton tools;
    private List<String> library = List.of();
    private List<TrackSource> filtered = List.of();
    private static final class OnlineSearch {
        String keywords = "", submitted = "";
        List<TrackSource> results = List.of();
        boolean searching;
        int nextCursor = -1;
        int savedOffset;

        boolean canSubmit() {
            return !keywords.isBlank() && (!searching || !keywords.strip().equals(submitted));
        }
        long revision;
        Component error;
    }

    private final OnlineSearch customSearch = new OnlineSearch();
    private final OnlineSearch neteaseSearch = new OnlineSearch();
    private final OnlineSearch playlistSearch = new OnlineSearch();
    private boolean playlistMode;
    private int playlistOffset;
    private NeteaseMusic.Page playlistResults = new NeteaseMusic.Page(List.of(), false);
    private boolean showingPlaylists() { return tab == Tab.NETEASE && playlistMode; }
    private int resultCount() { return showingPlaylists() ? playlistResults.rows().size() : filtered.size(); }
    private OnlineSearch onlineSearch() { return showingPlaylists() ? playlistSearch : tab == Tab.NETEASE ? neteaseSearch : customSearch; }
    private boolean onlineTab() { return isProvider(tab); }
    private SearchHistory onlineHistory() { return music.searchHistory(tab == Tab.NETEASE); }
    private CustomMusicSources.PlaylistImport lastPlaylist;
    private final StudioMotion.Value selectedTab = new StudioMotion.Value(0);
    private long tabChanged, listChanged;
    private final StudioMotion.Value trackScroll = new StudioMotion.Value(0);
    private int trackPageSize, firstTrackRow;
    private float displayedTrackOffset;
    private final int[] tabOffsets = new int[Tab.values().length];
    private Tab tab = Tab.LOCAL;
    private String link = "";
    private EditBox input;
    private List<String> searchSuggestions = List.of();
    private boolean suggestionsDismissed;
    private final StudioMotion.Value suggestionScroll = new StudioMotion.Value(0);
    private int suggestionScrollPixels;
    private final SearchHistoryViewport suggestionViewport = new SearchHistoryViewport();
    private StudioButton submit, clearFilter;
    private boolean picking, confirmingClear;

    private long sourceRefreshRevision;
    private String query = "";
    private Component status;
    private TrackSource playing;
    private boolean statusError;
    private boolean truncated;
    private StudioLayout layout;
    private int rowStride;
    private boolean neteaseHeaderActions;
    private int searchFieldInset;
    private NeteaseMusic.Account currentNeteaseAccount;
    private int x, y, bodyX, bodyWidth, searchY, rowY, pagerY, playerY, offset;
    private StudioButton previous, next, stop, pause, cancelClear;
    private final MusicQueuePanel queuePanel;
    private final MusicLocalPlaylistPanel playlistsPanel;
    private boolean showingLocalPlaylists;
    private AbstractWidget listSwitch;
    private MusicVolumeSlider volume;
    private MusicSeekBar seekBar;

    MusicScreen(MusicMod music) {
        super(tr("emotecraft_music.studio.screen"));
        this.music = music;
        queuePanel = new MusicQueuePanel(music, this::tooltip);
        playlistsPanel = new MusicLocalPlaylistPanel(music, this, this::rebuildWidgets,
                this::addRenderableWidget, this::tooltip, this::setInitialFocus, null, null, this::showLoadedQueue);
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
        providerMenu.clear();
        previous = null;

        int count = navigationCount();
        int navWidth = bodyWidth - (count - 1) * (GAP / 2);
        for (int i = 0; i < count; i++) {
            Tab target = NAV_TABS.get(i);
            boolean provider = isProvider(target);
            Component label = provider ? providerTab.label : target.label;
            int left = layout.rail() ? x + 9 : bodyX + i * navWidth / count + i * (GAP / 2);
            int top = y + layout.navY(i, count);
            int span = layout.rail() ? RAIL_WIDTH - 18 : (i + 1) * navWidth / count - i * navWidth / count;
            var nav = button(left, top, span - (provider ? PROVIDER_ARROW_WIDTH : 0), CONTROL_HEIGHT, label,
                    provider ? Kind.PROVIDER_NAV : Kind.NAV,
                    () -> switchTab(provider ? providerTab : target));
            if (provider) {
                Component switchLabel = tr("emotecraft_music.studio.switch_provider");
                providerArrow = button(left + nav.getWidth(), top, PROVIDER_ARROW_WIDTH, CONTROL_HEIGHT,
                        switchLabel, Kind.PROVIDER_ARROW, this::toggleProviderMenu);
                tooltip(providerArrow, switchLabel);
            }
            nav.navIcon = switch (target) {
                case LOCAL -> "rail_library";
                case NETEASE, SOURCE -> providerIcon(providerTab);
                case LINK -> LINK_ICON;
                case HISTORY -> "rail_history";
                case QUEUE -> "rail_queue";
            };
            nav.selected = navigationIndex(tab) == i;
            if (target == Tab.QUEUE || provider) tooltip(nav, label);
            navigation.add(nav);
        }
        layoutProviderMenu();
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
        Component playlistsLabel = NeteaseAccountScreen.label("my_playlists");
        if (tab == Tab.NETEASE) {
            Component mode = NeteaseAccountScreen.label(playlistMode ? "playlists_title" : "song_search_mode");
            var toggle = button(bodyX, searchY, actionWidth, CONTROL_HEIGHT, mode, Kind.OUTLINE, this::toggleNeteaseSearch);
            tooltip(toggle, NeteaseAccountScreen.label("switch_search_mode"));
            searchFieldInset = actionWidth + GAP;
        } else searchFieldInset = 0;
        var type = StudioNanoVG.get();
        int playlistWidth = tab == Tab.NETEASE ? Math.min(bodyWidth / 2, Math.max(70,
                (int) Math.ceil(type.width(playlistsLabel.getString(), StudioNanoVG.SMALL)) + 31)) : 0;
        neteaseHeaderActions = tab == Tab.NETEASE && !layout.compactHeight() && bodyWidth >= 93 + playlistWidth + 2 * GAP
                + (int) Math.ceil(type.width(pageTitle().getString(), StudioNanoVG.TITLE));
        if (showSearch || (tab == Tab.NETEASE && !neteaseHeaderActions)) rowY = y + layout.sourceListY();
        if (neteaseHeaderActions) rowY += 3; // Give the count label room below the search field.
        rowStride = layout.trackStride(rowY, y + layout.listBottom());
        int fieldLeft = bodyX + searchFieldInset;
        input = null;
        searchSuggestions = List.of();
        suggestionViewport.update(0, 0, true);
        clearFilter = null;
        manageSources = null;
        importPlaylist = null;
        addTrack = null;
        neteaseAccount = neteasePlaylists = null;
        if ((!custom && tab != Tab.HISTORY && tab != Tab.QUEUE) || showSearch) {
            int clearInset = tab == Tab.LOCAL ? CONTROL_HEIGHT : 0;
            input = addRenderableWidget(new EditBox(studioFont, fieldLeft + FIELD_TEXT_X, searchY + CONTROL_HEIGHT / 2 - StudioInputFont.CENTER_OFFSET,
                    Math.max(1, fieldRight - fieldLeft - FIELD_TEXT_X - FIELD_END_INSET - clearInset), 13,
                    showSearch ? tab.action : tab.title));
            input.setBordered(false);
            input.setMaxLength(tab == Tab.LINK ? 8192 : SearchHistory.MAX_QUERY_LENGTH);
            input.setHint((showingPlaylists() ? NeteaseAccountScreen.label("playlist_keyword") : tab.hint).copy().withStyle(style -> style.withColor(MUTED)));
            input.setValue(switch (tab) { case LOCAL -> query; case SOURCE, NETEASE -> onlineSearch().keywords; case LINK -> link; default -> ""; });
            input.setTextColor(ON_SURFACE);
            input.setTextShadow(false);
            if (onlineTab()) refreshSuggestions();
            input.setResponder(value -> {
                switch (tab) {
                    case LOCAL -> { query = value; offset = 0; filter(); }
                    case SOURCE, NETEASE -> {
                        onlineSearch().keywords = value;
                        suggestionsDismissed = false;
                        refreshSuggestions();
                        update();
                    }
                    case LINK -> { link = value; update(); }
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
                var imported = lastPlaylist;
                boolean canPlayImport = imported != null && !imported.tracks().isEmpty()
                        && customSearch.results == imported.tracks();
                int actions = canPlayImport ? 4 : 3;
                int buttonWidth = (bodyWidth - (actions - 1) * gap) / actions;
                int startX = bodyX + (bodyWidth - actions * buttonWidth - (actions - 1) * gap) / 2;
                int step = buttonWidth + gap;
                addTrack = button(startX, sourceActionsY, buttonWidth, sourceActionsHeight,
                        tr("emotecraft_music.source.add_track"), showSearch ? Kind.OUTLINE : Kind.PRIMARY,
                        this::addSourceTrack);
                importPlaylist = button(startX + step, sourceActionsY, buttonWidth, sourceActionsHeight,
                        tr("emotecraft_music.source.import_playlist"), Kind.OUTLINE, this::openPlaylistImport);
                tooltip(importPlaylist, tr("emotecraft_music.playlist.title"));
                manageSources = button(startX + 2 * step, sourceActionsY, buttonWidth, sourceActionsHeight,
                        manageLabel, Kind.OUTLINE, this::openSourceManager);
                if (canPlayImport) button(startX + 3 * step, sourceActionsY, buttonWidth, sourceActionsHeight,
                        tr("emotecraft_music.queue.play_playlist"), Kind.PRIMARY,
                        () -> music.confirmPlaylist(minecraft, this,
                                () -> music.playPlaylist(minecraft, imported.tracks(), this::report)));
            } else {
                manageSources = button(right - actionWidth, searchY, actionWidth, CONTROL_HEIGHT,
                        manageLabel, Kind.PRIMARY, this::openSourceManager);
            }
        } else if (tab == Tab.QUEUE) {
            submit = null;
            if (showingLocalPlaylists) playlistsPanel.mount(bodyX, bodyWidth, searchY, rowY, y + layout.listBottom(), rowStride);
            else queuePanel.mount(bodyX, bodyWidth, searchY, rowY, y + layout.listBottom(), rowStride, this::addRenderableWidget);
        } else {
            submit = button(right - actionWidth, searchY, actionWidth, CONTROL_HEIGHT, tab.action,
                    tab == Tab.HISTORY ? Kind.OUTLINE : Kind.PRIMARY, this::submit);
        }
        if (tab == Tab.NETEASE) {
            int actionY = neteaseHeaderActions ? searchY - CONTROL_HEIGHT - 3 : y + layout.sourceActionsY();
            int actionHeight = neteaseHeaderActions ? CONTROL_HEIGHT : layout.sourceActionsHeight();
            int accountWidth = Math.min(neteaseHeaderActions ? 93 : 125, bodyWidth - playlistWidth - GAP);
            int accountX = neteaseHeaderActions ? right - playlistWidth - GAP - accountWidth : bodyX;
            int playlistX = right - playlistWidth;
            neteaseAccount = button(accountX, actionY, accountWidth, actionHeight,
                    NeteaseAccountScreen.label("home_guest"), Kind.NETEASE_ACCOUNT, () -> openNeteasePanel(true));
            neteaseAccount.active = NeteaseMusic.supported();
            neteasePlaylists = button(playlistX, actionY, playlistWidth, actionHeight,
                    playlistsLabel, Kind.NETEASE_COLLECTION, () -> openNeteasePanel(false));
        }
        cancelClear = tab == Tab.HISTORY ? button(right - actionWidth - 53, searchY, 49, CONTROL_HEIGHT,
                tr("emotecraft_music.studio.cancel"), Kind.TEXT, () -> { confirmingClear = false; update(); }) : null;
        int rowCount = tab == Tab.QUEUE ? 0 : StudioLayout.rowsBetween(rowY, y + layout.listBottom(), rowStride);
        trackPageSize = rowCount;
        for (int i = 0; i < (rowCount == 0 ? 0 : rowCount + 1); i++) {
            int index = i;
            int rowTop = rowY + rowStride * i;
            int actionSpan = showingPlaylists() ? 0 : Math.min(tab == Tab.NETEASE ? 24 : 48, bodyWidth / 4);
            rows.add(addWidget(new StudioButton(bodyX, rowTop, bodyWidth - actionSpan - 13, rowStride - 3, tr("emotecraft_music.studio.track"), Kind.ROW, () -> {
                int selected = firstTrackRow + index;
                if (selected >= resultCount()) return;
                if (showingPlaylists()) {
                    minecraft.gui.setScreen(new NeteasePlaylistScreen(this, music, playlistResults.rows().get(selected), true));
                    return;
                }
                var source = filtered.get(selected);
                if (source.isOnlineSong()) minecraft.gui.setScreen(new OnlineSongScreen(this, music, source));
                else music.start(minecraft, source, this::report);
            })));
            Component moreLabel = tr("emotecraft_music.actions.more");
            Runnable more = () -> {
                int selected = firstTrackRow + index;
                if (selected < filtered.size()) openActions(filtered.get(selected));
            };
            if (tab == Tab.NETEASE) {
                var button = addWidget(new StudioButton(right - actionSpan - 8, rowTop, actionSpan, rowStride - 3, moreLabel, Kind.NETEASE_MORE, more));
                tooltip(button, moreLabel);
                rowActions.add(button);
            } else {
                rowActions.add(addWidget(new StudioActionButton(right - actionSpan - 8, rowTop,
                        actionSpan, rowStride - 3, moreLabel, false, null, ignored -> more.run())));
            }
        }
        int toolsWidth = layout.rail() ? RAIL_WIDTH - 18 : 53;
        int toolsX = layout.rail() ? x + 9 : right - toolsWidth;
        int toolsY = layout.rail() ? y + layout.railToolsY()
                : y + centeredTop(HEADER_CENTER_Y, CONTROL_HEIGHT);
        tools = addRenderableWidget(new StudioActionButton(toolsX, toolsY, toolsWidth,
                tr("emotecraft_music.actions.tools"), false, ignored -> openActions(null)));
        listSwitch = null;
        if (tab == Tab.QUEUE) {
            int switchWidth = Math.min(108, bodyWidth / 2);
            int switchX = (layout.compactHeight() ? toolsX - GAP : right) - switchWidth;
            int switchY = layout.compactHeight() ? toolsY
                    : y + centeredTop(layout.headingY() + 5, CONTROL_HEIGHT);
            var switchLabel = MusicLocalPlaylistPanel.label(showingLocalPlaylists ? "queue" : "title");
            listSwitch = button(switchX, switchY, switchWidth, CONTROL_HEIGHT, switchLabel,
                    Kind.OUTLINE, () -> showListView(!showingLocalPlaylists));
            tooltip(listSwitch, switchLabel);
        }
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
        trackScroll.snap(offset);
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
        customSearch.revision++;
        customSearch.searching = false;
        customSearch.nextCursor = -1;
        customSearch.submitted = "";
        customSearch.error = null;
        customSearch.results = List.of();
        tabOffsets[Tab.SOURCE.ordinal()] = 0;
        if (tab == Tab.SOURCE) offset = 0;
    }

    private void refreshSources() {
        loadingSources = true;
        sourceError = null;
        if (tab == Tab.SOURCE) update();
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
                int menuFocus = providerMenu.indexOf(getFocused());
                rebuildWidgets();
                if (providerExpanded && menuFocus >= 0) setInitialFocus(providerMenu.get(menuFocus));
                else if (editing && input != null) setInitialFocus(input);
                else if (managing) setInitialFocus(manageSources);
                else if (client.getLastInputType().isKeyboard()) setInitialFocus(navigation.get(navigationIndex(Tab.SOURCE)));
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
            customSearch.results = playlist.tracks();
            listChanged = System.nanoTime();
        }));
    }

    private void addSourceTrack() {
        var source = activeSource();
        if (tab != Tab.SOURCE || loadingSources || source == null) return;
        minecraft.gui.setScreen(new CustomMusicTrackScreen(this, music.sources().custom(), source, track -> {
            if (tab != Tab.SOURCE || !source.equals(activeSource())) return;
            clearSourceResults();
            customSearch.results = List.of(track);
            listChanged = System.nanoTime();
        }));
    }

    private StudioButton button(int x, int y, int w, int h, Component text, Kind kind, Runnable action) {
        return addRenderableWidget(new StudioButton(x, y, w, h, text, kind, action));
    }

    private void showListView(boolean playlists) {
        if (queuePanel.cancelDrag()) setDragging(false);
        showingLocalPlaylists = playlists;
        rebuildWidgets();
        if (minecraft.getLastInputType().isKeyboard()) setInitialFocus(listSwitch);
    }

    private void showLoadedQueue() {
        showListView(false);
        report(MusicLocalPlaylistPanel.label("loaded"), false);
    }

    void showQueue(Minecraft client) {
        if (client.gui.screen() == this) {
            if (tab == Tab.QUEUE && showingLocalPlaylists) showListView(false);
            else {
                showingLocalPlaylists = false;
                switchTab(Tab.QUEUE);
            }
        } else {
            showingLocalPlaylists = false;
            selectTab(Tab.QUEUE);
            client.gui.setScreen(this);
        }
    }

    private static boolean isProvider(Tab tab) {
        return tab == Tab.SOURCE || tab == Tab.NETEASE;
    }

    static int navigationCount() { return NAV_TABS.size(); }

    private static int navigationIndex(Tab tab) {
        return NAV_TABS.indexOf(isProvider(tab) ? Tab.SOURCE : tab);
    }

    private static float providerLabelWidth(Tab target) {
        return StudioNanoVG.get().width(StudioTypography.separateScripts(target.label.getString()), StudioNanoVG.BODY);
    }

    private static String providerIcon(Tab target) {
        return target == Tab.NETEASE ? "nav_globe" : "rail_source";
    }

    private int navSpan(StudioButton nav) {
        return nav.getWidth() + (nav.kind == Kind.PROVIDER_NAV ? PROVIDER_ARROW_WIDTH : 0);
    }

    private void layoutProviderMenu() {
        var anchor = navigation.get(navigationIndex(providerTab));
        int labelsWidth = (int) Math.ceil(Math.max(providerLabelWidth(Tab.NETEASE), providerLabelWidth(Tab.SOURCE)));
        int rowWidth = Math.max(navSpan(anchor), NAV_LABEL_INSET + labelsWidth + NAV_TRAILING_INSET + 6);
        providerMenuWidth = Math.min(rowWidth + 2 * PROVIDER_MENU_INSET, bodyWidth);
        providerMenuX = Math.clamp(anchor.getX() - PROVIDER_MENU_INSET, x + layout.inset() / 2,
                bodyX + bodyWidth - providerMenuWidth);
        providerMenuY = anchor.getY() + CONTROL_HEIGHT + PROVIDER_MENU_GAP;
        addProviderChoice(Tab.NETEASE);
        addProviderChoice(Tab.SOURCE);
        if (providerExpanded) providerMenu.forEach(this::addWidget);
    }

    private int providerMenuHeight() {
        return 2 * PROVIDER_MENU_INSET + providerMenu.size() * CONTROL_HEIGHT
                + (providerMenu.size() - 1) * PROVIDER_MENU_GAP;
    }

    private void addProviderChoice(Tab target) {
        var item = new StudioButton(providerMenuX + PROVIDER_MENU_INSET,
                providerMenuY + PROVIDER_MENU_INSET + (CONTROL_HEIGHT + PROVIDER_MENU_GAP) * providerMenu.size(),
                providerMenuWidth - 2 * PROVIDER_MENU_INSET, CONTROL_HEIGHT, target.label, Kind.PROVIDER_CHOICE,
                () -> switchTab(target));
        item.navIcon = providerIcon(target);
        item.selected = target == providerTab;
        providerMenu.add(item);
    }

    private void toggleProviderMenu() {
        if (providerExpanded) { closeProviderMenu(); return; }
        setProviderExpanded(true);
        dismissSuggestions();
        providerMenu.forEach(this::addWidget);
        if (minecraft.getLastInputType().isKeyboard()) focusProviderChoice();
    }

    private void focusProviderChoice() {
        setInitialFocus(providerMenu.stream().filter(item -> item.selected).findFirst().orElseThrow());
    }

    private void setProviderExpanded(boolean expanded) {
        providerExpanded = expanded;
        providerMotion.approach(expanded ? 1 : 0, PROVIDER_MENU_MOTION);
    }

    private void closeProviderMenu() {
        setProviderExpanded(false);
        if (providerMenu.contains(getFocused())) setFocused(null);
        providerMenu.forEach(this::removeWidget);
        if (minecraft.getLastInputType().isKeyboard()) setInitialFocus(providerArrow);
    }

    private void openNeteasePanel(boolean account) {
        minecraft.gui.setScreen(account ? new NeteaseAccountScreen(this, music) : new NeteasePlaylistScreen(this, music, null));
    }

    private void switchTab(Tab target) {
        boolean wasExpanded = providerExpanded;
        if (wasExpanded) closeProviderMenu();
        boolean changed = selectTab(target);
        if (!changed) return;
        rebuildWidgets();
        if (minecraft.getLastInputType().isKeyboard()) setInitialFocus(navigation.get(navigationIndex(target)));
        if (changed && target == Tab.SOURCE) refreshSources();
    }

    private boolean selectTab(Tab target) {
        if (tab == target) return false;
        if (tab == Tab.QUEUE && queuePanel.cancelDrag()) setDragging(false);
        tabOffsets[tab.ordinal()] = offset;
        tab = target;
        if (isProvider(target)) providerTab = target;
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
            case SOURCE, NETEASE -> searchOnline();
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

    private void toggleNeteaseSearch() {
        onlineSearch().savedOffset = offset;
        playlistMode = !playlistMode;
        offset = tabOffsets[Tab.NETEASE.ordinal()] = onlineSearch().savedOffset;
        trackScroll.snap(offset);
        dismissSuggestions();
        rebuildWidgets();
    }

    private void loadPlaylistPage(String term, int remoteOffset) {
        var search = playlistSearch;
        long revision = ++search.revision;
        search.submitted = term;
        search.searching = true;
        if (search.error != null && status == search.error) { status = null; statusError = false; }
        search.error = null;
        filter();
        var client = minecraft;
        CustomMusicSourceScreen.runAsync(client, () -> music.sources().netease().searchPlaylists(term, remoteOffset),
                (loaded, failure) -> {
                    if (search.revision != revision) return;
                    search.searching = false;
                    if (failure == null) {
                        playlistOffset = remoteOffset;
                        playlistResults = loaded;
                        search.savedOffset = 0;
                        if (playlistMode) {
                            tabOffsets[Tab.NETEASE.ordinal()] = 0;
                            if (showingPlaylists()) { offset = 0; trackScroll.snap(0); }
                        }
                    } else {
                        search.error = MusicText.failure(failure, tr("emotecraft_music.studio.search_failed"));
                        if (showingPlaylists() && resultCount() > 0 && layout.compactHeight()) report(search.error, true);
                    }
                    if (client.gui.screen() == this && showingPlaylists()) {
                        listChanged = System.nanoTime();
                        filter();
                    }
                });
    }

    private void searchOnline() {
        Tab requested = tab;
        boolean builtIn = requested == Tab.NETEASE;
        OnlineSearch search = onlineSearch();
        String term = search.keywords.strip();
        var source = builtIn ? null : activeSource();
        if (!search.canSubmit() || (builtIn ? !NeteaseMusic.supported()
                : loadingSources || source == null || !source.canSearch())) return;
        music.recordSearch(builtIn, term);
        dismissSuggestions();
        if (showingPlaylists()) {
            playlistResults = new NeteaseMusic.Page(List.of(), false);
            playlistOffset = offset = 0;
            trackScroll.snap(0);
            loadPlaylistPage(term, 0);
            return;
        }
        boolean imported = tab == Tab.SOURCE && lastPlaylist != null && search.results == lastPlaylist.tracks();
        search.submitted = term;
        search.results = List.of();
        search.nextCursor = -1;
        offset = tabOffsets[requested.ordinal()] = 0;
        trackScroll.snap(0);
        if (imported) rebuildWidgets(); // Remove the old playlist's play button.
        loadSongs(0, 0);
    }

    private String displayedCount() {
        return filtered.size() + ((tab == Tab.LOCAL && truncated) || hasMoreSongs() ? "+" : "");
    }

    private boolean hasMoreSongs() {
        return onlineTab() && !showingPlaylists() && onlineSearch().nextCursor >= 0
                && (tab != Tab.SOURCE || !loadingSources && activeSource() != null);
    }

    private void loadSongs(int cursor, int advance) {
        var requested = tab;
        var search = onlineSearch();
        var term = search.submitted;
        var source = requested == Tab.SOURCE ? activeSource() : null;
        int origin = offset;
        long revision = ++search.revision;
        search.searching = true;
        if (search.error != null && status == search.error) { status = null; statusError = false; }
        search.error = null;
        filter();
        var client = minecraft;
        CustomMusicSourceScreen.runAsync(client,
                () -> requested == Tab.NETEASE ? music.sources().netease().searchPage(term, cursor)
                        : music.sources().custom().searchPage(term, source.id(), cursor),
                (loaded, failure) -> {
                    if (search.revision != revision) return;
                    search.searching = false;
                    boolean visible = client.gui.screen() == this && tab == requested && !showingPlaylists();
                    if (failure == null) {
                        var merged = new SongPage(search.results, cursor).append(loaded);
                        search.results = merged.rows();
                        search.nextCursor = merged.next();
                        // Do not pull the user back down if they scrolled away during the request.
                        if (visible && offset == origin) offset += advance;
                    } else {
                        search.error = MusicText.failure(failure, tr("emotecraft_music.studio.search_failed"));
                        if (visible && cursor > 0 && layout.compactHeight()) report(search.error, true);
                    }
                    if (visible) {
                        if (cursor == 0) listChanged = System.nanoTime();
                        filter();
                    }
                });
    }

    void openClip(TrackSource track) {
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
        List<TrackSource> tracks = switch (tab) {
            case LOCAL -> library.stream().filter(id -> id.toLowerCase(Locale.ROOT).contains(needle)).map(TrackSource::library).toList();
            case SOURCE -> customSearch.results;
            case NETEASE -> showingPlaylists() ? List.of() : neteaseSearch.results;
            case LINK, QUEUE -> List.of();
            case HISTORY -> music.history().entries().stream().map(PlaybackHistory.Entry::source).toList();
        };
        if (!tracks.equals(filtered)) trackScroll.snap(Math.clamp(offset, 0, StudioLayout.maxOffset(tracks.size(), trackPageSize)));
        filtered = tracks;
        update();
        positionTrackRows();
    }

    private void page(int direction) { scroll(direction * trackPageSize); }

    private void scroll(int tracks) {
        int direction = Integer.signum(tracks);
        if (tracks > 0 && offset == StudioLayout.maxOffset(resultCount(), trackPageSize) && hasMoreSongs()) {
            if (!onlineSearch().searching) loadSongs(onlineSearch().nextCursor, tracks);
            return;
        }
        if (showingPlaylists() && !playlistSearch.searching) {
            int last = StudioLayout.maxOffset(resultCount(), trackPageSize);
            if ((direction < 0 && offset == 0 && playlistOffset > 0) ||
                    (direction > 0 && offset == last && playlistResults.more())) {
                loadPlaylistPage(playlistSearch.submitted, playlistOffset + direction * NeteaseMusic.PLAYLIST_PAGE_SIZE);
                return;
            }
        }
        offset += tracks;
        update();
    }

    private void update() {
        if (previous == null) return;
        playing = music.playing(minecraft);
        int pageSize = trackPageSize;
        int last = StudioLayout.maxOffset(resultCount(), pageSize);
        offset = Math.clamp(offset, 0, last);
        boolean canStart = !music.busy();
        boolean remotePrevious = showingPlaylists() && !playlistSearch.searching && playlistOffset > 0;
        boolean remoteNext = showingPlaylists() && !playlistSearch.searching && playlistResults.more();
        previous.visible = next.visible = last > 0 || remotePrevious || remoteNext || hasMoreSongs();
        previous.active = offset > 0 || remotePrevious;
        next.active = offset < last || remoteNext || (hasMoreSongs() && !onlineSearch().searching);
        if (tab == Tab.QUEUE) {
            if (showingLocalPlaylists) playlistsPanel.tick();
            else queuePanel.tick();
        }
        if (clearFilter != null) clearFilter.visible = !query.isEmpty();
        if (addTrack != null) addTrack.active = !loadingSources;
        if (importPlaylist != null) importPlaylist.active = !loadingSources;
        if (neteaseAccount != null) {
            var account = currentNeteaseAccount = music.sources().netease().account();
            Component label = account == null ? NeteaseAccountScreen.label("home_guest")
                    : NeteaseAccountScreen.label("home_user", account.displayName());
            if (!label.equals(neteaseAccount.getMessage())) {
                neteaseAccount.setMessage(label);
            }
            tooltip(neteaseAccount, account == null ? NeteaseAccountScreen.label(NeteaseMusic.supported() ? "sign_in" : "unsupported")
                    : NeteaseAccountScreen.label("home_user_hint", account.displayName(), account.id()));
        }
        if (cancelClear != null) {
            cancelClear.visible = confirmingClear;
            submit.setMessage(confirmingClear ? tr("emotecraft_music.studio.confirm") : tab.action);
        }
        if (submit != null) {
            if (onlineTab())
                submit.setMessage(onlineSearch().searching && !onlineSearch().canSubmit() ? tr("emotecraft_music.studio.searching") : tab.action);
            submit.active = switch (tab) {
                case LOCAL -> canStart && !picking;
                case SOURCE -> !loadingSources && customSearch.canSubmit();
                case NETEASE -> NeteaseMusic.supported() && onlineSearch().canSubmit();
                case LINK -> !link.isBlank() && canStart;
                case HISTORY -> !filtered.isEmpty();
                case QUEUE -> false;
            };
        }
        updateTransport();
    }

    private void positionTrackRows() {
        if (trackPageSize == 0) return;
        displayedTrackOffset = trackScroll.approach(offset, StudioMotion.LIST_SCROLL);
        int pixels = Math.round(displayedTrackOffset * rowStride);
        int first = pixels / rowStride;
        if (first != firstTrackRow && (rows.contains(getFocused()) || rowActions.contains(getFocused()))) setFocused(null);
        firstTrackRow = first;
        int shift = pixels % rowStride;
        boolean canStart = !music.busy();
        for (int i = 0; i < rows.size(); i++) {
            StudioButton row = rows.get(i);
            int index = first + i;
            int top = rowY + i * rowStride - shift;
            row.setY(top);
            rowActions.get(i).setY(top);
            row.visible = index < resultCount() && top < trackViewportBottom() && top + row.getHeight() > rowY;
            rowActions.get(i).visible = row.visible && !showingPlaylists();
            row.followedByRow = top + rowStride < trackViewportBottom() && index + 1 < resultCount();
            row.active = row.visible && (canStart || showingPlaylists() || filtered.get(index).isOnlineSong());
            if (showingPlaylists()) {
                var entry = row.visible ? playlistResults.rows().get(index) : null;
                if (!java.util.Objects.equals(entry, row.playlist)) {
                    row.playlist = entry;
                    row.neteaseRow = entry == null ? null : NeteaseLibraryView.Row.playlist(entry);
                    if (entry != null) row.setMessage(NeteaseAccountScreen.label("playlist_row", entry.name(), entry.count()));
                    tooltip(row, entry == null ? null : row.neteaseRow.overflowHint(row.getWidth(), row.getHeight(), false, false));
                }
                continue;
            }
            TrackSource source = row.visible ? filtered.get(index) : null;
            boolean changed = !java.util.Objects.equals(source, row.track);
            if (changed) {
                row.track = source;
                row.neteaseRow = tab == Tab.NETEASE && source != null ? NeteaseLibraryView.Row.song(source) : null;
                row.trackCaption = source == null || row.neteaseRow != null ? null : MusicText.trackCaption(source);
                if (source != null) {
                    Component title = MusicText.listTitle(source);
                    row.setMessage(title);
                    if (row.neteaseRow == null) tooltip(row, title);
                } else tooltip(row, null);
            }
            if (row.visible) {
                boolean selected = playing != null && source.kind() == playing.kind() && source.value().equals(playing.value());
                if (row.neteaseRow != null && (changed || selected != row.selected))
                    tooltip(row, row.neteaseRow.overflowHint(row.getWidth(), row.getHeight(), selected, false));
                row.selected = selected;
            }
        }
    }

    private void updateTransport() {
        boolean busy = music.preparing() != null;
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

    private void refreshSuggestions() { refreshSuggestions(true); }

    private void refreshSuggestions(boolean reset) {
        int available = suggestionsAbove() ? searchY - SUGGESTION_GAP - y : suggestionSpaceBelow();
        int limit = Math.clamp((available - SUGGESTION_HEADER - 2 * suggestionPadding()) / suggestionRowHeight(), 0, MAX_SUGGESTIONS);
        searchSuggestions = onlineHistory().matching(onlineSearch().keywords);
        suggestionViewport.update(searchSuggestions.size(), limit, reset);
        suggestionScroll.snap(suggestionViewport.offset());
        suggestionScrollPixels = suggestionViewport.offset() * suggestionRowHeight();
    }

    private void dismissSuggestions() {
        suggestionsDismissed = true;
        suggestionViewport.clearSelection();
    }

    private boolean suggestionsVisible() {
        return onlineTab() && input != null && input.isFocused() && !onlineSearch().searching
                && (tab != Tab.SOURCE || !loadingSources) && !suggestionsDismissed && suggestionViewport.rows() > 0;
    }

    private int suggestionRowHeight() { return layout.compactHeight() ? 16 : 17; }
    private int suggestionPadding() { return layout.compactHeight() ? 3 : 4; }

    private int suggestionSpaceBelow() { return y + layout.listBottom() - (searchY + CONTROL_HEIGHT + SUGGESTION_GAP); }

    private boolean suggestionsAbove() {
        return suggestionSpaceBelow() < 2 * suggestionPadding() + SUGGESTION_HEADER + suggestionRowHeight();
    }

    private int suggestionTop() { return suggestionsAbove() ? searchY - SUGGESTION_GAP - suggestionPopupHeight() : searchY + CONTROL_HEIGHT + SUGGESTION_GAP; }
    private int suggestionX() { return bodyX + searchFieldInset; }
    private int suggestionWidth() { return input.getWidth() + FIELD_TEXT_X + FIELD_END_INSET; }
    private int suggestionRowsTop() { return suggestionTop() + suggestionPadding() + SUGGESTION_HEADER; }
    private int suggestionPopupHeight() { return 2 * suggestionPadding() + SUGGESTION_HEADER + suggestionViewport.rows() * suggestionRowHeight(); }
    private int suggestionLeft() { return suggestionX() + suggestionPadding(); }
    private int suggestionRight() { return suggestionX() + suggestionWidth() - suggestionPadding(); }
    private int suggestionRowsRight() { return suggestionRight() - (suggestionViewport.maxOffset() > 0 ? 5 : 0); }
    private int suggestionDeleteX() { return suggestionRowsRight() - suggestionRowHeight(); }
    private int suggestionClearX() {
        int labelWidth = (int) Math.ceil(StudioNanoVG.get().width(historyLabel("clear").getString(), StudioNanoVG.SMALL));
        return Math.max(suggestionX() + suggestionWidth() / 2, suggestionRight() - labelWidth - 12);
    }

    private boolean overSuggestions(double x, double y) {
        return suggestionsVisible() && x >= suggestionX() && x < suggestionX() + suggestionWidth()
                && y >= suggestionTop() && y < suggestionTop() + suggestionPopupHeight();
    }

    private int suggestionAt(double y) {
        double local = y - suggestionRowsTop();
        int stride = suggestionRowHeight();
        if (local < 0 || local >= suggestionViewport.rows() * stride) return -1;
        int index = (int) ((local + suggestionScrollPixels) / stride);
        return index < searchSuggestions.size() ? index : -1;
    }

    private void chooseSuggestion(int index) {
        input.setValue(searchSuggestions.get(index));
        searchOnline();
    }

    private static Component historyLabel(String key) { return tr("emotecraft_music.search_history." + key); }

    private void deleteSuggestion(int index) {
        try {
            onlineHistory().remove(searchSuggestions.get(index));
            refreshSuggestions(false);
            suggestionViewport.select(index);
        } catch (IOException e) {
            report(MusicText.failure(e, historyLabel("delete_failed")), true);
        }
    }

    private void confirmClearSuggestions() {
        var client = minecraft;
        var history = onlineHistory();
        client.gui.setScreen(new StudioConfirmation(historyLabel("clear_title"), historyLabel("clear_detail"),
                historyLabel("clear"), tr("emotecraft_music.studio.cancel"), confirmed -> {
                    if (confirmed) {
                        try {
                            history.clear();
                        } catch (IOException e) {
                            report(MusicText.failure(e, historyLabel("delete_failed")), true);
                        }
                    }
                    client.gui.setScreen(this);
                    if (onlineTab() && input != null) {
                        suggestionsDismissed = false;
                        refreshSuggestions();
                        setInitialFocus(input);
                    }
                }, () -> {}));
    }

    @Override
    protected boolean handleKey(net.minecraft.client.input.KeyEvent event) {
        if (providerExpanded) {
            if (event.isEscape()) { closeProviderMenu(); return true; }
            int focused = providerMenu.indexOf(getFocused());
            switch (event.key()) {
                case InputConstants.KEY_UP, InputConstants.KEY_DOWN, InputConstants.KEY_TAB -> {
                    if (focused < 0) focusProviderChoice();
                    else {
                        int step = event.key() == InputConstants.KEY_UP
                                || (event.key() == InputConstants.KEY_TAB && event.hasShiftDown()) ? -1 : 1;
                        setInitialFocus(providerMenu.get(Math.floorMod(focused + step, providerMenu.size())));
                    }
                }
                default -> {
                    if (event.isConfirmation()) {
                        if (focused < 0) focusProviderChoice();
                        else return providerMenu.get(focused).keyPressed(event);
                    }
                }
            }
            return true;
        }
        if (input != null && event.hasControlDownWithQuirk() && event.key() == InputConstants.KEY_F) {
            setInitialFocus(input);
            if (onlineTab()) {
                suggestionsDismissed = false;
                refreshSuggestions();
            }
            return true;
        }
        if (suggestionsVisible()) {
            if (event.isEscape()) {
                dismissSuggestions();
                return true;
            }
            int key = event.key();
            if (key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN) {
                suggestionViewport.moveSelection(key == InputConstants.KEY_DOWN ? 1 : -1);
                return true;
            }
            int selectedSuggestion = suggestionViewport.selected();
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
        if (input != null && input.isFocused() && event.isEscape()) {
            setFocused(null);
            return true;
        }
        if (input != null && input.isFocused()
                && event.isConfirmation()
                && tab != Tab.LOCAL && submit != null && submit.active) {
            submit();
            return true;
        }
        if (tab == Tab.QUEUE && event.isEscape() && showingLocalPlaylists && playlistsPanel.back()) return true;
        if (tab == Tab.QUEUE && event.isEscape() && !showingLocalPlaylists && queuePanel.cancelDrag()) {
            setDragging(false);
            return true;
        }
        if (tab == Tab.HISTORY && confirmingClear && event.isEscape()) {
            confirmingClear = false;
            update();
            setInitialFocus(submit);
            return true;
        }
        if (trackPageSize > 0 && next.visible && (input == null || !input.isFocused())
                && (event.key() == InputConstants.KEY_HOME || event.key() == InputConstants.KEY_END)) {
            offset = event.key() == InputConstants.KEY_HOME ? 0 : StudioLayout.maxOffset(resultCount(), trackPageSize);
            update();
            return true;
        }
        if (trackPageSize > 0 && next.visible && (event.key() == InputConstants.KEY_PAGEUP
                || event.key() == InputConstants.KEY_PAGEDOWN)) {
            dismissSuggestions();
            page(event.key() == InputConstants.KEY_PAGEUP ? -1 : 1);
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
        if (providerExpanded) return true;
        if (overSuggestions(mx, my)) {
            if (scrollY != 0) suggestionViewport.scroll(scrollY < 0 ? 1 : -1);
            return true;
        }
        if (tab == Tab.QUEUE && (showingLocalPlaylists ? playlistsPanel.scroll(mx, my, scrollY)
                : queuePanel.scroll(mx, my, scrollY))) return true;
        if (scrollY != 0 && mx >= bodyX && mx < bodyX + bodyWidth && my >= rowY && my < trackViewportBottom() && next.visible) {
            dismissSuggestions();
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
            int titleEnd = listSwitch != null && layout.compactHeight() ? listSwitch.getX()
                    : next.visible && layout.compactHeight() ? previous.getX() : tools.getX();
            text(g, layout.compactHeight() ? pageTitle() : tr("emotecraft_music.studio.title"), titleX, headerCenter,
                    ON_SURFACE, titleEnd - titleX - GAP, StudioNanoVG.SECTION);
        }
        sprite(g, "studio_logo", left, centeredTop(headerCenter, logoSize), logoSize, logoSize);
        float selection = selectedTab.approach(navigationIndex(tab), 245_000_000L);
        int index = Math.min(navigation.size() - 1, (int) selection);
        var first = navigation.get(index);
        var second = navigation.get(Math.min(index + 1, navigation.size() - 1));
        float mix = selection - index;
        sprite(g, layout.rail() ? "nav_selected" : "segment_selected",
                lerp(first.getX(), second.getX(), mix), lerp(first.getY(), second.getY(), mix),
                lerp(navSpan(first), navSpan(second), mix), CONTROL_HEIGHT);
        if (!layout.compactHeight()) {
            int headingCenter = y + layout.headingY() + 5;
            text(g, pageTitle(), bodyX, headingCenter, ON_SURFACE,
                    listSwitch != null ? listSwitch.getX() - bodyX - GAP
                            : neteaseHeaderActions ? neteaseAccount.getX() - bodyX - GAP : bodyWidth, StudioNanoVG.TITLE);
        }
        float windowOpacity = StudioSkin.alpha();
        float tabOpacity = StudioMotion.reduced() ? 1 : .40f + .60f * StudioMotion.ease(StudioMotion.elapsed(tabChanged, 215_000_000L));
        StudioSkin.opacity(windowOpacity * tabOpacity);
        if (tab == Tab.QUEUE) {
            if (showingLocalPlaylists) playlistsPanel.extractStatus(g);
            else {
                queuePanel.extractToolbar(g);
                if (queuePanel.empty()) emptyMessage(g, tr("emotecraft_music.queue.empty"), MUTED);
            }
        } else {
            positionTrackRows();
            extractTrackPage(g, right);
        }
        StudioSkin.opacity(windowOpacity);
        extractPlayer(g);
        providerReveal = providerMotion.approach(providerExpanded ? 1 : 0, PROVIDER_MENU_MOTION);
        extractControls(g, mx, my, delta);
        if (trackPageSize > 0) {
            g.enableScissor(bodyX, rowY, right, trackViewportBottom());
            try {
                int rowMouseY = my >= rowY && my < trackViewportBottom() ? my : -1;
                for (int i = 0; i < rows.size(); i++) {
                    rows.get(i).extractRenderState(g, mx, rowMouseY, delta);
                    rowActions.get(i).extractRenderState(g, mx, rowMouseY, delta);
                }
            } finally { g.disableScissor(); }
        }
        extractSearchSuggestions(g, mx, my);
        if (providerExpanded) obscureWidgetTooltips();
        if (providerReveal > 0) {
            g.nextStratum();
            float previous = StudioSkin.opacity(windowOpacity * providerReveal);
            try {
                StudioSkin.popover(g, providerMenuX, providerMenuY, providerMenuWidth, providerMenuHeight());
                for (var item : providerMenu) {
                    item.extractRenderState(g, providerExpanded ? mx : -1, providerExpanded ? my : -1, delta);
                }
            } finally {
                StudioSkin.opacity(previous);
            }
        }
    }

    private int trackViewportBottom() { return rowY + trackPageSize * rowStride - 3; }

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
        if (!layout.compactHeight() && tab == Tab.SOURCE && !filtered.isEmpty() && !customSearch.submitted.isEmpty()) {
            text(g, tr("emotecraft_music.studio.tracks", displayedCount()), bodyX + CONTENT_TEXT_INSET,
                    rowY - 6, MUTED, bodyWidth - CONTENT_TEXT_INSET, StudioNanoVG.SMALL);
        } else if (!layout.compactHeight() && tab != Tab.SOURCE && tab != Tab.LINK && resultCount() > 0 && !rows.isEmpty()) {
            Component count = showingPlaylists() ? NeteaseAccountScreen.label("item_range", playlistOffset + 1, playlistOffset + resultCount())
                    : tr("emotecraft_music.studio.tracks", displayedCount());
            text(g, count, bodyX + CONTENT_TEXT_INSET, rowY - 6, MUTED, bodyWidth, StudioNanoVG.SMALL);
        }
        if (resultCount() == 0 && onlineTab()) {
            var search = onlineSearch();
            boolean custom = tab == Tab.SOURCE;
            boolean loading = search.searching || (custom && loadingSources);
            boolean error = search.error != null || (custom ? sourceError != null : !NeteaseMusic.supported());
            boolean idle = !loading && !error && search.submitted.isEmpty();
            Component message = custom ? sourceMessage() : neteaseMessage();
            NeteaseLibraryView.centeredState(g, bodyX, rowY, bodyWidth, y + layout.listBottom() - rowY - 3,
                    error ? "warning" : "search_icon",
                    idle ? NeteaseAccountScreen.label("discover") : message,
                    idle ? message : Component.empty(), loading, error);
        } else if (resultCount() == 0 && rowY + 13 <= y + layout.listBottom()) {
            emptyMessage(g, switch (tab) {
                case LOCAL -> query.isBlank() ? tr("emotecraft_music.studio.local_empty") : tr("emotecraft_music.studio.local_no_match");
                case SOURCE -> sourceMessage();
                case NETEASE -> neteaseMessage();
                case LINK -> tr("emotecraft_music.studio.link_prompt");
                case HISTORY -> tr("emotecraft_music.studio.history_empty");
                case QUEUE -> Component.empty();
            }, (tab == Tab.SOURCE && sourceError != null || onlineTab() && onlineSearch().error != null) ? ERROR : MUTED);
        }
        if (resultCount() > 0 && next.visible) {
            Component range = showingPlaylists()
                    ? NeteaseAccountScreen.label("item_range", playlistOffset + offset + 1, playlistOffset + Math.min(offset + trackPageSize, resultCount()))
                    : tr("emotecraft_music.studio.page_range", offset + 1, Math.min(offset + trackPageSize, resultCount()), displayedCount());
            boolean failed = onlineTab() && onlineSearch().error != null;
            if (failed) range = onlineSearch().error;
            else if (onlineTab() && onlineSearch().searching) range = tr("emotecraft_music.studio.searching");
            if (!layout.compactHeight()) text(g, range,
                    bodyX + CONTENT_TEXT_INSET, pagerY + CONTROL_HEIGHT / 2f, failed ? ERROR : MUTED, bodyWidth - 58);
            if (StudioLayout.maxOffset(resultCount(), trackPageSize) == 0) return;
            int trackHeight = trackPageSize * rowStride - 3;
            int thumb = Math.min(trackHeight, Math.max(8, trackHeight * trackPageSize / resultCount()));
            int top = rowY + Math.round((trackHeight - thumb) * displayedTrackOffset / StudioLayout.maxOffset(resultCount(), trackPageSize));
            g.fill(right - 3, rowY, right - 1, rowY + trackHeight, StudioSkin.modulate(StudioPalette.SEPARATOR));
            g.fill(right - 3, top, right - 1, top + thumb, StudioSkin.modulate(PRIMARY));
        }
    }

    private void extractSearchSuggestions(GuiGraphicsExtractor g, int mx, int my) {
        if (!suggestionsVisible()) return;
        int top = suggestionTop();
        int width = suggestionWidth();
        suggestionScrollPixels = Math.round(suggestionScroll.approach(suggestionViewport.offset(), StudioMotion.LIST_SCROLL) * suggestionRowHeight());
        boolean over = overSuggestions(mx, my);
        int hovered = over ? suggestionAt(my) : -1;
        if (over) obscureWidgetTooltips();
        g.nextStratum();
        StudioSkin.popover(g, suggestionX(), top, width, suggestionPopupHeight());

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
        int rowsRight = suggestionRowsRight();
        int visibleRows = suggestionViewport.rows();
        int listHeight = visibleRows * rowHeight;
        int first = suggestionScrollPixels / rowHeight;
        int end = Math.min(searchSuggestions.size(), (suggestionScrollPixels + listHeight + rowHeight - 1) / rowHeight);
        g.enableScissor(left, rowsTop, rowsRight, rowsTop + listHeight);
        try {
            for (int i = first; i < end; i++) {
                int rowTop = rowsTop + i * rowHeight - suggestionScrollPixels;
                float center = rowTop + rowHeight / 2f;
                boolean deleting = i == hovered && mx >= deleteX && mx < rowsRight;
                boolean selected = i == suggestionViewport.selected();
                boolean rowHovered = i == hovered && mx >= left && mx < deleteX;
                StudioSkin.drawTinted(g, "search_history_block", left, rowTop, rowsRight - left, rowHeight - 1,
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
        } finally {
            g.disableScissor();
        }
        int maxOffset = suggestionViewport.maxOffset();
        if (maxOffset > 0) {
            int height = visibleRows * rowHeight - 1;
            int thumb = Math.max(6, height * visibleRows / searchSuggestions.size());
            int thumbY = rowsTop + Math.round((height - thumb) * suggestionScrollPixels / (float) (maxOffset * rowHeight));
            g.fill(right - 2, rowsTop, right, rowsTop + height, StudioSkin.modulate(DIVIDER));
            g.fill(right - 2, thumbY, right, thumbY + thumb, StudioSkin.modulate(StudioPalette.SECONDARY));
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
        if (tab == Tab.QUEUE && showingLocalPlaylists) return playlistsPanel.title();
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
        if (customSearch.searching) return tr("emotecraft_music.studio.looking");
        if (customSearch.error != null) return customSearch.error;
        if (!customSearch.submitted.isEmpty()) return tr("emotecraft_music.studio.search_empty");
        return tr(source.searchable() ? "emotecraft_music.studio.search_prompt" : "emotecraft_music.source.catalog_hint");
    }

    private Component neteaseMessage() {
        if (!NeteaseMusic.supported()) return tr("emotecraft_music.netease.unsupported");
        var search = onlineSearch();
        if (search.searching) return tr("emotecraft_music.studio.looking");
        if (search.error != null) return search.error;
        if (showingPlaylists()) return NeteaseAccountScreen.label(search.submitted.isEmpty() ? "playlist_keyword" : "playlist_search_empty");
        return tr(neteaseSearch.submitted.isEmpty() ? "emotecraft_music.studio.search_prompt" : "emotecraft_music.studio.search_empty");
    }

    @Override public void onClose() { dismiss(() -> minecraft.gui.setScreen(null)); }

    private static int lerp(int a, int b, float t) { return Math.round(a + (b - a) * t); }

    private String tabIcon() {
        return switch (tab) {
            case LOCAL -> "local";
            case SOURCE, NETEASE -> "online";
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
            if (onlineTab() && onlineSearch().searching) StudioMotion.activity(g, middle - 8, start + 13);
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
        if (providerExpanded) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                var home = navigation.get(navigationIndex(providerTab));
                if (home.isMouseOver(event.x(), event.y()) || providerArrow.isMouseOver(event.x(), event.y())) {
                    closeProviderMenu();
                    return super.clickWindow(event, doubleClick);
                }
            }
            for (var item : providerMenu) {
                if (item.isMouseOver(event.x(), event.y())) {
                    item.mouseClicked(event, doubleClick);
                    return true;
                }
            }
            if (event.x() < providerMenuX || event.x() >= providerMenuX + providerMenuWidth
                    || event.y() < providerMenuY || event.y() >= providerMenuY + providerMenuHeight()) {
                closeProviderMenu();
            }
            return true;
        }
        if (overSuggestions(event.x(), event.y())) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                int index = suggestionAt(event.y());
                double mx = event.x();
                if (index >= 0) {
                    if (mx >= suggestionDeleteX() && mx < suggestionRowsRight()) deleteSuggestion(index);
                    else if (mx >= suggestionLeft() && mx < suggestionDeleteX()) chooseSuggestion(index);
                } else if (event.y() >= suggestionTop() + suggestionPadding() && event.y() < suggestionRowsTop()
                        && mx >= suggestionClearX() && mx < suggestionRight()) {
                    confirmClearSuggestions();
                }
            }
            return true;
        }
        boolean onSearch = input != null && event.x() >= suggestionX()
                && event.x() < suggestionX() + suggestionWidth() && event.y() >= searchY && event.y() < searchY + CONTROL_HEIGHT;
        if (onSearch && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            if (onlineTab()) {
                suggestionsDismissed = false;
                refreshSuggestions();
            }
            if (!super.clickWindow(event, doubleClick)) setInitialFocus(input);
            return true;
        }
        if (!onSearch) dismissSuggestions();
        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT && !showingPlaylists()
                && event.y() >= rowY && event.y() < trackViewportBottom()) {
            for (int i = 0; i < rows.size(); i++) {
                int index = firstTrackRow + i;
                if (index < filtered.size() && rows.get(i).isMouseOver(event.x(), event.y())) {
                    openActions(filtered.get(index));
                    return true;
                }
            }
        }
        if (trackPageSize > 0 && (event.y() < rowY || event.y() >= trackViewportBottom())) {
            for (var row : rows) if (row.isMouseOver(event.x(), event.y())) return true;
            for (var action : rowActions) if (action.isMouseOver(event.x(), event.y())) return true;
        }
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
        boolean busy = music.preparing() != null;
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
        NETEASE(tr("emotecraft_music.netease.tab"), tr("emotecraft_music.netease.title"), tr("emotecraft_music.studio.keyword"), tr("emotecraft_music.studio.search")),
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

    private enum Kind { PRIMARY, OUTLINE, ROW, NAV, PROVIDER_NAV, PROVIDER_ARROW, PROVIDER_CHOICE, TEXT, TRANSPORT, PAUSE, PREVIOUS, NEXT, CLEAR_FILTER, NETEASE_ACCOUNT, NETEASE_COLLECTION, NETEASE_MORE }

    private final class StudioButton extends AbstractButton {
        private final Kind kind;
        private final Runnable action;
        private final StudioMotion.Control motion = new StudioMotion.Control();
        private boolean selected, followedByRow;
        private TrackSource track;
        private NeteaseMusic.Playlist playlist;
        private NeteaseLibraryView.Row neteaseRow;
        private MusicText.TrackCaption trackCaption;
        private String navIcon;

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
            boolean inContent = kind == Kind.ROW || (kind != Kind.PROVIDER_CHOICE && getY() == searchY)
                    || this == addTrack || this == importPlaylist || this == manageSources
                    || this == neteaseAccount || this == neteasePlaylists;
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
            if (kind == Kind.NETEASE_MORE) {
                motion.overlay(g, x, y, w, h, hot, focused);
                for (int i = -1; i <= 1; i++) {
                    int dotX = x + w / 2 - 1 + i * 4, dotY = y + h / 2 - 1;
                    g.fill(dotX, dotY, dotX + 2, dotY + 2, StudioSkin.modulate(hot || focused ? PRIMARY : MUTED));
                }
                return;
            }
            if (kind == Kind.NETEASE_ACCOUNT || kind == Kind.NETEASE_COLLECTION) {
                boolean account = kind == Kind.NETEASE_ACCOUNT;
                if (!account) sprite(g, "nav_selected", x, y, w, h);
                motion.overlay(g, x, y, w, h, hot, focused);
                int icon = Math.min(16, h - 2);
                int iconY = y + (h - icon) / 2;
                var profile = currentNeteaseAccount;
                if (account) StudioTrackArtwork.drawNetease(g, profile == null ? "" : profile.avatar(), x + 4, iconY, icon, true, "account");
                else StudioSkin.drawTinted(g, "rail_library", x + 5, iconY, icon, icon, PRIMARY);
                Component caption = account ? profile == null ? NeteaseAccountScreen.label("sign_in")
                        : Component.literal(profile.displayName()) : getMessage();
                if (!account) StudioSkin.drawTinted(g, "next", x + w - 14, y + (h - 10) / 2, 10, 10, PRIMARY);
                text(g, caption, x + icon + 8, labelY, active ? account ? ON_SURFACE : PRIMARY : DISABLED,
                        w - icon - (account ? 12 : 23), StudioNanoVG.SMALL);
                return;
            }
            if (kind == Kind.ROW) {
                if (selected) sprite(g, "nav_selected", x, y, w, h);
                if (followedByRow) {
                    if (neteaseRow != null) NeteaseLibraryView.divider(g, x, y, w, h);
                    else g.fill(x + (neteaseRow == null ? 14 + StudioTrackArtwork.rowSize(h) : 12 + Math.min(22, h - 3)), y + h + 1, x + w - 7, y + h + 2, StudioSkin.modulate(DIVIDER));
                }
                motion.overlay(g, x, y, w, h, hot, focused);
                if (neteaseRow != null) {
                    neteaseRow.draw(g, x, y, w, h, active, selected, false);
                    return;
                }
                int iconY = y + (h - ICON_SIZE) / 2;
                int artSize = StudioTrackArtwork.rowSize(h);
                StudioTrackArtwork.draw(g, track, x + 7, y + (h - artSize) / 2, artSize, selected);
                int titleX = x + 14 + artSize;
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
                if (trackCaption != null) StudioTrackArtwork.drawCaption(g, trackCaption, titleX, y + h / 2f,
                        titleEnd - titleX, h, active || selected ? ON_SURFACE : DISABLED);
                return;
            }
            if (kind == Kind.PROVIDER_ARROW) {
                motion.overlay(g, x, y, w, h, hot, focused);
                int markX = x + w - NAV_TRAILING_INSET;
                int markY = y + (h - NAV_MARK_SIZE) / 2;
                float half = NAV_MARK_SIZE / 2f;
                var pose = g.pose();
                pose.pushMatrix();
                try {
                    pose.rotateAbout((float) Math.PI * providerReveal, markX + half, markY + half);
                    StudioSkin.drawTinted(g, "nav_expand", markX, markY, NAV_MARK_SIZE, NAV_MARK_SIZE,
                            providerExpanded || isProvider(tab) ? PRIMARY : MUTED);
                } finally {
                    pose.popMatrix();
                }
                return;
            }
            if (kind == Kind.PROVIDER_NAV || kind == Kind.PROVIDER_CHOICE) {
                boolean choice = kind == Kind.PROVIDER_CHOICE;
                if (choice && selected) sprite(g, "nav_selected", x, y, w, h);
                motion.overlay(g, x, y, w, h, hot, focused);
                int ink = selected ? PRIMARY : ON_SURFACE;
                boolean leadingIcon = choice || layout.rail();
                if (leadingIcon) drawNavIcon(g, x, y, h, selected);
                if (choice && selected) {
                    StudioSkin.drawTinted(g, "nav_check", x + w - NAV_TRAILING_INSET,
                            y + (h - NAV_MARK_SIZE) / 2, NAV_MARK_SIZE, NAV_MARK_SIZE, PRIMARY);
                }
                int left = x + (leadingIcon ? NAV_LABEL_INSET : 2);
                int labelWidth = x + w - (choice ? NAV_TRAILING_INSET : 0) - left;
                drawProviderLabel(g, left, labelY, labelWidth, ink, !leadingIcon);
                return;
            }
            if (kind == Kind.NAV || kind == Kind.TEXT) {
                motion.overlay(g, x, y, w, h, hot, focused);
                if (kind == Kind.NAV && layout.rail()) {
                    Tab target = NAV_TABS.get(navigation.indexOf(this));
                    drawNavIcon(g, x, y, h, selected);
                    int labelEnd = x + w - 6;
                    int count = target == Tab.QUEUE ? music.queue().size() : 0;
                    if (count > 0) {
                        String value = count > 99 ? "99+" : Integer.toString(count);
                        var type = StudioNanoVG.get();
                        int countX = x + w - 5 - (int) Math.ceil(type.width(value, StudioNanoVG.SMALL));
                        type.draw(g, value, countX, labelY, MUTED, StudioNanoVG.SMALL);
                        labelEnd = countX - 3;
                    }
                    text(g, getMessage(), x + NAV_LABEL_INSET, labelY, selected ? PRIMARY : ON_SURFACE, labelEnd - x - NAV_LABEL_INSET);
                } else centered(g, x, labelY, w, selected ? PRIMARY : ON_SURFACE);
                return;
            }
            boolean filled = active && kind == Kind.PRIMARY;
            StudioSkin.control(g, x, y, w, h, active, filled);
            motion.overlay(g, x, y, w, h, hot, focused);
            centered(g, x, labelY, w, filled ? ON_PRIMARY : active ? ON_SURFACE : DISABLED);
        }

        private void drawProviderLabel(GuiGraphicsExtractor g, int left, float centerY, int width, int ink, boolean centered) {
            var type = StudioNanoVG.get();
            String label = StudioTypography.separateScripts(getMessage().getString());
            if (width <= 0) return;
            float labelWidth = type.width(label, StudioNanoVG.BODY);
            if (labelWidth <= width) {
                type.draw(g, label, centered ? left + (width - labelWidth) / 2f : left,
                        centerY, ink, StudioNanoVG.BODY);
                return;
            }
            var lines = type.wrap(label, width, StudioNanoVG.SMALL, 2);
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                float labelX = centered ? left + (width - type.width(line, StudioNanoVG.SMALL)) / 2f : left;
                type.draw(g, line, labelX, centerY + (i - (lines.size() - 1) / 2f) * StudioNanoVG.SMALL,
                        ink, StudioNanoVG.SMALL);
            }
        }

        private void drawNavIcon(GuiGraphicsExtractor g, int x, int y, int height, boolean emphasized) {
            int ink = emphasized ? PRIMARY : MUTED;
            int iconY = y + (height - ICON_SIZE) / 2;
            if (kind == Kind.PROVIDER_CHOICE) {
                StudioSkin.drawTinted(g, navIcon, x + PROVIDER_CHOICE_ICON_INSET, iconY, ICON_SIZE, ICON_SIZE, ink);
                return;
            }
            // Leftmost stroke in each 24-unit mask, including its round cap.
            float strokeLeft = switch (navIcon) {
                case "rail_library" -> 2.5f;
                case "rail_source" -> 4f;
                default -> 3f;
            };
            // Match the first title glyph's visible edge, including its small side bearing.
            float iconOffset = .65f - strokeLeft * ICON_SIZE / 24f;
            var pose = g.pose();
            pose.pushMatrix();
            pose.translate(iconOffset, 0);
            StudioSkin.drawTinted(g, navIcon, MusicScreen.this.x + layout.inset(), iconY, ICON_SIZE, ICON_SIZE, ink);
            pose.popMatrix();
        }

        private void centered(GuiGraphicsExtractor g, int x, float y, int width, int color) {
            var type = StudioNanoVG.get();
            String value = type.fit(getMessage().getString(), width - 10, StudioNanoVG.BODY);
            type.draw(g, value, x + (width - type.width(value, StudioNanoVG.BODY)) / 2f, y, color, StudioNanoVG.BODY);
        }
    }
}
