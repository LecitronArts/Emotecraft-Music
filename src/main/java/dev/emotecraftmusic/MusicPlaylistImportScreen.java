package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.function.Consumer;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

/** Picks a local backup and hands its usable tracks to the source page's existing results. */
final class MusicPlaylistImportScreen extends StudioWindow {
    private static final String PREFIX = "emotecraft_music.playlist.";
    private static final String BACKUP_PATTERNS = "*.lxmc;*.json";

    private final Screen parent;
    private final CustomMusicSources backend;
    private final CustomMusicSources.Source source;
    private final Consumer<CustomMusicSources.PlaylistImport> imported;
    private StudioActionButton back, choose, view;
    private boolean picking, reading;
    private CustomMusicSources.PlaylistImport result;
    private Component error;
    private int left, top, span, panelHeight;

    MusicPlaylistImportScreen(Screen parent, CustomMusicSources backend, CustomMusicSources.Source source,
                              CustomMusicSources.PlaylistImport previous,
                              Consumer<CustomMusicSources.PlaylistImport> imported) {
        super(label("title"));
        this.parent = parent;
        this.backend = backend;
        this.source = source;
        this.imported = imported;
        this.result = previous;
    }

    @Override protected void init() {
        span = Math.min(width - 12, 360);
        panelHeight = Math.min(height - 8, 152);
        left = (width - span) / 2;
        top = (height - panelHeight) / 2;
        int right = left + span - 12;
        int footer = top + panelHeight - CONTROL_HEIGHT - 10;
        int viewWidth = Math.min(90, (span - 32) / 2);
        int chooseWidth = Math.min(122, span - 32 - viewWidth);
        back = button(right - 54, top + 9, 54, tr("emotecraft_music.studio.back"), false, this::onClose);
        choose = button(left + 12, footer, chooseWidth, label("choose"), false, this::chooseBackup);
        view = button(right - viewWidth, footer, viewWidth, label("view"), true, this::viewTracks);
        update();
        if (!busy() && minecraft.getLastInputType().isKeyboard()) setInitialFocus(view.visible ? view : choose);
    }

    private StudioActionButton button(int x, int y, int width, Component text, boolean primary, Runnable press) {
        return addRenderableWidget(new StudioActionButton(x, y, width, text, primary, ignored -> press.run()));
    }

    private void chooseBackup() {
        if (busy()) return;
        var client = minecraft;
        picking = true;
        update();
        try {
            var labels = new LocalFilePicker.Labels(getTitle().getString(), label("picker_files").getString(),
                    tr("emotecraft_music.picker.all").getString());
            LocalFilePicker.choose(labels, BACKUP_PATTERNS, (file, failed) -> client.execute(() -> {
                if (client.gui.screen() != this) return;
                picking = false;
                if (failed) {
                    error = tr("emotecraft_music.studio.picker_failed");
                } else if (file != null) {
                    readBackup(file.toPath());
                    return;
                }
                update();
            }));
        } catch (RuntimeException | LinkageError failure) {
            picking = false;
            error = tr("emotecraft_music.studio.picker_failed");
            update();
        }
    }

    private void readBackup(Path path) {
        var client = minecraft;
        reading = true;
        // Keep the last usable backup if reading the replacement fails.
        error = null;
        update();
        CustomMusicSourceScreen.runAsync(client, () -> backend.importPlaylist(path, source.id()), (loaded, failure) -> {
            if (client.gui.screen() != this) return;
            reading = false;
            if (failure == null) {
                result = loaded;
            } else {
                error = MusicText.failure(failure, label("failed"));
            }
            update();
            if (view.visible && client.getLastInputType().isKeyboard()) setInitialFocus(view);
        });
    }

    @Override public void onFilesDrop(java.util.List<Path> paths) {
        if (busy() || paths.size() != 1) return;
        var file = paths.getFirst();
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".lxmc") || name.endsWith(".json")) readBackup(file);
        else error = label("picker_files");
    }

    private boolean busy() { return picking || reading; }

    private boolean hasTracks() { return result != null && !result.tracks().isEmpty(); }

    private void update() {
        back.active = choose.active = !busy();
        choose.setMessage(label(result != null || error != null ? "choose_another" : "choose"));
        view.visible = view.active = !busy() && hasTracks();
    }

    private void viewTracks() {
        if (busy() || !hasTracks()) return;
        dismiss(() -> {
            if (minecraft.gui.screen() != this) return;
            imported.accept(result);
            minecraft.gui.setScreen(parent);
        });
    }

    @Override public void onClose() {
        if (!busy()) dismiss(() -> minecraft.gui.setScreen(parent));
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, left, top, span, panelHeight);
        var type = StudioNanoVG.get();
        int x = left + 12, contentWidth = span - 24;
        drawLine(g, getTitle(), x, top + 20, back.getX() - x - 8, StudioPalette.LABEL, StudioNanoVG.TITLE);
        drawLine(g, tr("emotecraft_music.source.active", source.name()), x, top + 38, contentWidth,
                StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        Component message = picking ? label("choosing") : reading ? label("reading") : error != null ? error
                : result == null ? label("help") : label(hasTracks() ? "ready_help" : "empty_help");
        int bodyTop = top + 53;
        g.fill(x, bodyTop - 5, x + contentWidth, bodyTop - 4, StudioSkin.modulate(StudioPalette.SEPARATOR));
        if (!busy() && result != null) {
            drawLine(g, label("counts", result.tracks().size(), result.skipped()), x, bodyTop + 5, contentWidth,
                    StudioPalette.LABEL, StudioNanoVG.SECTION);
            bodyTop += 16;
        }
        int maxLines = Math.min(3, (choose.getY() - bodyTop - 2) / 12);
        if (maxLines > 0) {
            var lines = type.wrap(StudioTypography.separateScripts(message.getString()), contentWidth,
                    StudioNanoVG.BODY, maxLines);
            for (int i = 0; i < lines.size(); i++)
                type.draw(g, lines.get(i), x, bodyTop + 6 + i * 12,
                        !busy() && error != null ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.BODY);
        }
        extractControls(g, mx, my, delta);
    }

    private static void drawLine(GuiGraphicsExtractor g, Component text, int x, float y, int width, int color, int size) {
        var type = StudioNanoVG.get();
        type.draw(g, type.fit(StudioTypography.separateScripts(text.getString()), width, size), x, y, color, size);
    }

    private static Component label(String key, Object... arguments) { return tr(PREFIX + key, arguments); }
}
