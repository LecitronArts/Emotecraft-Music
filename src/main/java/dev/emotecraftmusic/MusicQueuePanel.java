package dev.emotecraftmusic;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import static com.mojang.blaze3d.platform.InputConstants.KEY_DELETE;
import static com.mojang.blaze3d.platform.InputConstants.KEY_END;
import static com.mojang.blaze3d.platform.InputConstants.KEY_HOME;
import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN;
import static com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP;

/** Playlist tracks are identified by queue entry ID, so duplicate tracks remain independently editable. */
final class MusicQueuePanel {
    private static final int GRIP_WIDTH = 24;
    private static final long NO_ENTRY = -1;
    private final MusicMod music;
    private final BiConsumer<AbstractWidget, Component> tooltip;

    private Component failure;
    private List<PlaybackQueue.Entry> entries = List.of();
    private long selectedId = NO_ENTRY;
    private int offset;
    private int left, toolbarY, rowHeight;
    private QueueList list;
    private Button mode, play, moveUp, moveDown, remove;

    static int listY(StudioLayout layout) {
        // Standard pages already have a 10-unit gutter; short layouts need another 6 units for feedback.
        return layout.listY() + (layout.compactHeight() ? 6 : 0);
    }

    MusicQueuePanel(MusicMod music, BiConsumer<AbstractWidget, Component> tooltip) {
        this.music = music;
        this.tooltip = tooltip;
    }

    void mount(int x, int width, int toolbar, int top, int bottom, int stride, Consumer<AbstractWidget> add) {
        left = x;
        toolbarY = toolbar;
        rowHeight = stride;
        int gap = 4;
        int modeWidth = 76;
        int buttonWidth = Math.clamp((width - modeWidth - 4 * gap) / 4, 22, 48);
        int upWidth = buttonWidth - 5;
        int removeWidth = buttonWidth + 5;
        int actionsX = x + width - (4 * buttonWidth + 3 * gap);
        int h = StudioLayout.rowsBetween(top, bottom, stride) * stride;
        list = new QueueList(x, top, width, h);
        add.accept(list);
        mode = action(x, modeWidth, Component.empty(), false, () -> {
            MusicControls.cyclePlaybackMode();
            refreshMode();
        }, add);
        refreshMode();
        play = action(actionsX, buttonWidth, label("play", "Play"), true, this::playSelected, add);
        moveUp = action(actionsX + buttonWidth + gap, upWidth, label("up", "Up"), false, () -> moveSelected(-1), add);
        moveDown = action(actionsX + buttonWidth + upWidth + 2 * gap, buttonWidth, label("down", "Down"), false, () -> moveSelected(1), add);
        remove = action(x + width - removeWidth, removeWidth, label("remove", "Remove"), false, this::removeSelected, add);
        syncEntries();
        if (selectedIndex() >= 0) reveal(selectedIndex());
    }

    private Button action(int x, int w, Component text, boolean primary, Runnable action, Consumer<AbstractWidget> add) {
        var button = new StudioActionButton(x, toolbarY, w, text, primary, ignored -> action.run());
        add.accept(button);
        return button;
    }

    void tick() {
        syncEntries();
        list.tickDrag();
    }

    boolean empty() { return entries.isEmpty(); }

    boolean cancelDrag() {
        if (list == null || list.draggedId == NO_ENTRY) return false;
        list.cancelDrag();
        return true;
    }

    boolean scroll(double x, double y, double delta) {
        return delta != 0 && list.isMouseOver(x, y) && scroll(delta > 0 ? -1 : 1);
    }

    void extractToolbar(GuiGraphicsExtractor g) {
        var status = failure != null ? failure : label("count", "Tracks in list: %s", entries.size());
        text(g, status, left + 4, list.getY() - 6, list.getWidth() - 8,
                failure != null ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }

    private void refreshMode() {
        switch (MusicControls.playbackMode()) {
            case SEQUENTIAL -> setModeLabel("sequential", "Sequential", "Play in order and stop when the list ends.");
            case LOOP_QUEUE -> setModeLabel("loop_queue", "Repeat list", "Play the list in order, then start it again.");
            case LOOP_TRACK -> setModeLabel("loop_track", "Repeat one", "Repeat the current track without advancing the list.");
        }
    }

    private void setModeLabel(String key, String name, String description) {
        mode.setMessage(label("mode." + key, name));
        tooltip.accept(mode, label("mode.hint", "%s Click to change playback mode.",
                label("mode." + key + "_help", description)));
    }

    private void syncEntries() {
        var updated = music.queue().entries();
        if (!updated.equals(entries)) {
            int previous = selectedIndex();
            list.cancelDrag();
            entries = updated;
            if (selectedIndex() < 0) {
                select(entries.isEmpty() ? -1 : Math.clamp(previous, 0, entries.size() - 1), false);
            }
        }
        scroll(0);
        refreshControls();
    }

    private void refreshControls() {
        int index = selectedIndex();
        boolean selected = index >= 0;
        list.active = !entries.isEmpty() && list.rows() > 0;
        play.active = selected && !music.busy();
        // List edits during preparation still apply. The playback controller checks the entry on completion.
        moveUp.active = selected && index > 0;
        moveDown.active = selected && index < entries.size() - 1;
        remove.active = selected;
    }

    private int indexOf(long id) {
        for (int index = 0; index < entries.size(); index++) {
            if (entries.get(index).id() == id) return index;
        }
        return -1;
    }

    private int selectedIndex() { return indexOf(selectedId); }
    private int maxOffset() { return StudioLayout.maxOffset(entries.size(), list.rows()); }
    private boolean scroll(int delta) {
        int previous = offset;
        offset = Math.clamp(offset + delta, 0, maxOffset());
        return previous != offset;
    }

    private void reveal(int index) {
        if (list.rows() == 0) return;
        if (index < offset) offset = index;
        if (index >= offset + list.rows()) offset = index - list.rows() + 1;
        scroll(0);
    }

    private void select(int index, boolean reveal) {
        selectedId = index < 0 ? NO_ENTRY : entries.get(index).id();
        if (reveal && index >= 0) reveal(index);
        refreshControls();
    }

    private void playSelected() {
        if (selectedIndex() < 0 || music.busy()) return;
        failure = null;
        music.playQueue(Minecraft.getInstance(), selectedId, (message, error) -> {
            if (error) failure = message;
        });
        syncEntries();
    }

    private void moveSelected(int delta) {
        int index = selectedIndex();
        if (index >= 0) moveTo(index + delta);
    }

    private void moveTo(int destination) {
        if (music.queue().move(selectedId, destination)) {
            failure = null;
            syncEntries();
            reveal(selectedIndex());
        }
    }

    private void removeSelected() {
        if (music.queue().remove(selectedId)) {
            failure = null;
            syncEntries();
            if (selectedIndex() >= 0) reveal(selectedIndex());
        }
    }

    private static void text(GuiGraphicsExtractor g, Component message, int x, int y, int w, int ink, int size) {
        var type = StudioNanoVG.get();
        String value = type.fit(StudioTypography.separateScripts(message.getString()), Math.max(1, w), size);
        type.draw(g, value, x, y, ink, size);
    }

    private static Component label(String key, String fallback, Object... args) {
        return Component.translatableWithFallback("emotecraft_music.queue." + key, fallback, args);
    }

    private final class QueueList extends AbstractWidget {
        private long draggedId = NO_ENTRY;
        private double pressY, pointerY;
        private boolean moved, pointerInColumn;
        private int edgeTicks;

        QueueList(int x, int y, int w, int h) {
            super(x, y, w, h, label("title", "Playback list"));
        }

        int rows() { return height / rowHeight; }

        private int target(double y) {
            int row = Math.clamp((int) Math.floor((y - getY()) / rowHeight), 0, rows() - 1);
            return Math.min(offset + row, entries.size() - 1);
        }

        @Override public void onClick(MouseButtonEvent event, boolean doubleClick) {
            int index = offset + (int) ((event.y() - getY()) / rowHeight);
            if (index >= entries.size()) return;
            select(index, false);
            if (event.x() < getX() + GRIP_WIDTH) {
                draggedId = selectedId;
                pressY = pointerY = event.y();
                pointerInColumn = true;
            } else if (doubleClick) {
                playSelected();
            }
        }

        @Override protected void onDrag(MouseButtonEvent event, double dx, double dy) {
            if (draggedId == NO_ENTRY) return;
            pointerY = event.y();
            pointerInColumn = event.x() >= getX() && event.x() < getRight();
            moved |= Math.abs(pointerY - pressY) >= 3;
        }

        @Override public void onRelease(MouseButtonEvent event) {
            long id = draggedId;
            boolean drop = moved && isMouseOver(event.x(), event.y()) && id == selectedId;
            cancelDrag();
            if (drop && music.queue().entries().equals(entries) && id != NO_ENTRY) {
                moveTo(target(event.y()));
            }
        }

        void tickDrag() {
            boolean nearEdge = pointerY < getY() + 6 || pointerY >= getBottom() - 6;
            if (draggedId == NO_ENTRY || !moved || !pointerInColumn || !nearEdge) {
                edgeTicks = 0;
                return;
            }
            if (++edgeTicks >= 3) {
                scroll(pointerY < getY() + 6 ? -1 : 1);
                edgeTicks = 0;
            }
        }

        void cancelDrag() {
            draggedId = NO_ENTRY;
            moved = pointerInColumn = false;
            edgeTicks = 0;
        }

        @Override public boolean keyPressed(KeyEvent event) {
            if (!active || draggedId != NO_ENTRY) return false;
            int step = event.isUp() ? -1 : event.isDown() ? 1 : 0;
            if (step != 0 && event.hasShiftDown()) {
                moveSelected(step);
                return true;
            }
            int index = selectedIndex();
            int destination = switch (event.key()) {
                case KEY_HOME -> 0;
                case KEY_END -> entries.size() - 1;
                case KEY_PAGEUP -> index - rows();
                case KEY_PAGEDOWN -> index + rows();
                default -> index + step;
            };
            if (step != 0 || event.key() == KEY_HOME || event.key() == KEY_END
                    || event.key() == KEY_PAGEUP || event.key() == KEY_PAGEDOWN) {
                select(Math.clamp(destination, 0, entries.size() - 1), true);
                return true;
            }
            if (event.isSelection()) {
                playSelected();
                return true;
            }
            if (event.key() == KEY_DELETE) {
                removeSelected();
                return true;
            }
            return false;
        }

        @Override protected void updateWidgetNarration(NarrationElementOutput output) {
            int index = selectedIndex();
            if (index >= 0) {
                var entry = entries.get(index);
                var status = rowStatus(entry, playingRowId(), music.nextQueueId());
                var title = MusicText.title(entry.source());
                output.add(NarratedElementType.TITLE, status == null ? title : title.copy().append(" · ").append(status));
                output.add(NarratedElementType.POSITION, label("position", "Track %s of %s", index + 1, entries.size()));
                output.add(NarratedElementType.USAGE,
                        label("keys", "Use Up and Down to select, Shift with Up or Down to move, Enter to play, or Delete to remove."));
            }
        }

        private long playingRowId() {
            return music.playing(Minecraft.getInstance()) == null ? 0 : music.queue().currentListId();
        }

        private Component rowStatus(PlaybackQueue.Entry entry, long playingId, long nextId) {
            if (entry.id() == music.preparingQueueId()) return label("loading", "Loading");
            if (entry.id() == playingId) return music.hudPaused() ? label("paused", "Paused") : label("now", "Now playing");
            if (music.queue().hasLoadFailure(entry.id())) return label("load_failed", "Load failed");
            return entry.id() == nextId ? label("next_up", "Next up") : null;
        }

        @Override protected void handleCursor(GuiGraphicsExtractor g) {
            // Cursor choice needs the row hit test performed during extraction.
        }

        @Override protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            if (draggedId != NO_ENTRY) g.requestCursor(CursorTypes.RESIZE_NS);
            int scrollGutter = maxOffset() == 0 ? 0 : 7;
            int rowWidth = width - scrollGutter;
            long playingId = playingRowId(), nextId = music.nextQueueId();
            for (int index = offset; index < Math.min(offset + rows(), entries.size()); index++) {
                var entry = entries.get(index);
                int y = getY() + (index - offset) * rowHeight;
                boolean selected = selectedId == entry.id();
                boolean hover = mx >= getX() && mx < getX() + rowWidth && my >= y && my < y + rowHeight;
                if (hover && draggedId == NO_ENTRY) {
                    g.requestCursor(mx < getX() + GRIP_WIDTH ? CursorTypes.RESIZE_NS : CursorTypes.POINTING_HAND);
                }
                if (selected || hover) {
                    StudioSkin.draw(g, selected ? "segment_selected" : "row", getX(), y, rowWidth, rowHeight - 1);
                }
                if (selected && isFocused()) {
                    StudioSkin.draw(g, "focus_ring", getX(), y, rowWidth, rowHeight - 1);
                }
                int centerY = y + rowHeight / 2;
                int grip = StudioSkin.modulate(hover && mx < getX() + GRIP_WIDTH ? StudioPalette.LABEL : StudioPalette.SECONDARY);
                for (int dy = -3; dy <= 3; dy += 3) {
                    g.fill(getX() + 7, centerY + dy, getX() + 16, centerY + dy + 1, grip);
                }
                text(g, Component.literal(Integer.toString(index + 1)), getX() + GRIP_WIDTH, centerY, 24,
                        StudioPalette.SECONDARY, StudioNanoVG.BODY);
                Component rowStatus = rowStatus(entry, playingId, nextId);
                int statusWidth = 0;
                if (rowStatus != null) {
                    statusWidth = (int) Math.ceil(StudioNanoVG.get().width(rowStatus.getString(), StudioNanoVG.SMALL)) + 9;
                    text(g, rowStatus, getX() + rowWidth - 8 - statusWidth, centerY, statusWidth,
                            music.queue().hasLoadFailure(entry.id()) && entry.id() != music.preparingQueueId() && entry.id() != playingId
                                    ? StudioPalette.ERROR : StudioPalette.ACCENT, StudioNanoVG.SMALL);
                }
                int artSize = StudioTrackArtwork.ROW_SIZE;
                StudioTrackArtwork.draw(g, entry.source(), getX() + 47, y + (rowHeight - artSize) / 2, artSize, false);
                int titleInset = 47 + artSize + 6;
                text(g, MusicText.title(entry.source()), getX() + titleInset, centerY, rowWidth - titleInset - 8 - statusWidth,
                        StudioPalette.LABEL, StudioNanoVG.BODY);
            }
            if (moved && pointerInColumn && draggedId != NO_ENTRY) {
                int destination = target(pointerY);
                int origin = indexOf(draggedId);
                if (destination != origin) {
                    int y = getY() + (destination - offset + (destination > origin ? 1 : 0)) * rowHeight;
                    g.fill(getX() + 2, y - 1, getX() + rowWidth - 2, y + 1, StudioSkin.modulate(StudioPalette.ACCENT));
                }
            }
            if (scrollGutter > 0) {
                int thumb = Math.max(8, height * rows() / entries.size());
                int thumbY = getY() + (height - thumb) * offset / maxOffset();
                g.fill(getRight() - 3, getY(), getRight() - 1, getBottom(), StudioSkin.modulate(StudioPalette.SEPARATOR));
                g.fill(getRight() - 3, thumbY, getRight() - 1, thumbY + thumb, StudioSkin.modulate(StudioPalette.SECONDARY));
            }
        }
    }
}
