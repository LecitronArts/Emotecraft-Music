package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static dev.emotecraftmusic.MusicText.tr;

/** Per-player receive-volume controls for players currently in the world. */
final class MutedPlayersScreen extends StudioListPanel {
    private static final int PANEL_WIDTH = 306;
    private static final int ROW_HEIGHT = 24;
    private List<PlayerEntry> players = List.of();
    private int firstRow, rowsTop, rowsBottom;
    private Component status;
    private final java.util.Map<UUID, StudioMotion.Value> switchPositions = new java.util.HashMap<>();

    MutedPlayersScreen(Screen parent, MusicMod music) {
        super(parent, music, tr("emotecraft_music.mute.title"));
    }

    @Override protected void init() {
        super.init();
        span = Math.min(PANEL_WIDTH, width - 40);
        left = (width - span) / 2;
        int panelHeight = Math.min(360, height - 12);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        rowsTop = top + 38;
        rowsBottom = bottom - 40;
        refreshPlayers();
        addRenderableWidget(new StudioActionButton(left, bottom - 29, Math.min(64, span),
                tr("emotecraft_music.studio.back"), false, ignored -> onClose()));
        rebuildRows();
    }

    private List<PlayerEntry> currentPlayers() {
        if (minecraft.level == null || minecraft.player == null) return List.of();
        return minecraft.level.players().stream().filter(player -> player != minecraft.player)
                .map(player -> new PlayerEntry(player.getUUID(), player.getGameProfile().name()))
                .sorted(Comparator.comparing(PlayerEntry::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(entry -> entry.id().toString()))
                .toList();
    }

    private void refreshPlayers() {
        players = currentPlayers();
        firstRow = Math.clamp(firstRow, 0, Math.max(0, players.size() - visibleRows()));
    }

    private int visibleRows() { return Math.max(1, (rowsBottom - rowsTop) / ROW_HEIGHT); }

    private void rebuildRows() {
        int count = Math.min(visibleRows(), Math.max(0, players.size() - firstRow));
        for (int i = 0; i < count; i++) {
            var entry = players.get(firstRow + i);
            int y = rowsTop + i * ROW_HEIGHT;
            boolean muted = music.mutedPlayers().contains(entry.id());
            var position = switchPositions.computeIfAbsent(entry.id(), ignored -> new StudioMotion.Value(muted ? 1 : 0));
            addRenderableWidget(new PlayerRow(left, y, span, entry, muted, position, () -> toggle(entry)));
        }
    }

    private void toggle(PlayerEntry entry) {
        boolean nextMuted = !music.mutedPlayers().contains(entry.id());
        try {
            music.mutedPlayers().set(entry.id(), nextMuted);
            status = null;
        } catch (IOException e) {
            status = tr("emotecraft_music.mute.save_failed");
        }
        rebuildWidgets();
    }

    @Override protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        if (mx < left || mx > left + span || my < rowsTop || my > rowsBottom || players.size() <= visibleRows())
            return super.scrollWindow(mx, my, sx, sy);
        int next = Math.clamp(firstRow + (sy < 0 ? 1 : -1), 0, players.size() - visibleRows());
        if (next != firstRow) {
            firstRow = next;
            rebuildWidgets();
        }
        return true;
    }

    @Override protected void tickWindow() {
        var current = currentPlayers();
        if (!current.equals(players)) {
            players = current;
            firstRow = Math.clamp(firstRow, 0, Math.max(0, players.size() - visibleRows()));
            rebuildWidgets();
        }
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 23, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        if (players.isEmpty()) {
            text(g, tr("emotecraft_music.mute.empty"), left, rowsTop + 18, span,
                    StudioPalette.SECONDARY, StudioNanoVG.BODY);
        } else if (players.size() > visibleRows()) {
            String page = (firstRow + 1) + "–" + Math.min(players.size(), firstRow + visibleRows()) + " / " + players.size();
            text(g, Component.literal(page), left, bottom - 18, span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
        if (status != null) text(g, status, left + 72, bottom - 18, span - 72,
                StudioPalette.SECONDARY, StudioNanoVG.SMALL);
    }

    private record PlayerEntry(UUID id, String name) { }

    private static final class PlayerRow extends Button {
        private final PlayerEntry entry;
        private final boolean muted;
        private final StudioMotion.Value switchPosition;
        private final Runnable toggle;
        private final StudioMotion.Control motion = new StudioMotion.Control();

        PlayerRow(int x, int y, int width, PlayerEntry entry, boolean muted, StudioMotion.Value switchPosition, Runnable toggle) {
            super(x, y, width, ROW_HEIGHT, Component.literal(entry.name() + (muted ? ", muted" : ", audible")),
                    ignored -> toggle.run(), DEFAULT_NARRATION);
            this.entry = entry;
            this.muted = muted;
            this.switchPosition = switchPosition;
            this.toggle = toggle;
        }

        @Override public void onPress(InputWithModifiers event) {
            motion.press();
            toggle.run();
        }

        @Override protected void extractContents(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int x = getX(), y = getY(), width = getWidth();
            StudioSkin.draw(g, "row", x, y, width, getHeight());
            motion.overlay(g, x, y, width, getHeight(), active && isHovered(), active && isFocused());
            var type = StudioNanoVG.get();
            String name = type.fit(StudioTypography.separateScripts(entry.name()), width - 58, StudioNanoVG.BODY);
            type.draw(g, name, x + 10, y + getHeight() / 2f, active ? StudioPalette.LABEL : StudioPalette.TERTIARY,
                    StudioNanoVG.BODY);
            int switchX = x + width - 42, switchY = y + (getHeight() - 14) / 2;
            float position = switchPosition.approach(muted ? 1 : 0, 180_000_000L);
            StudioSkin.draw(g, "slider_track", switchX, switchY, 32, 14);
            StudioSkin.draw(g, "action", switchX, switchY, 32, 14, position);
            int knobX = switchX + 2 + Math.round(position * 14);
            StudioSkin.draw(g, "slider_knob", knobX, switchY + 2, 10, 10);
        }
    }
}
