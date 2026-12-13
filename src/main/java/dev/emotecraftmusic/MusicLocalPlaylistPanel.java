package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.mojang.blaze3d.platform.InputConstants.KEY_DELETE;
import static com.mojang.blaze3d.platform.InputConstants.KEY_END;
import static com.mojang.blaze3d.platform.InputConstants.KEY_HOME;
import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN;
import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP;
import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

/** The local-playlist view in the queue tab, also used as a playlist picker. */
final class MusicLocalPlaylistPanel {
    private final MusicMod music;
    private final LocalPlaylists store;
    private final Screen host;
    private final Runnable refresh;
    private final Consumer<AbstractWidget> add;
    private final BiConsumer<AbstractWidget, Component> tooltip;
    private final Consumer<AbstractWidget> focus;
    private final Consumer<Boolean> picked;
    private final Runnable loaded;
    private final TrackSource pickedTrack;
    private UUID openId;
    private int selected = -1;
    private int offset, libraryOffset;
    private Rows rows;
    private Button open, saveQueue, rename, delete, load, up, down, remove;
    private Component message;
    private boolean savingPick;

    MusicLocalPlaylistPanel(MusicMod music, Screen host, Runnable refresh, Consumer<AbstractWidget> add,
                            BiConsumer<AbstractWidget, Component> tooltip, Consumer<AbstractWidget> focus,
                            TrackSource pickedTrack, Consumer<Boolean> picked, Runnable loaded) {
        this.music = music;
        store = music.localPlaylists();
        this.host = host;
        this.refresh = refresh;
        this.add = add;
        this.tooltip = tooltip;
        this.pickedTrack = pickedTrack;
        this.focus = focus;
        this.picked = picked;
        this.loaded = loaded;
    }

    void mount(int x, int width, int toolbar, int top, int bottom, int stride) {
        open = saveQueue = rename = delete = load = up = down = remove = null;
        if (detail() == null) {
            openId = null;
            int count = picked == null ? 3 : 2;
            button(x, width, toolbar, 0, count, "new", false, () -> editName(false));
            if (picked == null) saveQueue = button(x, width, toolbar, 1, count, "save_queue", false, () -> editName(true));
            open = button(x, width, toolbar, count - 1, count, picked == null ? "open" : "add", true, this::activate);
        } else {
            button(x, width, toolbar, 0, 4, "back", false, this::back);
            rename = button(x, width, toolbar, 1, 4, "rename", false, () -> editName(false));
            delete = button(x, width, toolbar, 2, 4, "delete", false, () -> confirm("delete", "delete_hint", () -> {
                if (store.delete(openId)) back();
            }));
            load = button(x, width, toolbar, 3, 4, "load", true, this::confirmLoad);
            int toolsY = toolbar + CONTROL_HEIGHT + 4;
            up = button(x, width, toolsY, 0, 3, "up", false, () -> move(-1));
            down = button(x, width, toolsY, 1, 3, "down", false, () -> move(1));
            remove = button(x, width, toolsY, 2, 3, "remove", false, this::remove);
            top += CONTROL_HEIGHT + 4;
            stride = Math.max(18, Math.min(stride, bottom - top - 3));
        }
        rows = new Rows(x, top, width, Math.max(0, bottom - top - 3), stride);
        add.accept(rows);
        reveal();
        tick();
    }

    private Button button(int x, int width, int y, int index, int count, String key, boolean primary, Runnable run) {
        int step = width + 4;
        int left = x + index * step / count;
        int w = x + (index + 1) * step / count - 4 - left;
        var button = new StudioActionButton(left, y, w, label(key), primary, ignored -> run.run());
        add.accept(button);
        tooltip.accept(button, button.getMessage());
        return button;
    }

    Component title() { return detail() == null ? label("title") : Component.literal(detail().name()); }
    private LocalPlaylists.Playlist detail() { return openId == null ? null : store.find(openId); }
    private int size() { return detail() == null ? store.entries().size() : detail().tracks().size(); }
    private boolean hasSelection() { return selected >= 0 && selected < size(); }

    void tick() {
        if (open != null) open.active = hasSelection() && !savingPick;
        if (saveQueue != null) saveQueue.active = music.queue().size() > 0;
        if (load != null) load.active = detail() != null && !music.busy();
        if (rename != null) rename.active = detail() != null;
        if (delete != null) delete.active = detail() != null;
        if (up != null) up.active = hasSelection() && selected > 0;
        if (down != null) down.active = hasSelection() && selected + 1 < size();
        if (remove != null) remove.active = hasSelection();
        rows.active = !savingPick && size() > 0 && rows.getHeight() > 0;
    }

    private Minecraft client() { return Minecraft.getInstance(); }

    private void editName(boolean copyQueue) {
        if (savingPick) return;
        var editing = copyQueue ? null : detail();
        client().gui.setScreen(new PlaylistNameScreen(host, music, editing,
                picked != null ? () -> List.of(pickedTrack) : copyQueue ? music.queue()::sources : List::of,
                id -> {
                    if (picked != null) picked.accept(id != null);
                    else if (id == null) {
                        message = label("save_failed");
                        rebuild();
                    } else if (editing == null) open(id);
                    else rebuild();
                }));
    }

    private void confirmLoad() {
        if (detail() == null || music.busy()) return;
        confirm("load", "load_hint", () -> {
            var playlist = detail();
            if (playlist != null && music.loadLocalPlaylist(client(), playlist, (text, failed) -> message = text)) loaded.run();
        });
    }

    private void confirm(String verb, String hint, Runnable accepted) {
        client().gui.setScreen(new StudioConfirmation(label(verb), label(hint), label(verb), tr("gui.cancel"), ok -> {
            client().gui.setScreen(host);
            if (ok) accepted.run();
        }, () -> {}));
    }

    private void activate() {
        if (savingPick || detail() != null || !hasSelection()) return;
        var playlist = store.entries().get(selected);
        if (picked == null) open(playlist.id());
        else {
            var client = client();
            var result = new CompletableFuture<Boolean>();
            savingPick = true;
            tick();
            if (!store.append(playlist.id(), pickedTrack, result)) result.complete(false);
            result.thenAccept(success -> client.execute(() -> {
                savingPick = false;
                if (client.gui.screen() == host) picked.accept(success);
            }));
        }
    }

    private void open(UUID id) {
        libraryOffset = offset;
        openId = id;
        selected = -1;
        offset = 0;
        message = null;
        rebuild();
    }

    boolean savingPick() { return savingPick; }

    boolean back() {
        if (openId == null) return false;
        var previous = detail();
        openId = null;
        selected = previous == null ? -1 : store.entries().indexOf(previous);
        offset = libraryOffset;
        message = null;
        rebuild();
        return true;
    }

    private void rebuild() {
        refresh.run();
        if (client().getLastInputType().isKeyboard() && rows.active) focus.accept(rows);
    }

    private void move(int delta) {
        if (detail() == null || !hasSelection() || selected + delta < 0 || selected + delta >= size()) return;
        store.move(openId, selected, selected + delta);
        select(selected + delta);
    }

    private void remove() {
        if (detail() == null || !hasSelection()) return;
        store.remove(openId, selected);
        select(Math.min(selected, size() - 1));
    }

    private void select(int index) {
        selected = index;
        reveal();
        tick();
    }

    private void reveal() {
        if (selected >= size()) selected = size() - 1;
        if (selected >= 0) {
            if (selected < offset) offset = selected;
            if (selected >= offset + rows.visibleRows()) offset = selected - rows.visibleRows() + 1;
        }
        offset = Math.clamp(offset, 0, maxOffset());
    }

    private int maxOffset() { return Math.max(0, size() - rows.visibleRows()); }

    boolean scroll(double x, double y, double delta) {
        if (delta == 0 || !rows.active || !rows.isMouseOver(x, y)) return false;
        offset = Math.clamp(offset + (delta > 0 ? -1 : 1), 0, maxOffset());
        return true;
    }

    void extractStatus(GuiGraphicsExtractor g) {
        var status = store.readFailed() ? label("restore_failed") : store.writeFailed() ? label("save_failed") : message;
        int ink = store.readFailed() || store.writeFailed() || message != null ? StudioPalette.ERROR : StudioPalette.SECONDARY;
        if (status == null) status = detail() == null ? label("count", size()) : label("track_count", size());
        draw(g, status, rows.getX() + 4, rows.getY() - 6, rows.getWidth() - 8, ink, StudioNanoVG.SMALL);
        if (size() == 0 && rows.getHeight() >= 12) {
            draw(g, label(detail() != null ? "empty_tracks" : picked == null ? "empty" : "empty_picker"), rows.getX() + 4,
                    rows.getY() + Math.min(23, rows.getHeight() / 2), rows.getWidth() - 8,
                    StudioPalette.SECONDARY, StudioNanoVG.BODY);
        }
    }

    private Component rowTitle(int index) {
        if (detail() != null) return MusicText.title(detail().tracks().get(index));
        return Component.literal(store.entries().get(index).name());
    }

    static Component label(String key, Object... args) { return tr("emotecraft_music.local_playlist." + key, args); }

    private static void draw(GuiGraphicsExtractor g, Component value, int x, int y, int width, int color, int font) {
        var type = StudioNanoVG.get();
        type.draw(g, type.fit(StudioTypography.separateScripts(value.getString()), Math.max(1, width), font), x, y, color, font);
    }

    private final class Rows extends AbstractWidget {
        private final int stride;
        private final StudioNavigation.Scrollbar bar = new StudioNavigation.Scrollbar();

        Rows(int x, int y, int w, int h, int stride) {
            super(x, y, w, h, label("title"));
            this.stride = stride;
        }

        int visibleRows() { return Math.max(1, height / stride); }

        private int thumbHeight() { return Math.min(height, Math.max(5, height * visibleRows() / size())); }

        @Override protected void onDrag(MouseButtonEvent event, double dx, double dy) {
            if (bar.dragging() && size() > 0) offset = bar.position(event.y() - getY(), height, thumbHeight(), maxOffset());
        }

        @Override public void onRelease(MouseButtonEvent event) { bar.release(); }

        @Override public void onClick(MouseButtonEvent event, boolean doubleClick) {
            if (maxOffset() > 0 && event.x() >= getRight() - 7) {
                int thumb = thumbHeight();
                bar.press(event.y() - getY(), (height - thumb) * offset / maxOffset(), thumb);
                onDrag(event, 0, 0);
                return;
            }
            int row = (int) (event.y() - getY()) / stride;
            int index = row + offset;
            if (row >= visibleRows() || index >= size()) return;
            select(index);
            if (doubleClick) activate();
        }

        @Override public boolean keyPressed(KeyEvent event) {
            if (!active || !isFocused() || size() == 0) return false;
            if (event.isDown() || event.isUp()) {
                int step = event.isDown() ? 1 : -1;
                if (event.hasShiftDown() && detail() != null) move(step);
                else select(selected < 0 ? (step > 0 ? 0 : size() - 1) : Math.clamp(selected + step, 0, size() - 1));
                return true;
            }
            int destination = switch (event.key()) {
                case KEY_HOME -> 0;
                case KEY_END -> size() - 1;
                case KEY_PAGEUP -> Math.max(0, selected - visibleRows());
                case KEY_PAGEDOWN -> Math.min(size() - 1, selected + visibleRows());
                default -> -1;
            };
            if (destination >= 0) {
                select(destination);
                return true;
            }
            if (event.isSelection() && detail() == null) {
                if (!hasSelection()) select(0);
                activate();
                return true;
            }
            if (event.key() == KEY_DELETE && detail() != null) {
                remove();
                return true;
            }
            return false;
        }

        @Override protected void updateWidgetNarration(NarrationElementOutput output) {
            output.add(NarratedElementType.TITLE, hasSelection() ? rowTitle(selected) : title());
            if (hasSelection()) output.add(NarratedElementType.POSITION, label("position", selected + 1, size()));
            output.add(NarratedElementType.USAGE, label(detail() == null ? "browse_keys" : "edit_keys"));
        }

        @Override protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            if (height <= 0) return;
            var playlist = detail();
            int rowWidth = maxOffset() > 0 ? width - 7 : width;
            g.enableScissor(getX(), getY(), getRight(), getBottom());
            try {
                for (int row = 0; row < visibleRows() && offset + row < size(); row++) {
                    int index = offset + row;
                    int top = getY() + row * stride;
                    boolean hover = mx >= getX() && mx < getX() + rowWidth && my >= top && my < top + stride;
                    StudioSkin.draw(g, index == selected || hover ? "nav_selected" : "row", getX(), top, rowWidth, stride - 2);
                    Component caption = playlist == null ? label("track_count", store.entries().get(index).tracks().size()) : null;
                    int captionWidth = caption == null ? 0 : Math.min(rowWidth / 3, (int) Math.ceil(
                            StudioNanoVG.get().width(caption.getString(), StudioNanoVG.SMALL)) + 10);
                    draw(g, rowTitle(index), getX() + 8, top + (stride - 2) / 2, rowWidth - captionWidth - 16,
                            StudioPalette.LABEL, StudioNanoVG.BODY);
                    if (caption != null) draw(g, caption, getX() + rowWidth - captionWidth, top + (stride - 2) / 2,
                            captionWidth - 4, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
                }
                if (maxOffset() > 0) {
                    int thumb = thumbHeight();
                    int top = getY() + (height - thumb) * offset / maxOffset();
                    g.fill(getRight() - 3, getY(), getRight() - 1, getBottom(), StudioSkin.modulate(StudioPalette.SEPARATOR));
                    g.fill(getRight() - 3, top, getRight() - 1, top + thumb, StudioSkin.modulate(StudioPalette.LABEL));
                }
            } finally { g.disableScissor(); }
        }
    }
}
