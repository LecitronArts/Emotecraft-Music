package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.network.chat.Component;

import static dev.emotecraftmusic.MusicText.tr;

final class MusicPreferencesScreen extends StudioWindow {
    private static final String PREFIX = "emotecraft_music.preferences.";
    private final Screen parent;
    private final MusicMod music;
    private int panelLeft, panelTop, panelWidth, panelHeight, contentX, contentWidth;
    private int sliderY, hudY, runtimeY, shortcutY, rowHeight;
    private boolean showShortcutSummary;

    MusicPreferencesScreen(Screen parent, MusicMod music) {
        super(tr(PREFIX + "title"));
        this.parent = parent;
        this.music = music;
    }

    @Override protected void init() {
        panelWidth = Math.min(width - 12, 310);
        panelHeight = Math.min(height - 12, 229);
        panelLeft = (width - panelWidth) / 2;
        panelTop = (height - panelHeight) / 2;
        contentX = panelLeft + 14;
        contentWidth = panelWidth - 28;
        boolean compact = panelHeight < 187;
        sliderY = panelTop + (compact ? 25 : 36);
        hudY = sliderY + StudioLayout.CONTROL_HEIGHT + (compact ? 2 : 5);
        runtimeY = hudY + StudioLayout.CONTROL_HEIGHT + (compact ? 3 : 6);
        shortcutY = runtimeY + StudioLayout.CONTROL_HEIGHT + (compact ? 7 : 13);
        int footerY = panelTop + panelHeight - StudioLayout.CONTROL_HEIGHT - (compact ? 5 : 9);
        rowHeight = Math.min(15, (footerY - shortcutY - 17) / 3);
        showShortcutSummary = rowHeight >= 10;

        addRenderableWidget(new MusicVolumeSlider(music, contentX, sliderY, contentWidth));
        int toggleWidth = Math.min(82, contentWidth / 2);
        addRenderableWidget(new StudioActionButton(contentX + contentWidth - toggleWidth, hudY, toggleWidth,
                visibilityLabel(), false, button -> {
                    MusicControls.hudVisible(!MusicControls.hudVisible());
                    button.setMessage(visibilityLabel());
                }));

        if (runtimeY + StudioLayout.CONTROL_HEIGHT + 3 <= footerY) {
            addRenderableWidget(new StudioActionButton(contentX, runtimeY, contentWidth,
                    tr("emotecraft_music.runtime.title"), false, button -> music.openRuntimeSetup(minecraft, this)));
        }

        int doneWidth = Math.min(78, (contentWidth - 6) / 2);
        addRenderableWidget(new StudioActionButton(contentX, footerY, contentWidth - doneWidth - 6,
                tr(PREFIX + "edit_keys"), false, button -> {
                    MusicControls.flush();
                    minecraft.gui.setScreen(new KeyBindsScreen(this, minecraft.options));
                }));
        addRenderableWidget(new StudioActionButton(contentX + contentWidth - doneWidth, footerY, doneWidth,
                tr("gui.done"), true, button -> onClose()));
    }

    private Component visibilityLabel() {
        return tr(PREFIX + (MusicControls.hudVisible() ? "hud_shown" : "hud_hidden"));
    }

    @Override public void onClose() {
        MusicControls.flush();
        dismiss(() -> minecraft.gui.setScreen(parent));
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, panelLeft, panelTop, panelWidth, panelHeight);
        var type = StudioNanoVG.get();
        String heading = fit(title, contentWidth, StudioNanoVG.TITLE);
        type.draw(g, heading, (width - type.width(heading, StudioNanoVG.TITLE)) / 2f,
                panelTop + (panelHeight < 187 ? 13 : 20), StudioPalette.LABEL, StudioNanoVG.TITLE);
        type.draw(g, fit(tr(PREFIX + "hud"), contentWidth - Math.min(82, contentWidth / 2) - 5, StudioNanoVG.BODY),
                contentX, hudY + StudioLayout.CONTROL_HEIGHT / 2f, StudioPalette.LABEL, StudioNanoVG.BODY);
        if (showShortcutSummary) {
            g.fill(contentX, shortcutY - 6, contentX + contentWidth, shortcutY - 5,
                    StudioSkin.modulate(StudioPalette.SEPARATOR));
            type.draw(g, fit(tr(PREFIX + "shortcuts"), contentWidth, StudioNanoVG.SMALL),
                    contentX, shortcutY, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            drawShortcut(g, "key.emotecraft_music.previous_track", MusicControls.previousKey(), shortcutY + 12);
            drawShortcut(g, "key.emotecraft_music.next_track", MusicControls.nextKey(), shortcutY + 12 + rowHeight);
            drawShortcut(g, "key.emotecraft_music.stop", MusicControls.stopKey(), shortcutY + 12 + 2 * rowHeight);
        }
        extractControls(g, mx, my, delta);
    }

    private void drawShortcut(GuiGraphicsExtractor g, String action, Component key, int y) {
        var type = StudioNanoVG.get();
        String label = fit(tr(action), contentWidth / 2, StudioNanoVG.BODY);
        String binding = fit(key, contentWidth / 2 - 5, StudioNanoVG.BODY);
        type.draw(g, label, contentX, y, StudioPalette.LABEL, StudioNanoVG.BODY);
        type.draw(g, binding, contentX + contentWidth - type.width(binding, StudioNanoVG.BODY),
                y, StudioPalette.SECONDARY, StudioNanoVG.BODY);
    }

    private static String fit(Component text, int width, int size) {
        return StudioNanoVG.get().fit(StudioTypography.separateScripts(text.getString()), width, size);
    }
}
