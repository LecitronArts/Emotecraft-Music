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
    private final java.util.Map<TrackSource, MusicText.TrackCaption> trackCaptions = new java.util.HashMap<>();
    private final java.util.Map<Long, Component> trackLabels = new java.util.HashMap<>();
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
            music.queue().resetShuffle();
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
        if (shownMode != MusicControls.playbackMode()) refreshMode();
        list.tickDrag();
    }

    boolean empty() { return entries.isEmpty(); }

    boolean cancelDrag() {
        if (list == null || (list.draggedId == NO_ENTRY && !list.bar.dragging())) return false;
        list.cancelDrag();
        return true;
    }

    boolean scroll(double x, double y, double delta) {
        return delta != 0 && list.isMouseOver(x, y) && scroll(delta > 0 ? -1 : 1);
    }

    void extractToolbar(GuiGraphicsExtractor g) {
        var warning = music.queueStorageWarning();
        var status = warning != null ? warning : failure;
        text(g, status != null ? status : label("count", "Tracks in list: %s", entries.size()),
                left + 4, list.getY() - 6, list.getWidth() - 8,
                status != null ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }

    private PlaybackMode shownMode;

    private void refreshMode() {
        shownMode = MusicControls.playbackMode();
        switch (shownMode) {
            case SHUFFLE -> setModeLabel("shuffle", "Shuffle", "Play each list entry once in random order, then stop.");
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
            list.rowMotion.clear();
            list.renderedTops.clear();
            trackLabels.clear();
            trackCaptions.clear();
            if (selectedIndex() < 0) {
                select(entries.isEmpty() ? -1 : Math.clamp(previous, 0, entries.size() - 1), false);
            }
        }
        scroll(0);
        refreshControls();
    }

    private Component trackLabel(PlaybackQueue.Entry entry) {
        return trackLabels.computeIfAbsent(entry.id(), id -> MusicText.listTitle(entry.source()));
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
        private final StudioNavigation.Scrollbar bar = new StudioNavigation.Scrollbar();
        private long draggedId = NO_ENTRY;
        private double pressY, pointerY, grabOffset;
        private float displayedOffset;
        private final StudioMotion.Value scrollMotion = new StudioMotion.Value(offset);
        private final java.util.Map<Long, StudioMotion.Value> rowMotion = new java.util.HashMap<>();
        private final java.util.Map<Integer, Integer> renderedTops = new java.util.HashMap<>();
        private long settlingId = NO_ENTRY;
        private float settlingTop;
        private boolean moved, pointerInColumn;
        private int edgeTicks;

        QueueList(int x, int y, int w, int h) {
            super(x, y, w, h, label("title", "Playback list"));
            displayedOffset = offset;
        }

        int rows() { return height / rowHeight; }

        private int target(double y) {
            return Math.clamp((int) Math.floor((y - rowTop(0)) / rowHeight), 0, entries.size() - 1);
        }

        private int thumbHeight() { return Math.min(height, Math.max(8, height * rows() / entries.size())); }

        private void dragBar(double y) {
            offset = bar.position(y - getY(), height, thumbHeight(), maxOffset());
            scrollMotion.snap(offset);
        }

        @Override public void onClick(MouseButtonEvent event, boolean doubleClick) {
            int index = -1;
            int hitTop = 0;
            if (maxOffset() > 0 && event.x() >= getRight() - 7) {
                int thumb = thumbHeight();
                bar.press(event.y() - getY(), Math.round((height - thumb) * displayedOffset / maxOffset()), thumb);
                dragBar(event.y());
                return;
            }
            for (var row : renderedTops.entrySet()) {
                if (row.getKey() > index && event.y() >= row.getValue() && event.y() < row.getValue() + rowHeight) {
                    index = row.getKey();
                    hitTop = row.getValue();
                }
            }
            if (index < 0) return;
            select(index, false);
            if (event.x() < getX() + GRIP_WIDTH) {
                draggedId = selectedId;
                pressY = pointerY = event.y();
                grabOffset = pointerY - hitTop;
                pointerInColumn = true;
            } else if (doubleClick) {
                playSelected();
            }
        }

        @Override protected void onDrag(MouseButtonEvent event, double dx, double dy) {
            if (bar.dragging()) { dragBar(event.y()); return; }
            if (draggedId == NO_ENTRY) return;
            pointerY = event.y();
            pointerInColumn = event.x() >= getX() && event.x() < getRight();
            moved |= Math.abs(pointerY - pressY) >= 3;
        }

        @Override public void onRelease(MouseButtonEvent event) {
            long id = draggedId;
            boolean drop = moved && isMouseOver(event.x(), event.y()) && id == selectedId
                    && music.queue().entries().equals(entries);
            int destination = drop ? target(event.y()) : -1;
            int origin = drop ? indexOf(id) : -1;
            var before = drop && origin != destination && !StudioMotion.reduced()
                    ? new java.util.HashMap<>(renderedTops) : java.util.Map.<Integer, Integer>of();
            pointerY = event.y();
            cancelDrag();
            if (drop) {
                moveTo(destination);
                // Rebase the neighbors' last drawn coordinates onto their new slots.
                if (selectedIndex() == destination) for (var row : before.entrySet()) {
                    int oldIndex = row.getKey();
                    int newIndex = oldIndex > origin && oldIndex <= destination ? oldIndex - 1
                            : oldIndex < origin && oldIndex >= destination ? oldIndex + 1 : oldIndex;
                    int displacement = row.getValue() - rowTop(newIndex);
                    if (newIndex != oldIndex && displacement != 0)
                        rowMotion.put(entries.get(newIndex).id(), new StudioMotion.Value(displacement));
                }
            }
        }

        private int rowTop(int index) {
            return getY() + index * rowHeight - Math.round(displayedOffset * rowHeight);
        }

        private int floatingTop() {
            return Math.clamp((int) Math.round(pointerY - grabOffset), getY(), getBottom() - rowHeight);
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
            bar.release();
            if (moved && draggedId != NO_ENTRY) {
                settlingId = draggedId;
                settlingTop = floatingTop();
            }
            draggedId = NO_ENTRY;
            moved = pointerInColumn = false;
            edgeTicks = 0;
        }

        @Override public boolean keyPressed(KeyEvent event) {
            if (!active || !isFocused() || entries.isEmpty() || draggedId != NO_ENTRY) return false;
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
                if (index < 0) select(offset, true);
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
                var title = trackLabel(entry);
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
            if (height == 0 || entries.isEmpty()) return;
            renderedTops.clear();
            displayedOffset = Math.clamp(scrollMotion.approach(offset, StudioMotion.LIST_SCROLL), 0, maxOffset());
            boolean dragging = moved && draggedId != NO_ENTRY;
            boolean sliding = dragging && !StudioMotion.reduced();
            if (draggedId != NO_ENTRY) g.requestCursor(CursorTypes.RESIZE_NS);
            int scrollGutter = maxOffset() == 0 ? 0 : 7;
            int rowWidth = width - scrollGutter;
            long playingId = playingRowId(), nextId = music.nextQueueId();
            int origin = dragging ? indexOf(draggedId) : -1;
            int destination = dragging && pointerInColumn ? target(pointerY) : origin;
            int first = Math.max(0, (int) displayedOffset - 1);
            int end = Math.min(entries.size(), (int) displayedOffset + rows() + 2);
            g.enableScissor(getX(), getY(), getX() + rowWidth, getBottom());
            try {
                var visibleMotion = sliding || !rowMotion.isEmpty() || settlingId != NO_ENTRY
                        ? new java.util.HashSet<Long>() : null;
                for (int index = first; index < end; index++) {
                    var entry = entries.get(index);
                    if (sliding && index == origin) continue;
                    int y = rowTop(index);
                    int shift = !sliding ? 0 : index > origin && index <= destination ? -rowHeight
                            : index < origin && index >= destination ? rowHeight : 0;
                    if (shift != 0 || rowMotion.containsKey(entry.id()) || settlingId == entry.id()) {
                        var motion = rowMotion.computeIfAbsent(entry.id(), ignored -> new StudioMotion.Value(0));
                        if (settlingId == entry.id()) motion.snap(settlingTop - y);
                        int displacement = Math.round(motion.approach(shift, StudioMotion.ROW_REORDER));
                        if (displacement != 0 || shift != 0) visibleMotion.add(entry.id());
                        y += displacement;
                    }
                    if (y + rowHeight <= getY() || y >= getBottom()) continue;
                    renderedTops.put(index, y);
                    boolean hover = !dragging && my >= getY() && my < getBottom()
                            && mx >= getX() && mx < getX() + rowWidth && my >= y && my < y + rowHeight;
                    if (hover && draggedId == NO_ENTRY) {
                        g.requestCursor(mx < getX() + GRIP_WIDTH ? CursorTypes.RESIZE_NS : CursorTypes.POINTING_HAND);
                    }
                    drawRow(g, index, y, rowWidth, mx, hover, playingId, nextId);
                }
                if (visibleMotion != null) rowMotion.keySet().retainAll(visibleMotion);
                settlingId = NO_ENTRY;
                if (sliding && origin >= 0) {
                    int y = floatingTop();
                    g.fill(getX(), y + 2, getX() + rowWidth, y + rowHeight, StudioSkin.modulate(0x48000000));
                    drawRow(g, origin, y, rowWidth, getX(), true, playingId, nextId);
                } else if (dragging && destination != origin) {
                    int y = rowTop(destination + (destination > origin ? 1 : 0));
                    g.fill(getX() + 2, y - 1, getX() + rowWidth - 2, y + 1, StudioSkin.modulate(StudioPalette.ACCENT));
                }
            } finally { g.disableScissor(); }
            if (scrollGutter > 0) {
                int thumb = thumbHeight();
                int thumbY = getY() + Math.round((height - thumb) * displayedOffset / maxOffset());
                g.fill(getRight() - 3, getY(), getRight() - 1, getBottom(), StudioSkin.modulate(StudioPalette.SEPARATOR));
                g.fill(getRight() - 3, thumbY, getRight() - 1, thumbY + thumb, StudioSkin.modulate(StudioPalette.SECONDARY));
            }
        }

        private void drawRow(GuiGraphicsExtractor g, int index, int y, int rowWidth, int mx,
                             boolean hover, long playingId, long nextId) {
            var entry = entries.get(index);
            boolean selected = selectedId == entry.id();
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
            int artSize = StudioTrackArtwork.rowSize(rowHeight - 1);
            StudioTrackArtwork.draw(g, entry.source(), getX() + 47, y + (rowHeight - artSize) / 2, artSize, false);
            int titleInset = 47 + artSize + 6;
            var caption = trackCaptions.computeIfAbsent(entry.source(), MusicText::trackCaption);
            StudioTrackArtwork.drawCaption(g, caption, getX() + titleInset, centerY,
                    rowWidth - titleInset - 8 - statusWidth, rowHeight - 1, StudioPalette.LABEL);
        }
    }
}
