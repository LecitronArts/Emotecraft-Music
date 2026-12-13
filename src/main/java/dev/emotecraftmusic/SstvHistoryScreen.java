package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import static dev.emotecraftmusic.SstvPanel.label;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;
import static dev.emotecraftmusic.StudioLayout.GAP;

/** Newest-first list of remote receptions and saved PNG exports. */
final class SstvHistoryScreen extends StudioListPanel {
    private static final int ROW_STRIDE = CONTROL_HEIGHT + 3;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private final SstvHistory history = SstvHistory.CLIENT;
    private final SstvImage image = new SstvImage("sstv_history");
    private final List<StudioActionButton> rows = new ArrayList<>();
    private List<SstvHistory.Entry> saved = List.of(), cached = List.of(), entries = List.of();
    private SstvHistory.Entry selected;
    private Component status;
    private boolean failed, scanning, deleting;
    private long scannedRevision = -1;
    private long retryScanAfter;
    private int offset, listY, listWidth, previewX, previewWidth;
    private Button previous, next, save, delete;

    SstvHistoryScreen(Screen parent, MusicMod music) {
        super(parent, music, label("history"));
    }

    @Override protected void init() {
        super.init();
        listY = top + 34;
        listWidth = span * 45 / 100;
        previewX = left + listWidth + GAP;
        previewWidth = left + span - previewX;
        int footer = bottom - 29;
        rows.clear();
        for (int y = listY; y + CONTROL_HEIGHT <= bottom - 42; y += ROW_STRIDE) {
            int index = rows.size();
            rows.add(addRenderableWidget(new StudioActionButton(left, y, listWidth, Component.empty(), false,
                    ignored -> select(entries.get(offset + index)))));
        }
        int unit = Math.min(64, span / 5);
        button(MusicText.tr("emotecraft_music.studio.back"), left, footer, unit, this::onClose);
        delete = button(label("history_delete"), left + unit + GAP, footer, unit, this::deleteSelected);
        int right = left + span;
        next = button(Component.literal(">"), right - 22, footer, 22, () -> scroll(pageSize()));
        previous = button(Component.literal("<"), right - 47, footer, 22, () -> scroll(-pageSize()));
        save = button(label("save"), right - 47 - GAP - unit, footer, unit, this::save);
        refreshEntries();
    }

    @Override protected void tickWindow() {
        if (!loading() && !deleting && scannedRevision != history.savedRevision()
                && (retryScanAfter == 0 || System.nanoTime() - retryScanAfter >= 0)) {
            long revision = history.savedRevision();
            scanning = true;
            var directory = SstvHistory.directory();
            load(() -> SstvHistory.saved(directory), result -> {
                scanning = false;
                scannedRevision = revision;
                if (retryScanAfter != 0 && Objects.equals(status, label("history_load_failed"))) setStatus(null, false);
                retryScanAfter = 0;
                saved = result;
                rebuildEntries();
            }, failure -> {
                scanning = false;
                retryScanAfter = System.nanoTime() + 2_000_000_000L;
                setStatus(label("history_load_failed"), true);
            });
        }
        refreshEntries();
    }

    private void refreshEntries() {
        var latest = history.cached();
        if (!cached.equals(latest)) {
            cached = latest;
            rebuildEntries();
        }
        updateControls();
    }

    private void rebuildEntries() {
        var merged = new ArrayList<>(cached);
        merged.addAll(saved);
        merged.sort(Comparator.comparing(SstvHistory.Entry::time).reversed());
        entries = List.copyOf(merged);
        if (selected != null && !entries.contains(selected)) {
            selected = null;
            image.release(minecraft);
        }
    }

    private int pageSize() { return Math.max(1, rows.size()); }

    private void scroll(int delta) {
        offset += delta;
        updateControls();
    }

    @Override protected boolean scrollWindow(double x, double y, double horizontal, double vertical) {
        if (vertical == 0 || x < left || x >= left + listWidth || y < listY || y >= bottom - 42) return false;
        scroll(vertical > 0 ? -1 : 1);
        return true;
    }

    private void updateControls() {
        offset = Math.clamp(offset, 0, Math.max(0, entries.size() - pageSize()));
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var entry = offset + i < entries.size() ? entries.get(offset + i) : null;
            row.visible = entry != null;
            row.active = entry != null && (!scanning || entry.file() == null);
            row.setChoiceSelected(entry != null && entry.equals(selected));
            var title = entry == null ? Component.empty() : entry.file() == null
                    ? label("history_cached_row", entry.reception().sender(), TIME.format(entry.time()))
                    : label("history_saved_row", TIME.format(entry.time()));
            row.setMessage(title);
            tooltip(row, entry == null ? null : entry.file() == null ? title
                    : Component.literal(entry.file().getFileName().toString()));
        }
        previous.active = offset > 0;
        next.active = offset + pageSize() < entries.size();
        delete.active = selected != null && !deleting && (selected.file() != null ? !scanning
                : history.contains(selected.reception().id()) && !history.saving(selected.reception().id()));
        save.active = selected != null && selected.reception() != null && !history.saving(selected.reception().id());
    }

    @Override protected boolean handleKey(KeyEvent event) {
        int target = StudioNavigation.target(event.key(), offset, rows.size(),
                Math.max(0, entries.size() - pageSize()), false);
        if (target >= 0) { scroll(target - offset); return true; }
        if (event.hasControlDownWithQuirk() && event.key() == InputConstants.KEY_S) {
            if (save.active) save();
            return true;
        }
        if (event.key() == InputConstants.KEY_DELETE) {
            deleteSelected();
            return true;
        }
        return super.handleKey(event);
    }

    private void deleteSelected() {
        if (!delete.active) return;
        var entry = selected;
        var client = minecraft;
        var detail = entry.file() == null ? label("history_remove_cached", entry.reception().sender())
                : label("history_remove_file", entry.file().getFileName().toString());
        client.gui.setScreen(new StudioConfirmation(label("history_delete"), detail, label("history_delete"),
                MusicText.tr("gui.cancel"), confirmed -> {
                    client.gui.setScreen(this);
                    if (!entries.contains(entry)) return;
                    if (!confirmed) { select(entry); return; }
                    selected = entry;
                    updateControls();
                    if (delete.active) removeEntry(entry);
                    else select(entry);
                }, () -> {}));
    }

    private void removeEntry(SstvHistory.Entry entry) {
        if (entry.reception() != null) {
            SstvTransfer.deleteCachedReception(entry.reception().id());
            setStatus(null, false);
            refreshEntries();
            return;
        }
        deleting = true;
        updateControls();
        history.deleteSaved(minecraft, entry.file(), success -> {
            deleting = false;
            if (!success) {
                if (Objects.equals(selected, entry)) setStatus(label("history_delete_failed"), true);
            } else {
                saved = saved.stream().filter(row -> !entry.file().equals(row.file())).toList();
                if (Objects.equals(selected, entry)) setStatus(null, false);
                rebuildEntries();
            }
            updateControls();
        });
    }

    private void select(SstvHistory.Entry entry) {
        if (entry.equals(selected) && !failed) return;
        selected = entry;
        image.release(minecraft);
        setStatus(null, false);
        if (entry.reception() != null) {
            var reception = entry.reception();
            image.upload(minecraft, reception.argb(), 0, reception.height(), true, reception.width(), reception.height());
        } else {
            setStatus(label("history_loading"), false);
            load(() -> {
                var png = SstvTransfer.readSaved(entry.file());
                int w = png.getWidth(), h = png.getHeight();
                return new Preview(png.getRGB(0, 0, w, h, null, 0, w), w, h);
            }, preview -> {
                if (!Objects.equals(selected, entry)) return;
                image.upload(minecraft, preview.pixels(), 0, preview.height(), true, preview.width(), preview.height());
                setStatus(null, false);
            }, failure -> {
                if (Objects.equals(selected, entry)) setStatus(label("history_open_failed"), true);
            });
        }
        updateControls();
    }

    private record Preview(int[] pixels, int width, int height) {}

    private void save() {
        if (selected == null || selected.reception() == null) return;
        SstvHistory.Entry entry = selected;
        if (history.save(minecraft, entry.reception(), success -> {
            if (minecraft.gui.screen() != this) return;
            if (entry.equals(selected)) setStatus(label(success ? "saved" : "save_failed"), !success);
            refreshEntries();
        })) {
            setStatus(label("history_saving"), false);
            updateControls();
        }
    }

    private void setStatus(Component status, boolean failed) {
        this.status = status;
        this.failed = failed;
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 19, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        if (entries.isEmpty()) {
            text(g, label(loading() ? "history_loading" : "history_empty"), left, listY + 6,
                    listWidth, StudioPalette.SECONDARY);
        }
        int previewHeight = bottom - 59 - listY;
        SstvPanel.rect(g, previewX, listY, previewWidth, previewHeight, 0xff242934);
        image.draw(g, previewX + GAP, listY + GAP, previewWidth - 2 * GAP, previewHeight - 2 * GAP);
        Component caption = status;
        if (caption == null && selected != null) {
            caption = selected.file() == null ? label("history_cached")
                    : Component.literal(selected.file().getFileName().toString());
        }
        if (caption != null) text(g, caption, previewX, bottom - 48, previewWidth,
                failed ? StudioPalette.ERROR : StudioPalette.SECONDARY);
    }

    @Override public void removed() {
        image.release(minecraft);
        selected = null;
        scanning = false;
        super.removed();
    }
}
