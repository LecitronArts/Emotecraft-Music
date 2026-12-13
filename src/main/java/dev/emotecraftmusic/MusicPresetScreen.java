package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

import static dev.emotecraftmusic.MusicText.tr;

final class MusicPresetScreen extends StudioListPanel {
    private enum Page { LIBRARY, EDIT, TRACK, ACTION }
    private record Row(Component title, String search, TrackSource track, Runnable choose) {}
    private record Field(int x, int y, int width) {}

    private static final String PREFIX = "emotecraft_music.preset.";
    private static final int CONTROL = StudioLayout.CONTROL_HEIGHT;
    private static final int ROW_STEP = CONTROL + 3;
    private final MusicPresetStore store;
    private final List<StudioActionButton> rows = new ArrayList<>();
    private final List<Field> fields = new ArrayList<>();
    private Page page;
    private Draft draft;
    private DraftState original;
    private List<Row> matches = List.of();
    private List<TrackSource> tracks = List.of(), onlineTracks = List.of();
    private List<MusicChoreography.Action> actions = List.of();
    private int offset, listY, timingLabelY, libraryOffset;
    private String libraryQuery = "";
    private String query = "";
    private String submitted = "";
    private boolean onlinePending, storageAvailable;
    private Component status = Component.empty();
    private boolean error;
    private boolean showsCancel;
    private Button up, down, play, onlineSearch;
    private StudioInputFont inputFont;

    MusicPresetScreen(Screen parent, MusicMod music) { this(parent, music, null); }

    MusicPresetScreen(Screen parent, MusicMod music, TrackSource selected) {
        super(parent, music, label("title"));
        store = new MusicPresetStore(music.tracks().directory().resolve("music-presets.json"));
        try {
            store.load();
            storageAvailable = true;
        } catch (IOException e) {
            report(label("load_failed"), true);
        }
        page = selected == null ? Page.LIBRARY : Page.EDIT;
        if (selected != null) { draft = new Draft(selected); original = draft.state(); }
    }

    @Override protected void init() {
        super.init();
        if (inputFont == null) inputFont = new StudioInputFont(font);
        rows.clear();
        fields.clear();
        play = onlineSearch = null;
        if (page == Page.EDIT) initEditor();
        else initPicker();
    }

    private void initPicker() {
        int footer = bottom - 31;
        int small = Math.min(64, span / 5);
        int searchWidth = page == Page.TRACK ? span - small - 6 : span;
        field(left, top + 30, searchWidth, label("filter"), query, 120, value -> {
            query = value;
            offset = 0;
            filter();
        });
        if (page == Page.TRACK) {
            onlineSearch = button(label("online"), left + span - small, top + 30, small, this::searchOnline);
        }
        listY = top + 58;
        for (int y = listY; y + CONTROL <= bottom - 54; y += ROW_STEP) {
            int index = rows.size();
            rows.add(addRenderableWidget(new StudioActionButton(left, y, span, CONTROL, Component.empty(), false,
                    page == Page.ACTION ? "play" : "note", ignored -> matches.get(offset + index).choose().run())));
        }
        button(tr("emotecraft_music.studio.back"), left, footer, small, this::onClose);
        if (page == Page.LIBRARY) {
            addRenderableWidget(new StudioActionButton(left + small + 6, footer, small, label("new"), true,
                    ignored -> edit(new Draft((TrackSource) null))));
        }
        up = button(Component.literal("<"), left + span - 49, footer, 23, () -> scroll(-pageSize()));
        down = button(Component.literal(">"), left + span - 23, footer, 23, () -> scroll(pageSize()));
        filter();
        tickWindow();
    }

    private void initEditor() {
        boolean compact = bottom - top < 182;
        int nameY = top + (compact ? 24 : 31);
        field(left, nameY, span, label("name"), draft.name, MusicPreset.MAX_NAME, value -> draft.name = value);
        int split = (span - 6) / 2;
        int referenceY = nameY + 26;
        var trackButton = addRenderableWidget(new StudioActionButton(left, referenceY, split, CONTROL,
                draft.source == null ? label("choose_track") : MusicText.title(draft.source), false, "note",
                ignored -> openTracks()));
        trackButton.setTrackArtwork(draft.source);
        addRenderableWidget(new StudioActionButton(left + split + 6, referenceY, span - split - 6, CONTROL,
                draft.actionId == null ? label("choose_action") : MusicChoreography.title(draft.actionId),
                false, "play", ignored -> openActions()));
        int editY = referenceY + (compact ? 36 : 42);
        timingLabelY = editY - 13;
        int column = (span - 12) / 3;
        field(left, editY, column, label("start"), draft.start, 12, value -> draft.start = value);
        field(left + column + 6, editY, column, label("length"), draft.length, 12, value -> draft.length = value);
        field(left + (column + 6) * 2, editY, span - (column + 6) * 2, label("offset"), draft.offset, 12,
                value -> draft.offset = value);
        int footer = bottom - 31;
        int small = Math.min(76, (span - 18) / 4);
        button(tr("emotecraft_music.studio.back"), left, footer, small, this::onClose);
        var save = button(label("save"), left + small + 6, footer, small, this::save);
        save.active = storageAvailable;
        if (draft.saved) {
            button(label("delete"), left + 2 * (small + 6), footer, small, () ->
                    confirmAction(label("delete_prompt"), Component.literal(draft.name), label("delete"), this::delete));
        }
        play = addRenderableWidget(new StudioActionButton(left + span - small, footer, small, label("play"), true,
                ignored -> play()));
        tickWindow();
    }

    private void field(int x, int y, int w, Component description, String value, int maxLength, Consumer<String> change) {
        fields.add(new Field(x, y, w));
        var input = addRenderableWidget(new EditBox(inputFont, x + 8, y + CONTROL / 2 - StudioInputFont.CENTER_OFFSET,
                Math.max(1, w - 16), 13, description));
        fieldPadding(input, 8);
        input.setBordered(false);
        input.setMaxLength(maxLength);
        input.setHint(description.copy().withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        input.setTextColor(StudioPalette.LABEL);
        input.setTextShadow(false);
        input.setValue(value);
        input.setResponder(change);
    }

    private void openTracks() {
        var choices = new LinkedHashMap<String, TrackSource>();
        addTrack(choices, draft.source);
        addTrack(choices, TrackSource.demo());
        try {
            for (String id : music.tracks().list(500)) addTrack(choices, TrackSource.library(id));
        } catch (IOException e) {
            if (!java.nio.file.Files.notExists(music.tracks().directory())) {
                report(tr("emotecraft_music.studio.library_failed"), true);
            }
        }
        for (var entry : music.history().entries()) addTrack(choices, entry.source());
        for (var preset : store.entries()) addTrack(choices, preset.source());
        tracks = List.copyOf(choices.values());
        open(Page.TRACK);
    }

    private static void addTrack(LinkedHashMap<String, TrackSource> choices, TrackSource source) {
        if (source != null) choices.putIfAbsent(source.kind().name() + ':' + source.value(), source);
    }

    private void openActions() {
        actions = MusicChoreography.actions();
        open(Page.ACTION);
    }

    private void searchOnline() {
        if (query.isBlank() || loading()) return;
        String term = query.strip();
        onlinePending = true;
        report(label("searching"), false);
        load(() -> music.sources().search(term), found -> {
            onlinePending = false;
            submitted = term;
            onlineTracks = found;
            report(Component.empty(), false);
            offset = 0;
        }, exception -> {
            onlinePending = false;
            report(MusicText.failure(exception, label("online_failed")), true);
        });
    }

    private void filter() {
        String term = query.strip().toLowerCase(Locale.ROOT);
        var shown = new ArrayList<Row>();
        switch (page) {
            case LIBRARY -> {
                for (MusicPreset preset : store.entries()) {
                    var title = Component.literal(preset.name() + "  ·  " + MusicText.title(preset.source()).getString());
                    String haystack = title.getString() + ' ' + MusicChoreography.title(preset.actionId()).getString();
                    shown.add(new Row(title, haystack, preset.source(), () -> edit(new Draft(preset))));
                }
            }
            case TRACK -> {
                var choices = new LinkedHashMap<String, TrackSource>();
                tracks.forEach(track -> addTrack(choices, track));
                if (submitted.equalsIgnoreCase(query.strip())) onlineTracks.forEach(track -> addTrack(choices, track));
                for (TrackSource track : choices.values()) {
                    Component title = MusicText.title(track);
                    String haystack = submitted.equalsIgnoreCase(query.strip()) && onlineTracks.contains(track)
                            ? term : title.getString() + ' ' + track.kind().name() + ' ' + track.value();
                    shown.add(new Row(title, haystack, track, () -> chooseTrack(track)));
                }
            }
            case ACTION -> {
                for (var action : actions) {
                    shown.add(new Row(action.title(), action.search(), null, () -> { draft.actionId = action.id(); open(Page.EDIT); }));
                }
            }
            case EDIT -> { }
        }
        matches = shown.stream().filter(row -> row.search().toLowerCase(Locale.ROOT).contains(term)).toList();
        scroll(0);
    }

    private void chooseTrack(TrackSource track) {
        draft.source = track;
        if (draft.name.isBlank()) draft.name = Draft.defaultName(track);
        open(Page.EDIT);
    }

    private int pageSize() { return Math.max(1, rows.size()); }

    private void scroll(int delta) {
        offset = Math.clamp(offset + delta, 0, Math.max(0, matches.size() - pageSize()));
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            Row match = offset + i < matches.size() ? matches.get(offset + i) : null;
            row.visible = row.active = match != null;
            row.setMessage(match == null ? Component.empty() : match.title());
            row.setTrackArtwork(match == null ? null : match.track());
        }
        up.active = offset > 0;
        down.active = offset + pageSize() < matches.size();
    }

    @Override protected boolean scrollWindow(double x, double y, double horizontal, double vertical) {
        if (page != Page.EDIT && vertical != 0 && x >= left && x < left + span && y >= listY && y < bottom - 54) {
            scroll(vertical > 0 ? -1 : 1);
            return true;
        }
        return super.scrollWindow(x, y, horizontal, vertical);
    }

    private void edit(Draft selected) {
        draft = selected;
        original = draft.state();
        open(Page.EDIT);
    }

    private void open(Page target) {
        cancelPickerSearch();
        if (page == Page.LIBRARY) {
            libraryOffset = offset;
            libraryQuery = query;
        }
        page = target;
        query = target == Page.LIBRARY ? libraryQuery : "";
        offset = target == Page.LIBRARY ? libraryOffset : 0;
        rebuildWidgets();
    }

    private void cancelPickerSearch() {
        if (!onlinePending) return;
        cancelRequest();
        onlinePending = false;
        report(Component.empty(), false);
    }

    private void save() {
        MusicPreset preset = preset();
        if (preset == null) return;
        try {
            store.put(preset);
            draft.saved = true;
            open(Page.LIBRARY);
            report(label("saved"), false);
        } catch (IOException e) {
            report(MusicText.failure(e, label("save_failed")), true);
        }
    }

    private void delete() {
        try {
            store.delete(draft.id);
            open(Page.LIBRARY);
            report(label("deleted"), false);
        } catch (IOException e) {
            report(label("save_failed"), true);
        }
    }

    private MusicPreset preset() {
        if (draft.name.isBlank() || draft.source == null || draft.actionId == null) {
            report(label("required"), true);
            return null;
        }
        try {
            int start = parseUnits(draft.start, 1000);
            int length = draft.length.isBlank() ? 0 : parseUnits(draft.length, 1000);
            int delay = parseUnits(draft.offset, 20);
            return new MusicPreset(draft.id, draft.name, draft.source, draft.actionId, start, length, delay);
        } catch (IllegalArgumentException | ArithmeticException e) {
            report(label("invalid_timing"), true);
            return null;
        }
    }

    static int parseUnits(String seconds, int unitsPerSecond) {
        String text = seconds.strip().replace(',', '.');
        if (!text.matches("[+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)")) throw new NumberFormatException();
        return new BigDecimal(text).multiply(BigDecimal.valueOf(unitsPerSecond)).intValueExact();
    }

    private void play() {
        if (music.preparingPreset(draft.id)) {
            music.cancelLoading(minecraft, this::report);
        } else if (!music.busy()) {
            MusicPreset preset = preset();
            if (preset != null) music.startPreset(minecraft, preset, this::report);
        }
        tickWindow();
    }

    private void report(Component message, boolean failed) {
        status = message;
        error = failed;
    }

    @Override protected void tickWindow() {
        if (play != null) {
            showsCancel = music.preparingPreset(draft.id);
            play.active = showsCancel || !music.busy();
            play.setMessage(showsCancel ? tr("emotecraft_music.studio.cancel") : label("play"));
        }
        if (onlineSearch != null) onlineSearch.active = !query.isBlank() && !loading();
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (page == Page.EDIT) {
            if (event.hasControlDownWithQuirk() && event.key() == InputConstants.KEY_S) {
                if (storageAvailable) save();
                return true;
            }
        } else {
            int target = StudioNavigation.target(event.key(), offset, rows.size(),
                    Math.max(0, matches.size() - pageSize()), getFocused() instanceof EditBox);
            if (target >= 0) { scroll(target - offset); return true; }
        }
        return super.handleKey(event);
    }

    @Override public void onClose() {
        switch (page) {
            case TRACK, ACTION -> open(Page.EDIT);
            case EDIT -> {
                if (draft.state().equals(original)) leaveEditor();
                else confirmAction(label("discard_title"), label("discard_detail"), label("discard"), this::leaveEditor);
            }
            case LIBRARY -> super.onClose();
        }
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, label(switch (page) {
            case LIBRARY -> "title";
            case EDIT -> draft.saved ? "edit_title" : "new_title";
            case TRACK -> "track_title";
            case ACTION -> "action_title";
        }), left, top + 17, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        for (Field field : fields) StudioSkin.control(g, field.x(), field.y(), field.width(), CONTROL, true, false);
        if (page == Page.EDIT) {
            int column = (span - 12) / 3;
            int y = timingLabelY;
            text(g, label("start"), left, y, column, StudioPalette.SECONDARY);
            text(g, label("length"), left + column + 6, y, column, StudioPalette.SECONDARY);
            text(g, label("offset"), left + (column + 6) * 2, y, column, StudioPalette.SECONDARY);
            if (bottom - top >= 182) text(g, label("timing_hint"), left, top + 123, span, StudioPalette.SECONDARY);
        } else if (matches.isEmpty()) {
            text(g, label(query.isBlank() && page == Page.LIBRARY ? "empty" : "no_match"), left, listY + 4,
                    span, StudioPalette.SECONDARY);
        }
        text(g, status, left, bottom - 49, span, error ? StudioPalette.ERROR : StudioPalette.SECONDARY);
    }

    private static Component label(String key) { return tr(PREFIX + key); }

    private void leaveEditor() {
        draft = null;
        original = null;
        report(Component.empty(), false);
        open(Page.LIBRARY);
    }

    private record DraftState(String name, String start, String length, String offset, TrackSource source, UUID action) {}

    private static final class Draft {
        DraftState state() { return new DraftState(name, start, length, offset, source, actionId); }

        final UUID id;
        boolean saved;
        String name, start, length, offset;
        TrackSource source;
        UUID actionId;

        Draft(TrackSource source) {
            id = UUID.randomUUID();
            this.source = source;
            name = defaultName(source);
            start = offset = "0";
            length = "";
        }

        Draft(MusicPreset preset) {
            id = preset.id();
            saved = true;
            name = preset.name();
            source = preset.source();
            actionId = preset.actionId();
            start = seconds(preset.startMillis(), 1000);
            length = preset.lengthMillis() == 0 ? "" : seconds(preset.lengthMillis(), 1000);
            offset = seconds(preset.actionOffsetTicks(), 20);
        }

        private static String defaultName(TrackSource source) {
            String title = source == null ? "" : MusicText.title(source).getString();
            int end = Math.min(title.length(), MusicPreset.MAX_NAME);
            if (end < title.length() && Character.isHighSurrogate(title.charAt(end - 1))) end--;
            return title.substring(0, end);
        }

        private static String seconds(int units, int perSecond) {
            return BigDecimal.valueOf(units).divide(BigDecimal.valueOf(perSecond)).stripTrailingZeros().toPlainString();
        }
    }
}
