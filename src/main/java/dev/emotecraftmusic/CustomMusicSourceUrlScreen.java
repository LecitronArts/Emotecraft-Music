package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.net.URI;
import java.util.function.Consumer;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

final class CustomMusicSourceUrlScreen extends StudioWindow {
    private static final int KEY_ENTER = 257, KEY_KP_ENTER = 335;
    private final CustomMusicSourceScreen parent;
    private final Consumer<String> importUrl;
    private EditBox url;
    private StudioActionButton submit;
    private String draft = "";
    private int left, top, span;

    CustomMusicSourceUrlScreen(CustomMusicSourceScreen parent, Consumer<String> importUrl) {
        super(label("import_online"));
        this.parent = parent;
        this.importUrl = importUrl;
    }

    @Override protected void init() {
        span = Math.min(width - 12, 400);
        left = (width - span) / 2;
        top = (height - 114) / 2;
        int fieldY = top + 39;
        url = addRenderableWidget(new EditBox(new StudioInputFont(font), left + 21,
                fieldY + CONTROL_HEIGHT / 2 - StudioInputFont.CENTER_OFFSET, Math.max(1, span - 42), 13, label("import_url")));
        url.setMaxLength(4096);
        url.setBordered(false);
        url.setTextShadow(false);
        url.setTextColor(StudioPalette.LABEL);
        url.setHint(label("import_url").copy().withStyle(style -> style.withColor(StudioPalette.SECONDARY)));
        url.setValue(draft);
        addRenderableWidget(new StudioActionButton(left + span - 184, top + 78, 80,
                tr("emotecraft_music.studio.cancel"), false, ignored -> onClose()));
        submit = addRenderableWidget(new StudioActionButton(left + span - 97, top + 78, 85,
                label("import_submit"), true, ignored -> submit()));
        url.setResponder(value -> { draft = value; submit.active = valid(value); });
        submit.active = valid(draft);
        setInitialFocus(url);
    }

    private static Component label(String key) { return tr("emotecraft_music.source." + key); }

    private static boolean valid(String address) {
        try {
            URI uri = URI.create(address.strip());
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException e) { return false; }
    }

    private void submit() {
        if (valid(draft)) dismiss(() -> importUrl.accept(draft.strip()));
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (url.isFocused() && (event.key() == KEY_ENTER || event.key() == KEY_KP_ENTER)) {
            submit();
            return true;
        }
        return super.handleKey(event);
    }

    @Override protected void extractWindow(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        StudioSkin.window(graphics, left, top, span, 114);
        CustomMusicSourceScreen.text(graphics, title, left + 12, top + 21, span - 24, StudioPalette.LABEL, StudioNanoVG.TITLE);
        StudioSkin.draw(graphics, url.isFocused() ? "search_focus" : "search", left + 12, top + 39, span - 24, CONTROL_HEIGHT);
        extractControls(graphics, mouseX, mouseY, delta);
    }

    @Override public void onClose() { dismiss(() -> minecraft.gui.setScreen(parent)); }
}
