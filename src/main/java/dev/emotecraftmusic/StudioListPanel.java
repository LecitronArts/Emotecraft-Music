package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.function.Consumer;

abstract class StudioListPanel extends StudioWindow {
    final Screen parent;
    final MusicMod music;
    int left, top, span, bottom;
    private Thread request;

    StudioListPanel(Screen parent, MusicMod music, Component title) {
        super(title);
        this.parent = parent;
        this.music = music;
    }

    @Override protected void init() {
        span = Math.min(460, width - 40);
        left = (width - span) / 2;
        int panelHeight = Math.min(360, height - 12);
        top = (height - panelHeight) / 2;
        bottom = top + panelHeight;
    }

    Button button(Component label, int x, int y, int w, Runnable action) {
        return addRenderableWidget(new StudioActionButton(x, y, w, label, false, ignored -> action.run()));
    }

    final void confirmAction(Component title, Component detail, Component accept, Runnable action) {
        var client = minecraft;
        client.gui.setScreen(new StudioConfirmation(title, detail, accept, MusicText.tr("gui.cancel"), confirmed -> {
            client.gui.setScreen(this);
            if (confirmed) action.run();
        }, () -> {}));
    }

    boolean loading() { return request != null; }

    <T> void load(Work<T> work, Consumer<T> success, Consumer<Exception> failure) {
        cancelRequest();
        var client = minecraft;
        request = Thread.ofVirtual().unstarted(() -> {
            Thread worker = Thread.currentThread();
            Runnable completed;
            try {
                T value = work.run();
                completed = () -> success.accept(value);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                completed = () -> failure.accept(e);
            } catch (IOException | RuntimeException e) {
                completed = () -> failure.accept(e);
            }
            Runnable apply = completed;
            client.execute(() -> {
                if (client.gui.screen() != this || request != worker) return;
                request = null;
                apply.run();
                if (client.gui.screen() == this) rebuildWidgets();
            });
        });
        request.start();
    }

    final void cancelRequest() {
        if (request != null) request.interrupt();
        request = null;
    }

    @Override public void removed() { cancelRequest(); }
    @Override public void onClose() {
        cancelRequest(); // Invalidate queued completions before the closing animation starts.
        dismiss(() -> minecraft.gui.setScreen(parent));
    }
    @Override protected final void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        StudioSkin.window(g, left - 14, top, span + 28, bottom - top);
        g.fill(left, bottom - 34, left + span, bottom - 33, StudioSkin.modulate(StudioPalette.SEPARATOR));
        extractPanel(g, mx, my, delta);
        extractControls(g, mx, my, delta);
    }

    protected abstract void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta);

    void text(GuiGraphicsExtractor g, Component message, int x, int y, int maxWidth, int color) {
        text(g, message, x, y + 4, maxWidth, color, StudioNanoVG.BODY);
    }

    void text(GuiGraphicsExtractor g, Component message, int x, int centerY, int maxWidth, int color, int size) {
        if (maxWidth <= 0) return;
        var type = StudioNanoVG.get();
        String visible = type.fit(StudioTypography.separateScripts(message.getString()), maxWidth, size);
        type.draw(g, visible, x, centerY, color, size);
    }

    @FunctionalInterface interface Work<T> { T run() throws IOException, InterruptedException; }
}
