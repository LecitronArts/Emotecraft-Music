package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;
import static dev.emotecraftmusic.StudioLayout.GAP;

/** Dedicated in-game workspace for SSTV image transfers. */
final class SstvScreen extends StudioListPanel {
    private final SstvPanel panel = new SstvPanel();
    private EditBox link;
    private StudioActionButton loadLink, digitalMode, robotMode;
    private String linkDraft = "";
    private URI imageLink;
    private int linkX, linkWidth, linkY;

    SstvScreen(Screen parent, MusicMod music) {
        super(parent, music, SstvPanel.label("title"));
    }

    @Override protected void init() {
        super.init();
        int panelHeight = Math.min(292, bottom - top);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
        int contentTop = top + 64;
        int contentBottom = bottom - 42;
        panel.mount(minecraft, music, this, left, contentTop, span, contentBottom - contentTop,
                this::addRenderableWidget, this::tooltip);
        var imageVolume = addRenderableWidget(new SstvVolumeSlider(left, top + 35, span));
        tooltip(imageVolume, SstvPanel.label("volume_hint"));
        int modeWidth = Math.min(96, Math.max(1, (span - 2 * GAP) * 3 / 10));
        int robotX = left + span - modeWidth;
        digitalMode = modeButton(robotX - GAP - modeWidth, modeWidth, "digital_mode", "digital_hint",
                SstvTransfer.Mode.DIGITAL);
        robotMode = modeButton(robotX, modeWidth, "robot_mode", "mode", SstvTransfer.Mode.ROBOT36);
        linkY = bottom - 29;
        int backWidth = Math.min(64, span / 4);
        int loadWidth = Math.min(88, span / 3);
        linkX = left + backWidth + 6;
        linkWidth = Math.max(1, span - backWidth - loadWidth - 12);
        button(tr("emotecraft_music.studio.back"), left, linkY, backWidth, this::onClose);
        var hint = SstvPanel.label("online_url");
        link = addRenderableWidget(new EditBox(new StudioInputFont(font), linkX + 8,
                linkY + CONTROL_HEIGHT / 2 - StudioInputFont.CENTER_OFFSET, Math.max(1, linkWidth - 16), 13, hint));
        link.setMaxLength(4096);
        fieldPadding(link, 8);
        link.setBordered(false);
        link.setTextShadow(false);
        link.setTextColor(StudioPalette.LABEL);
        link.setHint(hint.copy().withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        link.setValue(linkDraft);
        loadLink = addRenderableWidget(new StudioActionButton(left + span - loadWidth, linkY, loadWidth,
                SstvPanel.label("online_load"), false, ignored -> submitLink()));
        link.setResponder(value -> {
            linkDraft = value;
            imageLink = SstvTransfer.imageLink(value);
            updateControls();
        });
        updateControls();
    }

    private StudioActionButton modeButton(int x, int width, String labelKey, String hintKey, SstvTransfer.Mode mode) {
        var button = addRenderableWidget(new StudioActionButton(x, top + 9, width,
                SstvPanel.label(labelKey), false, ignored -> {
                    panel.selectMode(mode);
                    updateControls();
                }));
        tooltip(button, SstvPanel.label(hintKey));
        return button;
    }

    @Override protected void tickWindow() {
        panel.update();
        updateControls();
    }

    private void updateControls() {
        boolean canSelect = panel.canEditSend();
        loadLink.active = imageLink != null && canSelect;
        digitalMode.active = robotMode.active = canSelect;
        digitalMode.setChoiceSelected(panel.mode() == SstvTransfer.Mode.DIGITAL);
        robotMode.setChoiceSelected(panel.mode() == SstvTransfer.Mode.ROBOT36);
    }

    private void submitLink() {
        if (loadLink.active) panel.selectOnline(imageLink);
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (link.isFocused() && event.isConfirmation()) {
            submitLink();
            return true;
        }
        return super.handleKey(event);
    }

    @Override public void onFilesDrop(List<Path> paths) { panel.selectDropped(paths); }

    @Override public void removed() {
        panel.close();
        super.removed();
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 19, digitalMode.getX() - left - GAP, StudioPalette.LABEL, StudioNanoVG.SECTION);
        panel.extract(g);
        updateControls();
        StudioSkin.draw(g, link.isFocused() ? "search_focus" : "search", linkX, linkY, linkWidth, CONTROL_HEIGHT);
    }
}
