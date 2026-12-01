package dev.emotecraftmusic;

import dev.emotecraftmusic.MusicMod.Playback;
import dev.emotecraftmusic.MusicSeekBar.Seek;
import dev.emotecraftmusic.TimedLyrics.Line;
import java.util.ArrayList;
import java.util.List;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.sounds.SoundManager;

final class SongLyricView extends AbstractWidget {
    private static final int GUTTER = 9;
    private static final int MAIN = 12;
    private static final int TRANSLATION = 9;
    private final TimedLyrics timeline;
    private final boolean timed;
    private final List<Row> rows = new ArrayList<>();
    private final Seek seek;
    private final int contentHeight;
    private Playback playback;
    private long lyricOffset;
    private int current = -1;
    private boolean canSeek;
    private boolean follow;
    private final LyricViewportMotion motion;
    private float displayed;

    SongLyricView(int x, int y, int width, int height, OnlineTrackDetails.Lyrics lyrics, boolean follow, float scroll, Seek seek) {
        super(x, y, width, height, MusicText.tr("emotecraft_music.song.lyrics"));
        timeline = lyrics.timed();
        timed = !timeline.lines().isEmpty();
        this.seek = seek;
        this.follow = follow;
        int cursor = 3;
        List<Line> lines = timed ? timeline.lines() : lyrics.plain().stream().map(text -> new Line(-1, text, "")).toList();

        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            if (!line.text().isBlank()) {
                List<String> main = wrap(line.text(), width - 2 * GUTTER, MAIN);
                List<String> translation = line.translation().isBlank() ? List.of() : wrap(line.translation(), width - 2 * GUTTER, TRANSLATION);
                int rowHeight = 9 + main.size() * 16 + translation.size() * 12;
                rows.add(new Row(i, line.millis(), cursor, rowHeight, main, translation));
                cursor += rowHeight;
            }
        }

        contentHeight = cursor + 3;
        motion = new LyricViewportMotion(scroll, maxScroll());
        displayed = motion.target();
        active = maxScroll() > 0;
    }

    private static List<String> wrap(String text, int width, int size) {
        return StudioNanoVG.get().wrap(StudioTypography.separateScripts(text), Math.max(1, width), size, 40);
    }

    private int maxScroll() {
        return Math.max(0, contentHeight - height);
    }

    float offset() {
        return motion.target();
    }

    boolean following() {
        return follow;
    }

    boolean canJump() {
        return canSeek;
    }

    boolean canFollow() {
        return timed && playback != null;
    }

    void resume() {
        follow = true;
        centerCurrent();
    }

    void update(Playback playback, long lyricOffset, boolean busy) {
        this.lyricOffset = lyricOffset;
        this.playback = playback;
        canSeek = timed && !busy && playback != null && playback.seekable();
        active = canSeek || maxScroll() > 0;
        int next = timed && playback != null && playback.position() >= 0L ? timeline.indexAt(playback.position() + lyricOffset) : -1;
        if (next != current) {
            current = next;
            if (follow) {
                centerCurrent();
            }
        } else if (follow && playback == null) {
            followTo(0.0F);
        }
    }

    private void centerCurrent() {
        if (current < 0) {
            if (playback == null || playback.position() >= 0L) {
                followTo(0.0F);
            }
        } else {
            for (Row row : rows) {
                if (row.index() == current) {
                    center(row);
                    break;
                }
            }
        }
    }

    private void center(Row row) {
        followTo(row.top() - Math.max(0.0F, (height - row.height()) / 2.0F));
    }

    private void followTo(float offset) {
        motion.follow(offset, System.nanoTime(), StudioMotion.reduced());
    }

    boolean scrollBy(double delta) {
        if (!motion.browse(delta, System.nanoTime(), StudioMotion.reduced())) {
            return false;
        }

        follow = false;
        return true;
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (!isFocused()) {
            return false;
        }

        return switch (event.key()) {
            case InputConstants.KEY_PAGEUP -> scrollBy(-Math.max(29, height - 17));
            default -> false;
            case InputConstants.KEY_PAGEDOWN -> scrollBy(Math.max(29, height - 17));
            case InputConstants.KEY_DOWN -> scrollBy(29.0);
            case InputConstants.KEY_UP -> scrollBy(-29.0);
        };
    }

    @Override public void playDownSound(SoundManager manager) {
    }

    @Override public void onClick(MouseButtonEvent event, boolean doubleClick) {
        Row row = rowAt(event.y());
        if (canSeek && row != null) {
            long target = row.millis() - lyricOffset;
            if (target >= 0L && target < playback.duration()) {
                if (seek.apply(playback.revision(), target)) {
                    follow = true;
                    center(row);
                }
            }
        }
    }

    private Row rowAt(double y) {
        double offset = y - getY() + displayed;

        for (Row row : rows) {
            if (offset < row.top()) {
                break;
            }

            if (offset < row.top() + row.height()) {
                return row;
            }
        }

        return null;
    }

    @Override protected void updateWidgetNarration(NarrationElementOutput output) {
        defaultButtonNarrationText(output);
    }

    @Override protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        displayed = motion.position(System.nanoTime(), StudioMotion.reduced());
        int wholeScroll = Math.round(displayed);
        float subpixel = wholeScroll - displayed;
        int y = getY();
        int x = getX() + GUTTER;
        StudioNanoVG type = StudioNanoVG.get();
        Row hover = canSeek && isHovered() ? rowAt(my) : null;
        g.enableScissor(getX(), y, getRight(), getBottom());
        g.pose().pushMatrix();
        g.pose().translate(0.0F, subpixel);

        try {
            for (Row row : rows) {
                int top = y + row.top() - wholeScroll;
                if (!(top + subpixel + row.height() <= y)) {
                    if (top + subpixel >= getBottom()) {
                        break;
                    }

                    boolean selected = row.index() == current;
                    if (selected
                        || row == hover && row.millis() >= lyricOffset && row.millis() - lyricOffset < playback.duration()) {
                        StudioSkin.draw(g, "emphasis", getX() + 2, top, width - 9, row.height(), selected ? 0.9F : 0.45F);
                    }

                    int cy = top + 11;

                    for (String line : row.main()) {
                        drawLine(g, type, line, x, cy, subpixel, selected ? StudioPalette.ACCENT : StudioPalette.LABEL, MAIN);
                        cy += 16;
                    }

                    for (String line : row.translation()) {
                        drawLine(g, type, line, x, cy - 2, subpixel, StudioPalette.SECONDARY, TRANSLATION);
                        cy += 12;
                    }
                }
            }
        } finally {
            g.pose().popMatrix();
            g.disableScissor();
        }

        if (maxScroll() > 0) {
            int thumb = Math.min(height, Math.max(8, height * height / contentHeight));
            int thumbY = y + Math.round((height - thumb) * displayed / maxScroll());
            g.fill(getRight() - 4, thumbY, getRight() - 2, thumbY + thumb, StudioSkin.modulate(StudioPalette.SEPARATOR));
        }

        if (isFocused()) {
            StudioSkin.draw(g, "focus_ring", getX(), y, width, height);
        }
    }

    private void drawLine(GuiGraphicsExtractor g, StudioNanoVG type, String line, int x, int y, float subpixel, int color, int size) {
        float edge = Math.min(y + subpixel - getY(), getBottom() - y - subpixel);
        float opacity = Math.clamp((edge - size * 0.5F) / 7.0F, 0.0F, 1.0F);
        if (opacity > 0.0F) {
            type.draw(g, line, x, y, color & 16777215 | Math.round((color >>> 24) * opacity) << 24, size);
        }
    }

    private record Row(int index, long millis, int top, int height, List<String> main, List<String> translation) {
    }
}
