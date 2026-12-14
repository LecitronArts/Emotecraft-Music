package dev.emotecraftmusic;

import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

final class FileTransferScreen extends StudioListPanel {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());
    private static final int ROW_HEIGHT = 38;
    private static final int ACTIVITY_ROW_HEIGHT = 46;
    private static final int CONTROL_HEIGHT = 18;
    private static final int COLUMN_GAP = 10;
    private enum Page { SEND, ACTIVITY, HISTORY }

    private Page page = Page.SEND;
    private Path selected;
    private long selectedSize = -1;
    private Component fileProblem;
    private Component message;
    private boolean messageError;
    private boolean picking;
    private int refreshTicks;
    private int historyOffset;
    private int activityOffset;
    private boolean detailOpen;
    private TransferHistory.Entry selectedEntry;
    private List<TransferHistory.Entry> entries = List.of();
    private List<OpusFileTransfer.Status> statuses = List.of();
    private static final Identifier PREVIEW = Identifier.fromNamespaceAndPath("emotecraft_music", "file_preview");
    private String preview = "";
    private FilePreview.Result previewResult;
    private boolean previewReload;
    private boolean previewTextured;
    private int previewImageWidth, previewImageHeight;
    private int previewScroll;
    private String previewWrappedValue;
    private int previewWrappedWidth;
    private List<String> previewLines = List.of();
    private Component previewNotice;
    private String wrappedValue;
    private int wrappedWidth;
    private int wrappedLineCount;
    private List<String> wrappedLines = List.of();
    private boolean entryAvailable;
    private Button choose, send, stop, previous, next, clearHistory, reuse, open;
    private StudioActionButton sendTab, activityTab, historyTab;

    FileTransferScreen(Screen parent, MusicMod music) {
        super(parent, music, label("title"));
    }

    static Component label(String key, Object... args) {
        return MusicText.tr("emotecraft_music.file." + key, args);
    }

    private int contentTop() { return top + 60; }
    private int contentBottom() { return bottom - 46; }
    private int contentHeight() { return contentBottom() - contentTop(); }
    private boolean wide() { return span >= 480; }
    private int composerWidth() { return wide() ? (span - COLUMN_GAP) * 43 / 100 : span; }
    private int historyWidth() { return wide() ? (span - COLUMN_GAP) / 2 : span; }
    private int historyCapacity() { return Math.max(1, (contentHeight() - 46) / ROW_HEIGHT); }
    private int activityCapacity() { return Math.max(1, (contentHeight() - 46) / ACTIVITY_ROW_HEIGHT); }

    @Override protected void init() {
        super.init();
        span = Math.min(560, width - 40);
        left = (width - span) / 2;
        int panelHeight = Math.min(330, height - 12);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        choose = send = stop = previous = next = clearHistory = reuse = open = null;
        entries = TransferHistory.entries();
        statuses = OpusFileTransfer.statuses();
        historyOffset = Math.min(historyOffset / historyCapacity() * historyCapacity(),
                lastOffset(entries.size(), historyCapacity()));
        activityOffset = Math.min(activityOffset / activityCapacity() * activityCapacity(),
                lastOffset(statuses.size(), activityCapacity()));
        refreshSelectedFile();
        if (previewReload && selectedEntry != null) refreshPreview();

        int tabWidth = Math.min(96, (span - 8) / 3);
        sendTab = tab("transfer_tab", left, tabWidth, Page.SEND);
        activityTab = tab("activity_tab", left + tabWidth + 4, tabWidth, Page.ACTIVITY);
        historyTab = tab("history_tab", left + (tabWidth + 4) * 2, tabWidth, Page.HISTORY);
        button(MusicText.tr("emotecraft_music.studio.back"), left, bottom - 27, 64, this::onClose);
        if (page == Page.SEND) buildComposer();
        if (page == Page.ACTIVITY) buildPager(false, left, span);
        if (page == Page.HISTORY) buildHistory();
        tickWindow();
    }

    @Override Button button(Component label, int x, int y, int w, Runnable action) {
        return addRenderableWidget(new StudioActionButton(x, y, w, CONTROL_HEIGHT, label, false,
                null, ignored -> action.run()));
    }

    private StudioActionButton tab(String key, int x, int w, Page target) {
        return addRenderableWidget(new StudioActionButton(x, top + 34, w, CONTROL_HEIGHT, label(key), false, null,
                ignored -> changePage(target)));
    }

    private void changePage(Page target) {
        if (page == target) return;
        page = target;
        rebuildWidgets();
    }

    private void buildComposer() {
        int w = composerWidth();
        int buttonWidth = (w - 24) / 2;
        int y = contentBottom() - 28;
        choose = button(label(selected == null ? "choose" : "replace"), left + 10, y,
                buttonWidth, this::chooseFile);
        send = addRenderableWidget(new StudioActionButton(left + 14 + buttonWidth, y,
                buttonWidth, CONTROL_HEIGHT, label("send"), true, null, ignored -> sendFile()));
        tooltip(choose, label("select_hint"));
        tooltip(send, label("send_hint"));
        if (wide()) {
            int activityX = left + w + COLUMN_GAP;
            button(label("all_activity"), activityX, contentBottom() - CONTROL_HEIGHT, span - w - COLUMN_GAP,
                    () -> changePage(Page.ACTIVITY));
        }
        stop = button(label("stop"), left + span - 104, bottom - 27, 104, this::stopSending);
    }

    private void buildHistory() {
        clearHistory = button(label("clear_history"), left + span - 104, bottom - 27, 104,
                () -> confirmAction(label("clear_history"), label("clear_confirm"),
                        label("clear_history"), this::clearHistory));
        if (detailOpen && !wide()) {
            button(label("back_to_list"), left + 72, bottom - 27, 96, () -> {
                detailOpen = false;
                rebuildWidgets();
            });
        } else {
            int capacity = historyCapacity();
            for (int i = 0; i < capacity && historyOffset + i < entries.size(); i++) {
                var entry = entries.get(historyOffset + i);
                addRenderableWidget(new HistoryRow(left, contentTop() + 22 + i * ROW_HEIGHT,
                        historyWidth(), entry));
            }
            buildPager(true, left, historyWidth());
        }
        if (selectedEntry != null && (wide() || detailOpen)) {
            int x = wide() ? left + historyWidth() + COLUMN_GAP : left;
            int w = wide() ? span - historyWidth() - COLUMN_GAP : span;
            int actionX = x + 10;
            int actionWidth = w - 20;
            if (selectedEntry.direction() == TransferHistory.Entry.Direction.RECEIVED) {
                actionWidth = (w - 24) / 2;
                open = button(label("open_file"), actionX, contentBottom() - 28, actionWidth,
                        this::openReceivedFile);
                actionX += actionWidth + 4;
            }
            if (contentHeight() >= 154 && previewResult != null && previewResult.note().equals("preview_runtime")) {
                button(label("preview_setup"), x + 10, contentTop() + 108, w - 20,
                        () -> music.openRuntimeSetup(minecraft, this));
            }
            reuse = button(label("use_file"), actionX, contentBottom() - 28, actionWidth,
                    () -> selectFile(selectedEntry.path()));
        }
    }

    private void buildPager(boolean history, int x, int w) {
        previous = button(Component.literal("<"), x, contentBottom() - CONTROL_HEIGHT, 28,
                () -> turnPage(history, -1));
        next = button(Component.literal(">"), x + w - 28, contentBottom() - CONTROL_HEIGHT, 28,
                () -> turnPage(history, 1));
        tooltip(previous, label("previous_page"));
        tooltip(next, label("next_page"));
        if (!history) stop = button(label("stop"), left + span - 104, bottom - 27, 104, this::stopSending);
    }

    private static int lastOffset(int size, int capacity) {
        return size == 0 ? 0 : (size - 1) / capacity * capacity;
    }

    private void turnPage(boolean history, int direction) {
        int capacity = history ? historyCapacity() : activityCapacity();
        int size = history ? entries.size() : statuses.size();
        int offset = history ? historyOffset : activityOffset;
        int target = Math.clamp(offset + direction * capacity, 0, lastOffset(size, capacity));
        if (target == offset) return;
        if (history) historyOffset = target;
        else activityOffset = target;
        rebuildWidgets();
    }

    private void clearHistory() {
        resetPreview();
        previewReload = false;
        TransferHistory.clear();
        entries = List.of();
        selectedEntry = null;
        detailOpen = false;
        historyOffset = 0;
        rebuildWidgets();
    }

    private void chooseFile() {
        if (picking || OpusFileTransfer.busy()) return;
        picking = true;
        tickWindow();
        var client = minecraft;
        LocalFilePicker.choose(new LocalFilePicker.Labels(label("choose").getString(),
                label("all").getString(), label("all").getString()), "*", (file, failed) -> client.execute(() -> {
            picking = false;
            if (file != null) selectFile(file.toPath());
            if (failed) feedback(label("picker_failed"), true);
            tickWindow();
        }));
    }

    private void selectFile(Path path) {
        selected = path.toAbsolutePath().normalize();
        message = null;
        page = Page.SEND;
        refreshSelectedFile();
        rebuildWidgets();
    }

    private void refreshSelectedFile() {
        fileProblem = null;
        selectedSize = -1;
        if (selected == null) return;
        try {
            if (!Files.isRegularFile(selected) || !Files.isReadable(selected)) {
                fileProblem = label("file_unavailable");
                return;
            }
            selectedSize = Files.size(selected);
            if (selectedSize > OpusFileTransfer.MAX_FILE_BYTES) fileProblem = label("too_large");
        } catch (IOException | SecurityException e) {
            fileProblem = label("file_unavailable");
        }
    }

    private void sendFile() {
        refreshSelectedFile();
        if (selected == null || fileProblem != null || picking || OpusFileTransfer.busy()) return;
        try {
            OpusFileTransfer.start(minecraft, selected, music.sstvTracks());
            message = null;
        } catch (Exception e) {
            feedback(label("failed", e.getMessage()), true);
        }
        tickWindow();
    }

    private void openReceivedFile() {
        if (selectedEntry == null || selectedEntry.direction() != TransferHistory.Entry.Direction.RECEIVED) return;
        if (!entryReadable()) {
            refreshPreview();
            feedback(label("file_unavailable"), true);
            tickWindow();
            return;
        }
        try {
            Blaze3D.openPath(selectedEntry.path().toAbsolutePath());
            message = null;
        } catch (RuntimeException e) {
            feedback(label("open_failed"), true);
        }
    }

    private void stopSending() {
        if (OpusFileTransfer.cancel()) feedback(label("interrupted"), false);
        tickWindow();
    }

    private void feedback(Component value, boolean error) {
        message = value;
        messageError = error;
    }

    @Override public void onFilesDrop(List<Path> paths) {
        if (picking || OpusFileTransfer.busy()) return;
        if (paths.size() != 1) {
            feedback(label("single_file"), true);
            return;
        }
        selectFile(paths.getFirst());
    }

    @Override protected void tickWindow() {
        statuses = OpusFileTransfer.statuses();
        activityOffset = Math.min(activityOffset / activityCapacity() * activityCapacity(),
                lastOffset(statuses.size(), activityCapacity()));
        if (++refreshTicks >= 20) {
            refreshTicks = 0;
            refreshSelectedFile();
            if (selectedEntry != null && entryAvailable != entryReadable()) refreshPreview();
            var current = TransferHistory.entries();
            if (!current.equals(entries)) {
                entries = current;
                if (page == Page.HISTORY) {
                    rebuildWidgets();
                    return;
                }
            }
        }
        boolean busy = OpusFileTransfer.busy();
        if (choose != null) {
            choose.active = !picking && !busy;
            choose.setMessage(label(picking ? "picking" : selected == null ? "choose" : "replace"));
        }
        if (send != null) send.active = !picking && !busy && selected != null && fileProblem == null;
        if (stop != null) stop.active = busy;
        if (clearHistory != null) clearHistory.active = !entries.isEmpty();
        if (reuse != null) reuse.active = entryAvailable && !picking && !busy;
        if (open != null) open.active = entryAvailable;
        if (previous != null) {
            int offset = page == Page.HISTORY ? historyOffset : activityOffset;
            int capacity = page == Page.HISTORY ? historyCapacity() : activityCapacity();
            int count = page == Page.HISTORY ? entries.size() : statuses.size();
            previous.active = offset > 0;
            next.active = offset + capacity < count;
        }
        sendTab.setChoiceSelected(page == Page.SEND);
        activityTab.setChoiceSelected(page == Page.ACTIVITY);
        historyTab.setChoiceSelected(page == Page.HISTORY);
    }

    @Override protected boolean scrollWindow(double x, double y, double horizontal, double vertical) {
        if (page == Page.HISTORY && selectedEntry != null && (wide() || detailOpen) && !preview.isEmpty()) {
            int detailX = wide() ? left + historyWidth() + COLUMN_GAP : left;
            int detailWidth = wide() ? span - historyWidth() - COLUMN_GAP : span;
            if (vertical != 0 && x >= detailX && x < detailX + detailWidth
                    && y >= contentTop() + 78 && y < contentBottom() - 36) {
                wrapPreview(detailWidth - 28);
                previewScroll = Math.clamp(previewScroll + (vertical > 0 ? -3 : 3), 0,
                        Math.max(0, previewLines.size() - previewVisibleLines()));
                return true;
            }
        }
        boolean list = page == Page.ACTIVITY || page == Page.HISTORY && (wide() || !detailOpen);
        int listWidth = page == Page.HISTORY ? historyWidth() : span;
        if (list && vertical != 0 && x >= left && x < left + listWidth
                && y >= contentTop() && y < contentBottom()) {
            turnPage(page == Page.HISTORY, vertical > 0 ? -1 : 1);
            return true;
        }
        return super.scrollWindow(x, y, horizontal, vertical);
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 18, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        if (span >= 440) rightText(g, label("limit"), left + span, top + 18, StudioPalette.TERTIARY);
        switch (page) {
            case SEND -> {
                extractComposer(g, mx, my);
                if (wide()) extractActivity(g, left + composerWidth() + COLUMN_GAP, span - composerWidth() - COLUMN_GAP, true);
            }
            case ACTIVITY -> extractActivity(g, left, span, false);
            case HISTORY -> extractHistory(g, mx, my);
        }
        Component notice = message;
        if (notice == null && page == Page.SEND) notice = fileProblem != null ? fileProblem : label("transport_hint");
        if (notice != null) {
            text(g, notice, left, bottom - 39, span,
                    message != null && messageError || message == null && fileProblem != null
                            ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            offerTooltip(notice, left, bottom - 45, span, 12, mx, my);
        }
    }

    private void extractComposer(GuiGraphicsExtractor g, int mx, int my) {
        int x = left, y = contentTop(), w = composerWidth(), h = contentHeight();
        StudioSkin.draw(g, "pane", x, y, w, h);
        int tileHeight = h - 40;
        StudioSkin.draw(g, "row", x + 10, y + 10, w - 20, tileHeight);
        fileIcon(g, x + 20, y + 18, selected == null ? StudioPalette.TERTIARY : StudioPalette.ACCENT);
        Component name = selected == null ? label("drop_title") : Component.literal(fileName(selected));
        text(g, name, x + 46, y + 24, w - 66, StudioPalette.LABEL, StudioNanoVG.BODY);
        Component meta = selected == null ? label("limit") : fileProblem != null ? fileProblem
                : label("file_size", formatSize(selectedSize));
        text(g, meta, x + 46, y + 38, w - 66,
                fileProblem == null ? StudioPalette.SECONDARY : StudioPalette.ERROR, StudioNanoVG.SMALL);
        offerTooltip(selected == null ? label("select_hint") : Component.literal(selected.toString()),
                x + 10, y + 10, w - 20, tileHeight, mx, my);
        if (tileHeight >= 90) {
            Component detail = selected == null ? label("drop_detail") : fileProblem != null ? fileProblem : label("ready");
            text(g, detail, x + 20, y + 64, w - 40,
                    fileProblem == null ? StudioPalette.SECONDARY : StudioPalette.ERROR, StudioNanoVG.BODY);
            text(g, label("send_hint"), x + 20, y + 80, w - 40, StudioPalette.TERTIARY, StudioNanoVG.SMALL);
        }
        if (tileHeight >= 126 && selected != null) {
            drawWrapped(g, selected.toString(), x + 20, y + 104, w - 40, y + tileHeight - 8,
                    StudioPalette.TERTIARY);
        }
    }

    private void extractActivity(GuiGraphicsExtractor g, int x, int w, boolean summary) {
        int y = contentTop();
        text(g, label("transfer_status"), x, y + 10, w - 70, StudioPalette.LABEL, StudioNanoVG.SECTION);
        rightText(g, label("task_count", statuses.size()), x + w, y + 10, StudioPalette.TERTIARY);
        int capacity = summary ? Math.max(1, (contentHeight() - 46) / ACTIVITY_ROW_HEIGHT) : activityCapacity();
        int offset = summary ? 0 : activityOffset;
        if (statuses.isEmpty()) {
            emptyState(g, x, y + 24, w, contentHeight() - 48, "queue", "activity_empty", "activity_hint");
        } else {
            for (int i = 0; i < capacity && offset + i < statuses.size(); i++) {
                extractStatus(g, statuses.get(offset + i), x, y + 22 + i * ACTIVITY_ROW_HEIGHT, w);
            }
        }
        if (!summary) extractPager(g, x, w, activityOffset, activityCapacity(), statuses.size());
    }

    private void extractStatus(GuiGraphicsExtractor g, OpusFileTransfer.Status row, int x, int y, int w) {
        boolean failed = row.phase().equals("failed") || row.phase().equals("interrupted");
        int color = failed ? StudioPalette.ERROR : StudioPalette.ACCENT;
        StudioSkin.draw(g, "row", x, y, w, ACTIVITY_ROW_HEIGHT - 4);
        String phase = switch (row.phase()) {
            case "received" -> "complete";
            case "failed" -> "failure_status";
            default -> row.phase();
        };
        text(g, Component.literal(row.name()), x + 10, y + 12, w - 95, StudioPalette.LABEL, StudioNanoVG.BODY);
        rightText(g, label(phase), x + w - 10, y + 12, color);
        int trackWidth = w - 20;
        fill(g, x + 10, y + 22, trackWidth, 2, StudioPalette.SEPARATOR);
        int progress = Math.round(trackWidth * row.progress());
        if (progress > 0) fill(g, x + 10, y + 22, progress, 2, color);
        boolean percentage = row.phase().equals("preparing") || row.phase().equals("restoring");
        text(g, percentage ? label("processing") : label("chunks", row.chunks(), row.total()),
                x + 10, y + 33, w - 65, StudioPalette.TERTIARY, StudioNanoVG.SMALL);
        rightText(g, Component.literal(Math.round(row.progress() * 100) + "%"), x + w - 10, y + 33,
                StudioPalette.SECONDARY);
    }

    private void extractHistory(GuiGraphicsExtractor g, int mx, int my) {
        if (wide() || !detailOpen) {
            text(g, label("history_recent"), left, contentTop() + 10, historyWidth() - 60,
                    StudioPalette.LABEL, StudioNanoVG.SECTION);
            rightText(g, label("task_count", entries.size()), left + historyWidth(), contentTop() + 10,
                    StudioPalette.TERTIARY);
            if (entries.isEmpty()) emptyState(g, left, contentTop() + 24, historyWidth(),
                    contentHeight() - 48, "history", "history_empty", "history_hint");
            extractPager(g, left, historyWidth(), historyOffset, historyCapacity(), entries.size());
        }
        if (wide() || detailOpen) {
            int x = wide() ? left + historyWidth() + COLUMN_GAP : left;
            int w = wide() ? span - historyWidth() - COLUMN_GAP : span;
            extractDetail(g, x, w, mx, my);
        }
    }

    private void selectEntry(TransferHistory.Entry entry) {
        selectedEntry = entry;
        detailOpen = true;
        refreshPreview();
        rebuildWidgets();
    }

    private boolean entryReadable() {
        if (selectedEntry == null) return false;
        try {
            return Files.isRegularFile(selectedEntry.path()) && Files.isReadable(selectedEntry.path());
        } catch (SecurityException e) {
            return false;
        }
    }

    private void resetPreview() {
        cancelRequest();
        if (previewTextured) minecraft.getTextureManager().release(PREVIEW);
        previewTextured = false;
        previewResult = null;
        preview = "";
        previewNotice = null;
        previewWrappedValue = null;
        previewLines = List.of();
        previewScroll = 0;
    }

    @Override public void removed() {
        super.removed();
        resetPreview();
        previewReload = selectedEntry != null;
    }

    private void refreshPreview() {
        resetPreview();
        previewReload = false;
        entryAvailable = entryReadable();
        if (!entryAvailable) {
            previewNotice = label("history_missing");
            return;
        }
        Path path = selectedEntry.path();
        previewNotice = label("preview_loading");
        load(() -> FilePreview.read(path, music.sstvFfmpeg()::executable), result -> {
            previewResult = result;
            preview = result.text();
            previewNotice = label(result.note(), result.arguments().toArray());
            if (result.image() != null) uploadPreview(result.image());
        }, failure -> previewNotice = label("history_unreadable"));
    }

    private void uploadPreview(java.awt.image.BufferedImage source) {
        var image = new NativeImage(source.getWidth(), source.getHeight(), false);
        DynamicTexture texture = null;
        try {
            for (int y = 0; y < source.getHeight(); y++) {
                for (int x = 0; x < source.getWidth(); x++) image.setPixel(x, y, source.getRGB(x, y));
            }
            texture = new DynamicTexture(() -> "Emotecraft Music file preview", image);
            minecraft.getTextureManager().register(PREVIEW, texture);
            previewImageWidth = source.getWidth();
            previewImageHeight = source.getHeight();
            previewTextured = true;
        } catch (RuntimeException e) {
            if (texture == null) image.close();
            else texture.close();
            previewNotice = label("history_unreadable");
        }
    }

    private int previewVisibleLines() {
        return Math.max(0, Math.floorDiv(contentBottom() - 44 - (contentTop() + 86), 12) + 1);
    }

    private void wrapPreview(int width) {
        if (!preview.equals(previewWrappedValue) || width != previewWrappedWidth) {
            previewLines = StudioNanoVG.get().wrap(StudioTypography.separateScripts(preview),
                    Math.max(1, width), StudioNanoVG.SMALL, 1024);
            previewWrappedValue = preview;
            previewWrappedWidth = width;
        }
        previewScroll = Math.clamp(previewScroll, 0, Math.max(0, previewLines.size() - previewVisibleLines()));
    }

    private void extractDetail(GuiGraphicsExtractor g, int x, int w, int mx, int my) {
        int y = contentTop(), h = contentHeight();
        StudioSkin.draw(g, "pane", x, y, w, h);
        if (selectedEntry == null) {
            emptyState(g, x + 12, y + 12, w - 24, h - 24, "local", "history_select", "detail_hint");
            return;
        }
        var entry = selectedEntry;
        fileIcon(g, x + 10, y + 10, StudioPalette.ACCENT);
        text(g, Component.literal(entry.name()), x + 36, y + 16, w - 46, StudioPalette.LABEL, StudioNanoVG.BODY);
        Component direction = label(entry.direction() == TransferHistory.Entry.Direction.SENT
                ? "history_sent" : "history_received");
        text(g, entryAvailable ? direction : label("history_missing"), x + 36, y + 30, w - 46,
                entryAvailable ? StudioPalette.ACCENT : StudioPalette.ERROR, StudioNanoVG.SMALL);
        text(g, label("history_meta", formatSize(entry.size()), DATE.format(Instant.ofEpochMilli(entry.timestamp()))),
                x + 10, y + 46, w - 20, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        offerTooltip(Component.literal(entry.name() + "\n" + entry.path()), x, y, w, 56, mx, my);
        if (h < 126) return;
        fill(g, x + 10, y + 60, w - 20, 1, StudioPalette.SEPARATOR);
        if (previewNotice != null) {
            text(g, previewNotice, x + 10, y + 72, w - 20, StudioPalette.TERTIARY, StudioNanoVG.SMALL);
            offerTooltip(previewNotice, x + 10, y + 62, w - 20, 18, mx, my);
        }
        int imageHeight = contentBottom() - 38 - (y + 82);
        if (previewTextured && imageHeight > 0) {
            float scale = Math.min((float) (w - 20) / previewImageWidth, (float) imageHeight / previewImageHeight);
            int imageWidth = Math.max(1, (int) (previewImageWidth * scale));
            int fittedHeight = Math.max(1, (int) (previewImageHeight * scale));
            StudioSkin.image(g, PREVIEW, x + (w - imageWidth) / 2, y + 82 + (imageHeight - fittedHeight) / 2,
                    imageWidth, fittedHeight, FilterMode.LINEAR);
        } else if (!preview.isEmpty()) {
            wrapPreview(w - 28);
            int visible = previewVisibleLines();
            for (int i = 0; i < visible && previewScroll + i < previewLines.size(); i++) {
                StudioNanoVG.get().draw(g, previewLines.get(previewScroll + i), x + 10, y + 86 + i * 12,
                        StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            }
            boolean truncated = previewResult != null && previewResult.truncated() || previewLines.size() == 1024;
            if (previewLines.size() > visible || truncated) {
                Component position = label(truncated ? "preview_truncated" : "preview_scroll",
                        Math.min(previewScroll + visible, previewLines.size()), previewLines.size());
                text(g, position, x + 10, contentBottom() - 34, w - 20,
                        StudioPalette.TERTIARY, StudioNanoVG.SMALL);
            }
        }
    }

    private void extractPager(GuiGraphicsExtractor g, int x, int w, int offset, int capacity, int count) {
        Component position = label("page_position", count == 0 ? 0 : offset / capacity + 1,
                count == 0 ? 0 : (count + capacity - 1) / capacity);
        centered(g, position, x + 34, contentBottom() - CONTROL_HEIGHT / 2, w - 68, StudioPalette.TERTIARY);
    }

    private void emptyState(GuiGraphicsExtractor g, int x, int y, int w, int h,
                            String icon, String title, String detail) {
        int center = y + h / 2;
        if (h >= 105) StudioSkin.draw(g, icon, x + (w - 24) / 2, center - 40, 24, 24, .65f);
        centered(g, label(title), x + 8, center - 3, w - 16, StudioPalette.SECONDARY);
        if (h >= 55) centered(g, label(detail), x + 8, center + 16, w - 16, StudioPalette.TERTIARY);
    }

    private void drawWrapped(GuiGraphicsExtractor g, String value, int x, int y, int w, int end, int color) {
        var type = StudioNanoVG.get();
        int maxLines = Math.max(0, Math.floorDiv(end - y - 5, 14) + 1);
        if (!value.equals(wrappedValue) || w != wrappedWidth || maxLines != wrappedLineCount) {
            wrappedLines = maxLines == 0 ? List.of()
                    : type.wrap(StudioTypography.separateScripts(value), w, StudioNanoVG.SMALL, maxLines);
            wrappedValue = value;
            wrappedWidth = w;
            wrappedLineCount = maxLines;
        }
        for (String line : wrappedLines) {
            type.draw(g, line, x, y, color, StudioNanoVG.SMALL);
            y += 14;
        }
    }

    private void centered(GuiGraphicsExtractor g, Component label, int x, int y, int w, int color) {
        var type = StudioNanoVG.get();
        String value = type.fit(StudioTypography.separateScripts(label.getString()), w, StudioNanoVG.SMALL);
        type.draw(g, value, x + (w - type.width(value, StudioNanoVG.SMALL)) / 2f, y, color, StudioNanoVG.SMALL);
    }

    private void rightText(GuiGraphicsExtractor g, Component label, int right, int y, int color) {
        var type = StudioNanoVG.get();
        String value = StudioTypography.separateScripts(label.getString());
        type.draw(g, value, right - type.width(value, StudioNanoVG.SMALL), y, color, StudioNanoVG.SMALL);
    }

    private static void fill(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + h, StudioSkin.modulate(color));
    }

    private static void fileIcon(GuiGraphicsExtractor g, int x, int y, int color) {
        fill(g, x, y, 16, 22, color);
        fill(g, x + 10, y, 6, 6, 0xffeee8eb);
        fill(g, x + 4, y + 10, 8, 1, StudioPalette.ON_ACCENT);
        fill(g, x + 4, y + 14, 6, 1, StudioPalette.ON_ACCENT);
    }

    private final class HistoryRow extends Button {
        private final TransferHistory.Entry entry;
        private final StudioMotion.Control motion = new StudioMotion.Control();

        HistoryRow(int x, int y, int w, TransferHistory.Entry entry) {
            super(x, y, w, ROW_HEIGHT - 4, Component.literal(entry.name()).append(" · ")
                    .append(label(entry.direction() == TransferHistory.Entry.Direction.SENT ? "history_sent" : "history_received"))
                    .append(" · " + formatSize(entry.size())), ignored -> selectEntry(entry), DEFAULT_NARRATION);
            this.entry = entry;
        }

        @Override protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int x = getX(), y = getY(), w = getWidth();
            boolean selected = selectedEntry != null && entry.id().equals(selectedEntry.id());
            StudioSkin.draw(g, selected ? "emphasis" : "row", x, y, w, getHeight());
            motion.overlay(g, x, y, w, getHeight(), isHovered(), isFocused());
            if (selected) fill(g, x + 2, y + 9, 2, getHeight() - 18, StudioPalette.ACCENT);
            fileIcon(g, x + 10, y + 6, selected ? StudioPalette.ACCENT : StudioPalette.TERTIARY);
            text(g, Component.literal(entry.name()), x + 34, y + 10, w - 44, StudioPalette.LABEL, StudioNanoVG.BODY);
            Component meta = label("history_row", label(entry.direction() == TransferHistory.Entry.Direction.SENT
                    ? "history_sent" : "history_received").getString(), formatSize(entry.size()),
                    DATE.format(Instant.ofEpochMilli(entry.timestamp())));
            text(g, meta, x + 34, y + 24, w - 44, StudioPalette.TERTIARY, StudioNanoVG.SMALL);
            offerTooltip(Component.literal(entry.name() + "\n" + entry.path()), x, y, w, getHeight(), mx, my);
        }
    }

    private static String fileName(Path path) {
        return path.getFileName() == null ? path.toString() : path.getFileName().toString();
    }

    private static String formatSize(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KiB", size / 1024d);
        return String.format(Locale.ROOT, "%.1f MiB", size / (1024d * 1024d));
    }
}
