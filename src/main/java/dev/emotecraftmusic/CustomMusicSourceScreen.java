package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

/** Owns the registry UI; even registry reads and script import stay off the client thread. */
final class CustomMusicSourceScreen extends StudioWindow {
    private static final int ROW_HEIGHT = 30;
    private final Screen parent;
    private final CustomMusicSources backend;
    private final Runnable changed;
    private Snapshot snapshot;
    private Component status, pending;
    private boolean started, failed, reading, picking, mutating;
    private int left, top, span, panelHeight, rowStart, shown, offset;

    CustomMusicSourceScreen(Screen parent, CustomMusicSources backend, Runnable changed) {
        super(label("manage_title"));
        this.parent = parent;
        this.backend = backend;
        this.changed = changed;
    }

    record Snapshot(List<CustomMusicSources.Source> entries, String activeId) {
        CustomMusicSources.Source active() {
            return activeId == null ? null : entries.stream().filter(source -> activeId.equals(source.id()))
                    .findFirst().orElse(null);
        }
    }

    static Snapshot read(CustomMusicSources backend) throws IOException {
        synchronized (backend) {
            return new Snapshot(List.copyOf(backend.list()), backend.activeId());
        }
    }

    @FunctionalInterface interface Task<T> { T run() throws Exception; }

    static <T> void runAsync(Minecraft client, Task<T> task, BiConsumer<T, Exception> completion) {
        Thread.startVirtualThread(() -> {
            T value;
            try { value = task.run(); }
            catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                client.execute(() -> completion.accept(null, e));
                return;
            }
            catch (LinkageError e) {
                var failure = new MusicText.Failure(e, "emotecraft_music.source.runtime_missing");
                client.execute(() -> completion.accept(null, failure));
                return;
            }
            client.execute(() -> completion.accept(value, null));
        });
    }

    static Component label(String suffix, Object... args) { return tr("emotecraft_music.source." + suffix, args); }

    @Override protected void init() {
        span = Math.min(width - 12, 440);
        panelHeight = Math.min(height - 12, 294);
        left = (width - span) / 2;
        top = (height - panelHeight) / 2;
        rowStart = top + 72;
        shown = Math.max(0, (panelHeight - 111) / ROW_HEIGHT);
        if (!started) {
            started = true;
            load();
        }
        layoutControls();
    }

    private void layoutControls() {
        int right = left + span - 12;
        int content = left + 12;
        var back = action(right - 57, top + 9, 57, tr("emotecraft_music.studio.back"), false, this::onClose);
        back.active = !mutating;
        var importButton = action(content, top + 38, 100, label("import"), true, this::chooseScript);
        importButton.active = !reading && !picking && !mutating;
        int onlineWidth = Math.max(1, Math.min(110, span - 206));
        var online = action(content + 106, top + 38, onlineWidth, label("import_online"), false, this::chooseOnline);
        online.visible = span >= 245;
        online.active = importButton.active;
        var refresh = action(right - 68, top + 38, 68, label("reload"), false, this::retry);
        refresh.active = !reading && !picking && !mutating;
        if (snapshot != null) {
            int last = StudioLayout.maxOffset(snapshot.entries().size(), shown);
            offset = Math.clamp(offset, 0, last);
            for (int i = 0; i < shown && offset + i < snapshot.entries().size(); i++) {
                var source = snapshot.entries().get(offset + i);
                boolean active = source.id().equals(snapshot.activeId());
                int rowY = rowStart + i * ROW_HEIGHT + 3;
                Component select = label(active ? "deactivate" : "activate");
                var selectButton = action(right - 137, rowY, 70, select, false,
                        () -> change(active ? "deactivating" : "activating", "select_failed", () -> {
                            backend.setActive(active ? null : source.id());
                            return source.id();
                        }));
                tooltip(selectButton, label(active ? "deactivate_named" : "activate_named", source.name()));
                selectButton.active = !reading && !picking && !mutating;
                var remove = action(right - 61, rowY, 61, label("remove"), false, () -> confirmRemove(source));
                tooltip(remove, label("remove_named", source.name()));
                remove.active = selectButton.active;
            }
            if (last > 0) {
                int pagerY = top + panelHeight - CONTROL_HEIGHT - 7;
                var previous = action(right - 50, pagerY, 23, Component.literal("<"), false, () -> scroll(-shown));
                tooltip(previous, label("previous"));
                previous.active = offset > 0;
                var next = action(right - 23, pagerY, 23, Component.literal(">"), false, () -> scroll(shown));
                tooltip(next, label("next"));
                next.active = offset < last;
            }
        }
        if (minecraft.getLastInputType().isKeyboard()) {
            if (importButton.active && snapshot != null && snapshot.entries().isEmpty()) setInitialFocus(importButton);
            else if (back.active) setInitialFocus(back);
        }
    }

    private StudioActionButton action(int x, int y, int w, Component title, boolean primary, Runnable press) {
        return addRenderableWidget(new StudioActionButton(x, y, w, title, primary, ignored -> press.run()));
    }

    private void retry() {
        status = null;
        failed = false;
        load();
        rebuildWidgets();
    }

    private void load() {
        reading = true;
        var client = minecraft;
        runAsync(client, () -> read(backend), (result, exception) -> {
            reading = false;
            failed = exception != null;
            if (failed) status = label("list_failed");
            snapshot = result;
            if (client.gui.screen() == this) rebuildWidgets();
        });
    }

    private void chooseScript() {
        if (reading || picking || mutating) return;
        picking = true;
        status = null;
        failed = false;
        rebuildWidgets();
        var client = minecraft;
        try {
            var labels = new LocalFilePicker.Labels(label("picker_title").getString(),
                    label("picker_js").getString(), tr("emotecraft_music.picker.all").getString());
            LocalFilePicker.choose(labels, "*.js", (file, failure) -> client.execute(() -> {
                picking = false;
                if (client.gui.screen() != this) return;
                if (failure || file != null && !file.getName().toLowerCase(Locale.ROOT).endsWith(".js")) {
                    failed = true;
                    status = failure ? tr("emotecraft_music.studio.picker_failed") : label("js_only");
                }
                if (failure || file == null || failed) { rebuildWidgets(); return; }
                change("importing", "import_failed", () -> backend.importScript(file.toPath()).id());
            }));
        } catch (RuntimeException | LinkageError | java.awt.AWTError e) {
            picking = false;
            failed = true;
            status = tr("emotecraft_music.studio.picker_failed");
            rebuildWidgets();
        }
    }

    private void chooseOnline() {
        if (reading || picking || mutating) return;
        var client = minecraft;
        client.gui.setScreen(new CustomMusicSourceUrlScreen(this, address -> {
            client.gui.setScreen(this);
            change("import_downloading", "import_failed", () -> backend.importScript(address).id());
        }));
    }

    private void confirmRemove(CustomMusicSources.Source source) {
        var client = minecraft;
        client.gui.setScreen(new StudioConfirmation(label("remove_title"), label("remove_detail", source.name()),
                label("remove"), tr("emotecraft_music.studio.cancel"), confirmed -> {
                    client.gui.setScreen(this);
                    if (confirmed) change("removing", "remove_failed", () -> { backend.remove(source.id()); return null; });
                }, () -> {}));
    }

    private record Mutation(String id, Snapshot snapshot, IOException refreshError) {}

    private void change(String busyKey, String errorKey, Task<String> task) {
        mutating = true;
        pending = label(busyKey);
        status = null;
        failed = false;
        rebuildWidgets();
        var client = minecraft;
        runAsync(client, () -> {
            String id = task.run();
            try { return new Mutation(id, read(backend), null); }
            catch (IOException e) { return new Mutation(id, null, e); }
        }, (result, exception) -> {
            mutating = false;
            pending = null;
            failed = exception != null || result.refreshError() != null;
            if (exception instanceof CustomMusicSources.ScriptException script) {
                var reason = label("script_" + script.kind().name().toLowerCase(Locale.ROOT));
                status = script.line() > 0 ? label("script_line", script.line(), reason) : reason;
            } else if (exception != null) status = MusicText.failure(exception, label(errorKey));
            else {
                snapshot = result.snapshot();
                if (failed) status = label("list_failed");
                else if (result.id() != null) {
                    for (int i = 0; i < snapshot.entries().size(); i++) {
                        if (!result.id().equals(snapshot.entries().get(i).id())) continue;
                        if (i < offset || i >= offset + shown) offset = i;
                        if (busyKey.equals("importing") || busyKey.equals("import_downloading")) {
                            var imported = snapshot.entries().get(i);
                            status = label(imported.id().equals(snapshot.activeId()) ? "imported_active" : "imported",
                                    imported.name());
                        }
                        break;
                    }
                }
            }
            if (client.gui.screen() == this) rebuildWidgets();
        });
    }

    @Override public void onClose() {
        if (!mutating) dismiss(() -> {
            minecraft.gui.setScreen(parent);
            changed.run();
        });
    }

    private void scroll(int amount) {
        if (snapshot == null) return;
        int next = Math.clamp(offset + amount, 0, StudioLayout.maxOffset(snapshot.entries().size(), shown));
        if (offset == next) return;
        offset = next;
        rebuildWidgets();
    }

    @Override protected boolean handleKey(net.minecraft.client.input.KeyEvent event) {
        if (event.keycode() == com.mojang.blaze3d.platform.InputConstants.KEYCODE_F5) {
            if (!reading && !picking && !mutating) retry();
            return true;
        }
        if (snapshot != null) {
            int target = StudioNavigation.target(event.key(), offset, shown,
                    StudioLayout.maxOffset(snapshot.entries().size(), shown), false);
            if (target >= 0) { scroll(target - offset); return true; }
        }
        return super.handleKey(event);
    }

    @Override protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        if (sy != 0 && mx >= left && mx < left + span && my >= rowStart && my < rowStart + shown * ROW_HEIGHT) {
            scroll(sy < 0 ? 1 : -1);
            return true;
        }
        return super.scrollWindow(mx, my, sx, sy);
    }

    static void text(GuiGraphicsExtractor g, Component message, int x, float y, int w, int color, int size) {
        var type = StudioNanoVG.get();
        String value = type.fit(StudioTypography.separateScripts(message.getString()), Math.max(0, w), size);
        type.draw(g, value, x, y, color, size);
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, left, top, span, panelHeight);
        int content = left + 12;
        int right = left + span - 12;
        text(g, label("manage_title"), content, top + 21, span - 91, StudioPalette.LABEL, StudioNanoVG.TITLE);
        if (snapshot != null) {
            for (int i = 0; i < shown && offset + i < snapshot.entries().size(); i++) {
                var source = snapshot.entries().get(offset + i);
                int y = rowStart + i * ROW_HEIGHT;
                boolean selected = source.id().equals(snapshot.activeId());
                if (selected) StudioSkin.draw(g, "nav_selected", content, y, right - content, ROW_HEIGHT - 1);
                else g.fill(content, y + ROW_HEIGHT - 1, right, y + ROW_HEIGHT, StudioSkin.modulate(StudioPalette.SEPARATOR));
                StudioSkin.draw(g, "online", content + 4, y + 7, 16, 16);
                text(g, Component.literal(source.name()), content + 25, y + 9, span - 190,
                        selected ? StudioPalette.ACCENT : StudioPalette.LABEL, StudioNanoVG.BODY);
                var mode = label(source.disabled() ? "disabled" : !source.initialized() ? "not_initialized" : source.searchable() ? "searchable"
                        : source.canSearch() ? "catalog_search" : "resolve_only");
                if (selected) mode = label("active_mode", mode);
                if (source.description() != null && !source.description().isBlank())
                    mode = label("mode_description", mode, source.description());
                text(g, mode, content + 25, y + 21, span - 190, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
                if (source.description() != null && !source.description().isBlank()) {
                    offerTooltip(Component.literal(source.description()), content, y, right - 137 - content, ROW_HEIGHT, mx, my);
                }
            }
        }
        if (snapshot != null && snapshot.entries().isEmpty() && !reading && !mutating && status == null) {
            text(g, label("empty_title"), content, rowStart + 11, span - 24, StudioPalette.LABEL, StudioNanoVG.SECTION);
            var type = StudioNanoVG.get();
            var lines = type.wrap(StudioTypography.separateScripts(label("manager_empty").getString()),
                    span - 24, StudioNanoVG.BODY, 2);
            for (int i = 0; i < lines.size(); i++)
                type.draw(g, lines.get(i), content, rowStart + 29 + i * 13, StudioPalette.SECONDARY, StudioNanoVG.BODY);
        }
        Component footer = reading ? label("loading") : picking ? label("choosing") : pending != null ? pending : status;
        if (footer == null && (snapshot == null || snapshot.entries().size() <= shown)) footer = label("trust_detail");
        if (footer != null) {
            var type = StudioNanoVG.get();
            var lines = type.wrap(StudioTypography.separateScripts(footer.getString()), span - 82, StudioNanoVG.SMALL, 2);
            for (int i = 0; i < lines.size(); i++)
                type.draw(g, lines.get(i), content, top + panelHeight - 18 - (lines.size() - 1) * 6 + i * 12,
                        failed ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            if (failed) offerTooltip(footer, content, top + panelHeight - 30, right - 50 - content, 30, mx, my);
        } else if (snapshot != null && snapshot.entries().size() > shown && shown > 0) {
            text(g, tr("emotecraft_music.studio.page_range", offset + 1, Math.min(offset + shown, snapshot.entries().size()),
                    snapshot.entries().size()), content, top + panelHeight - 18, span - 82,
                    StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
        extractControls(g, mx, my, delta);
    }
}
