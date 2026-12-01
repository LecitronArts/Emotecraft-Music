package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.io.IOException;

import static dev.emotecraftmusic.NeteaseAccountScreen.label;

/** Shared visual language for the NetEase search, collection and account surfaces. */
final class NeteaseLibraryView {
    private static final int ART_INSET = 5, ART_GAP = 7, RIGHT_INSET = 7, CHEVRON_SIZE = 13;
    private static final int VIP_WIDTH = 24, VIP_GAP = 6;
    private static final Component VIP = Component.literal("VIP");
    private static final Component PLAYING = MusicText.tr("emotecraft_music.studio.playing");

    private static int artworkSize(int height) { return Math.min(22, height - 3); }
    static int textInset(int height) { return ART_INSET + artworkSize(height) + ART_GAP; }

    static void divider(GuiGraphicsExtractor g, int x, int y, int width, int height) {
        if (width > textInset(height) + RIGHT_INSET)
            g.fill(x + textInset(height), y + height + 1, x + width - RIGHT_INSET, y + height + 2,
                    StudioSkin.modulate(StudioPalette.SEPARATOR));
    }

    record Row(Component title, Component subtitle, boolean vip, TrackSource song, String cover) {
        static Row song(TrackSource song) {
            try {
                var info = NeteaseMusic.trackInfo(song);
                String name = OnlineTrackDetails.field(info, "name");
                String artist = OnlineTrackDetails.field(info, "singer");
                return new Row(name.isBlank() ? MusicText.title(song) : Component.literal(name),
                        artist.isBlank() ? label("unknown_artist") : Component.literal(artist),
                        "1".equals(OnlineTrackDetails.field(info, "fee")), song, "");
            } catch (IOException e) {
                return new Row(MusicText.title(song), Component.empty(), false, song, "");
            }
        }

        static Row playlist(NeteaseMusic.Playlist playlist) {
            return new Row(Component.literal(playlist.name()), label("song_count", playlist.count()), false, null, playlist.cover());
        }

        private int trailingInset(int width, boolean playing, boolean chevron) {
            if (width < 100) return RIGHT_INSET;
            if (playing) return RIGHT_INSET + (int) Math.ceil(measure(PLAYING, StudioNanoVG.SMALL)) + 8;
            return RIGHT_INSET + (chevron ? CHEVRON_SIZE + 6 : 0);
        }

        private boolean showsVip(int available) { return vip && available >= 57; }
        private boolean showsSubtitle(int height) { return height >= 21 && !subtitle.getString().isBlank(); }

        Component overflowHint(int w, int h, boolean playing, boolean chevron) {
            int available = w - trailingInset(w, playing, chevron) - textInset(h);
            boolean vipVisible = showsVip(available);
            if (vipVisible) available -= VIP_WIDTH + VIP_GAP;
            boolean hasSubtitle = !subtitle.getString().isBlank();
            if (measure(title, StudioNanoVG.BODY) <= available
                    && (!hasSubtitle || showsSubtitle(h) && measure(subtitle, StudioNanoVG.SMALL) <= available)
                    && (!vip || vipVisible)) return null;
            var hint = title.copy();
            if (hasSubtitle) hint.append(" · ").append(subtitle);
            if (vip) hint.append(" · ").append(VIP);
            return hint;
        }

        void draw(GuiGraphicsExtractor g, int x, int y, int w, int h, boolean active, boolean playing, boolean chevron) {
            int artwork = artworkSize(h);
            int middle = y + h / 2, start = x + textInset(h);
            if (song == null) StudioTrackArtwork.drawNetease(g, cover, x + ART_INSET, middle - artwork / 2, artwork, false, "rail_library");
            else StudioTrackArtwork.draw(g, song, x + ART_INSET, middle - artwork / 2, artwork, playing);
            int edge = x + w - RIGHT_INSET;
            int right = x + w - trailingInset(w, playing, chevron);
            if (right != edge) {
                if (playing) text(g, PLAYING, right + 8, middle, edge - right - 7, StudioPalette.ACCENT, StudioNanoVG.SMALL);
                else StudioSkin.draw(g, "next", edge - CHEVRON_SIZE, y + (h - CHEVRON_SIZE) / 2,
                        CHEVRON_SIZE, CHEVRON_SIZE, active ? 1 : .48f);
            }
            if (showsVip(right - start)) {
                int badgeX = right - VIP_WIDTH;
                StudioSkin.draw(g, "nav_selected", badgeX, middle - 7, VIP_WIDTH, 14);
                var type = StudioNanoVG.get();
                type.draw(g, VIP.getString(), badgeX + (VIP_WIDTH - measure(VIP, StudioNanoVG.SMALL)) / 2,
                        middle, StudioPalette.ACCENT, StudioNanoVG.SMALL);
                right = badgeX - VIP_GAP;
            }
            boolean twoLines = showsSubtitle(h);
            text(g, title, start, twoLines ? middle - 5 : middle, right - start,
                    active || playing ? StudioPalette.LABEL : StudioPalette.TERTIARY, StudioNanoVG.BODY);
            if (twoLines) text(g, subtitle, start, middle + 6, right - start, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
    }

    static void state(GuiGraphicsExtractor g, int x, int y, int width, int height, String icon,
                      Component title, Component detail, boolean loading, boolean error) {
        if (height < 12 || width < 20) return;
        boolean full = height >= 53 && width >= 100;
        int top = y + Math.max(0, (height - (full ? 42 : 12)) / 2);
        int start = x + (full ? 44 : 4);
        int ink = error ? StudioPalette.ERROR : StudioPalette.LABEL;
        if (full) {
            StudioSkin.draw(g, "nav_selected", x + 4, top + 3, 31, 31);
            if (loading) StudioMotion.activity(g, x + 11, top + 17);
            else StudioSkin.drawTinted(g, icon, x + 10, top + 9, 19, 19, error ? StudioPalette.ERROR : StudioPalette.ACCENT);
        }
        var lines = full ? StudioNanoVG.get().wrap(StudioTypography.separateScripts(detail.getString()),
                width - (start - x) - 3, StudioNanoVG.SMALL, 2) : java.util.List.<String>of();
        int titleY = top + (full ? (lines.isEmpty() ? 18 : 10) : 6);
        text(g, title, start, titleY, width - (start - x) - 3, ink, full ? StudioNanoVG.SECTION : StudioNanoVG.BODY);
        for (int i = 0; i < lines.size(); i++) {
            StudioNanoVG.get().draw(g, lines.get(i), start, top + 25 + 11 * i, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
    }

    static void centeredState(GuiGraphicsExtractor g, int x, int y, int width, int height, String icon,
                              Component title, Component detail, boolean loading, boolean error) {
        if (height < 12 || width < 20) return;
        var type = StudioNanoVG.get();
        boolean full = height >= 38 && width >= 100;
        int textSize = full ? StudioNanoVG.SECTION : StudioNanoVG.BODY;
        int iconSpan = full ? 41 : 0;
        int available = width - iconSpan - 8;
        String heading = type.fit(StudioTypography.separateScripts(title.getString()), available, textSize);
        int maxDetailLines = Math.min(2, Math.max(0, (height - 19) / 11));
        var lines = full && maxDetailLines > 0 && !detail.getString().isBlank()
                ? type.wrap(StudioTypography.separateScripts(detail.getString()), available, StudioNanoVG.SMALL, maxDetailLines)
                : java.util.List.<String>of();
        if (!full && !detail.getString().isBlank()) {
            heading = type.fit(StudioTypography.separateScripts(detail.getString()), available, textSize);
        }
        float textWidth = type.width(heading, textSize);
        for (String line : lines) textWidth = Math.max(textWidth, type.width(line, StudioNanoVG.SMALL));
        int start = x + Math.round((width - iconSpan - textWidth) / 2f);
        int textHeight = 16 + 11 * lines.size();
        int textTop = y + (height - textHeight) / 2;
        int ink = error ? StudioPalette.ERROR : StudioPalette.LABEL;
        if (full) {
            int iconY = y + (height - 31) / 2;
            StudioSkin.draw(g, "nav_selected", start, iconY, 31, 31);
            if (loading) StudioMotion.activity(g, start + 7, iconY + 14);
            else StudioSkin.drawTinted(g, icon, start + 6, iconY + 6, 19, 19, error ? ink : StudioPalette.ACCENT);
        }
        type.draw(g, heading, start + iconSpan, textTop + 8, ink, textSize);
        for (int i = 0; i < lines.size(); i++) {
            type.draw(g, lines.get(i), start + iconSpan, textTop + 21 + i * 11, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
    }

    private static float measure(Component value, int size) {
        return StudioNanoVG.get().width(StudioTypography.separateScripts(value.getString()), size);
    }

    static void text(GuiGraphicsExtractor g, Component value, int x, float y, int width, int color, int size) {
        if (width <= 0) return;
        var type = StudioNanoVG.get();
        type.draw(g, type.fit(StudioTypography.separateScripts(value.getString()), width, size), x, y, color, size);
    }

    private NeteaseLibraryView() {}
}
