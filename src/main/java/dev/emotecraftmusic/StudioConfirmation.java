package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

final class StudioConfirmation extends StudioWindow {
    private final Component detail, accept, cancel;
    private final Consumer<Boolean> decision;
    private final Runnable removed;
    private int left, top, span;

    StudioConfirmation(Component title, Component detail, Component accept, Component cancel,
                       Consumer<Boolean> decision, Runnable removed) {
        super(title);
        this.detail = detail;
        this.accept = accept;
        this.cancel = cancel;
        this.decision = decision;
        this.removed = removed;
    }

    @Override protected void init() {
        span = Math.min(width - 12, 310);
        left = (width - span) / 2;
        top = (height - 148) / 2;
        int buttonWidth = (span - 32 - 8) / 2;
        var safe = addRenderableWidget(new StudioActionButton(left + 16, top + 109, buttonWidth, cancel,
                false, ignored -> onClose()));
        addRenderableWidget(new StudioActionButton(left + 24 + buttonWidth, top + 109, buttonWidth, accept,
                true, ignored -> dismiss(() -> decision.accept(true))));
        if (minecraft.getLastInputType().isKeyboard()) setInitialFocus(safe);
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, left, top, span, 148);
        StudioSkin.draw(g, "group", width / 2 - 15, top + 12, 30, 30);
        StudioSkin.draw(g, "warning", width / 2 - 11, top + 16, 22, 22);
        centered(g, title, top + 55, StudioNanoVG.SECTION, StudioPalette.LABEL);
        centered(g, detail, top + 86, StudioNanoVG.BODY, StudioPalette.SECONDARY);
        extractControls(g, mx, my, delta);
    }

    private void centered(GuiGraphicsExtractor g, Component message, int y, int size, int color) {
        var type = StudioNanoVG.get();
        var lines = type.wrap(StudioTypography.separateScripts(message.getString()), span - 32, size, 2);
        int lineHeight = StudioNanoVG.studioLineHeight(size, 2);
        float center = y - (lines.size() - 1) * lineHeight / 2f;
        for (String line : lines) {
            type.draw(g, line, (width - type.width(line, size)) / 2f, center, color, size);
            center += lineHeight;
        }
    }

    @Override public void onClose() { dismiss(() -> decision.accept(false)); }
    @Override public void removed() { removed.run(); }
}
