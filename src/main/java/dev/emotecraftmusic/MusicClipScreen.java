package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

import static dev.emotecraftmusic.MusicText.tr;
import static com.mojang.blaze3d.platform.InputConstants.*;

final class MusicClipScreen extends StudioWindow {
    /** The encoder has already validated the packet budget and cleaned up temporary files. */
    record PreparedClip(Animation animation, long compressedBytes) {
        PreparedClip {
            Objects.requireNonNull(animation);
            if (compressedBytes <= 0 || compressedBytes > MusicTracks.MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Invalid encoded clip size");
            }
        }
    }

    interface Hooks {
        // Called off the client thread. Implementations must honor interruption.
        long durationMillis(TrackSource source) throws IOException, InterruptedException;
        PreparedClip prepare(TrackSource source, AudioClip clip) throws IOException, InterruptedException;

        // Called on the client thread. Start local sound only and return its stop action.
        Runnable preview(PreparedClip prepared) throws IOException;

        // Called on the client thread, after returning to the parent screen.
        void apply(TrackSource source, AudioClip clip, PreparedClip prepared);
    }

    private static final String KEY = "emotecraft_music.clip.";
    private enum Parameter {
        START("start"), END("end"), FADE_IN("fade_in"), FADE_OUT("fade_out");
        final String key;
        Parameter(String key) { this.key = key; }
    }

    private final Screen parent;
    private final TrackSource source;
    private final Hooks hooks;
    private final ClipSlider[] sliders = new ClipSlider[Parameter.values().length];
    private StudioActionButton previewButton, applyButton;
    private long sourceMillis;
    private AudioClip clip;
    private PreparedClip prepared;
    private Thread task;
    private Runnable stopPreview;
    private long previewUntil;
    private Component status = Component.empty();
    private boolean error, closing;

    MusicClipScreen(Screen parent, TrackSource source, Hooks hooks) {
        super(tr(KEY + "title"));
        if (source.kind() != TrackSource.Kind.FILE) throw new IllegalArgumentException("Expected a local file");
        this.parent = parent;
        this.source = source;
        this.hooks = Objects.requireNonNull(hooks);
    }

    @Override protected void init() {
        int left = panelX() + inset();
        int available = panelWidth() - 2 * inset();
        int column = (available - 8) / 2;
        for (Parameter parameter : Parameter.values()) {
            int index = parameter.ordinal();
            int x = left + (index % 2) * (column + 8);
            sliders[index] = addRenderableWidget(new ClipSlider(parameter, x, rowY(index / 2), column));
        }
        int y = panelY() + panelHeight() - 27;
        int button = (available - 12) / 3;
        addRenderableWidget(new StudioActionButton(left, y, button, tr(KEY + "cancel"), false, b -> onClose()));
        previewButton = addRenderableWidget(new StudioActionButton(left + button + 6, y, button,
                tr(KEY + "preview"), false, b -> preview()));
        applyButton = addRenderableWidget(new StudioActionButton(left + 2 * (button + 6), y,
                available - 2 * (button + 6), tr(KEY + "apply"), true, b -> prepare(false)));
        if (clip == null && task == null) probe();
        refresh();
    }

    private int panelWidth() { return Math.min(370, width - 12); }
    private int panelHeight() { return Math.min(226, height - 12); }
    private int panelX() { return (width - panelWidth()) / 2; }
    private int panelY() { return (height - panelHeight()) / 2; }
    private int inset() { return panelWidth() < 240 ? 8 : 16; }
    private int rowY(int row) {
        return panelY() + (row == 0 ? (panelHeight() >= 184 ? 68 : 45) : (panelHeight() >= 184 ? 98 : 73));
    }

    private void probe() {
        request("reading", "read_failed", () -> {
            long duration = hooks.durationMillis(source);
            if (duration <= 0) throw new MusicText.Failure("emotecraft_music.error.empty_track");
            return duration;
        }, duration -> {
            sourceMillis = duration;
            clip = new AudioClip(0, Math.min(sourceMillis, AudioClip.MAX_DURATION_MILLIS), 0, 0);
        });
    }

    private void preview() {
        if (stopPreview != null) {
            stopAudio();
            refresh();
        } else if (clip == null) {
            probe();
        } else {
            prepare(true);
        }
    }

    private void prepare(boolean listen) {
        if (task != null || clip == null || closing) return;
        if (prepared != null) {
            usePrepared(listen);
            return;
        }
        AudioClip selection = clip;
        request("encoding", "encode_failed", () -> Objects.requireNonNull(hooks.prepare(source, selection)), result -> {
            prepared = result;
            usePrepared(listen);
        });
    }

    private void usePrepared(boolean listen) {
        if (listen) {
            try {
                stopPreview = Objects.requireNonNull(hooks.preview(prepared));
                previewUntil = System.nanoTime() + clip.durationMillis() * 1_000_000L;
                status = tr(KEY + "local_preview");
                error = false;
            } catch (IOException | RuntimeException e) {
                status = MusicText.failure(e, tr(KEY + "preview_failed"));
                error = true;
            }
            refresh();
            return;
        }
        AudioClip selection = clip;
        PreparedClip result = prepared;
        close(() -> hooks.apply(source, selection, result));
    }

    private <T> void request(String pending, String failed, Worker<T> worker, Consumer<T> success) {
        if (task != null || closing) return;
        status = tr(KEY + pending);
        error = false;
        var client = minecraft;
        task = Thread.ofVirtual().name("emotecraft-music-clip").unstarted(() -> {
            Thread current = Thread.currentThread();
            try {
                T result = worker.run();
                client.execute(() -> complete(current, () -> {
                    status = Component.empty();
                    success.accept(result);
                }));
            } catch (InterruptedException e) {
                client.execute(() -> complete(current, () -> status = Component.empty()));
            } catch (IOException | RuntimeException e) {
                client.execute(() -> complete(current, () -> {
                    status = MusicText.failure(e, tr(KEY + failed));
                    error = true;
                }));
            }
        });
        task.start();
        refresh();
    }

    private void complete(Thread current, Runnable finish) {
        if (closing || task != current || minecraft.gui.screen() != this) return;
        task = null;
        finish.run();
        refresh();
    }

    private void update(Parameter parameter, long value) {
        if (clip == null || task != null || closing) return;
        long start = clip.startMillis(), end = clip.endMillis();
        long fadeIn = clip.fadeInMillis(), fadeOut = clip.fadeOutMillis();
        switch (parameter) {
            case START -> {
                start = Math.clamp(value, 0, sourceMillis - 1);
                if (start >= end) end = start + 1;
                end = start + Math.min(end - start, AudioClip.MAX_DURATION_MILLIS);
            }
            case END -> {
                end = Math.clamp(value, 1, sourceMillis);
                if (end <= start) start = end - 1;
                start = Math.max(start, end - AudioClip.MAX_DURATION_MILLIS);
            }
            case FADE_IN -> fadeIn = value;
            case FADE_OUT -> fadeOut = value;
        }
        fadeIn = Math.clamp(fadeIn, 0, end - start - Math.min(fadeOut, end - start));
        fadeOut = Math.clamp(fadeOut, 0, end - start - fadeIn);
        AudioClip changed = new AudioClip(start, end, fadeIn, fadeOut);
        if (!changed.equals(clip)) {
            stopAudio();
            clip = changed;
            prepared = null;
            status = Component.empty();
            error = false;
        }
        refresh();
    }

    private void refresh() {
        for (ClipSlider slider : sliders) if (slider != null) slider.refresh();
        if (previewButton == null || applyButton == null) return;
        previewButton.active = task == null && !closing;
        previewButton.setMessage(tr(KEY + (clip == null ? "retry" : stopPreview == null ? "preview" : "stop")));
        applyButton.active = clip != null && task == null && !closing;
    }

    private void stopAudio() {
        Runnable stop = stopPreview;
        stopPreview = null;
        if (stop != null) {
            stop.run();
            status = Component.empty();
        }
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (event.isEscape() && stopPreview != null) {
            stopAudio();
            refresh();
            return true;
        }
        if (event.key() == KEY_SPACE && !(getFocused() instanceof StudioActionButton)) {
            if (previewButton.active) preview();
            return true;
        }
        return super.handleKey(event);
    }

    @Override protected void tickWindow() {
        if (stopPreview != null && System.nanoTime() - previewUntil >= 0) {
            stopAudio();
            refresh();
        }
    }

    private void cancelWork() {
        if (task != null) task.interrupt();
        task = null;
        stopAudio();
    }

    private void close(Runnable after) {
        if (closing) return;
        closing = true;
        cancelWork();
        refresh();
        dismiss(() -> {
            minecraft.gui.setScreen(parent);
            after.run();
        });
    }

    @Override public void added() {
        super.added();
        closing = false;
    }

    @Override public void removed() { cancelWork(); }
    @Override public void onClose() { close(() -> {}); }

    @Override protected StudioBackdrop.Region sidebarRegion(float shift, float alpha) {
        return new StudioBackdrop.Region(panelX(), panelY() + shift, panelWidth(), panelHeight(), alpha);
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = panelX(), y = panelY(), w = panelWidth(), h = panelHeight();
        int left = x + inset(), inner = w - inset() * 2;
        StudioSkin.window(g, x, y, w, h);
        text(g, title.getString(), left, y + 17, inner, StudioNanoVG.TITLE, StudioPalette.LABEL);
        text(g, MusicText.title(source).getString(), left, y + 34, inner, StudioNanoVG.BODY, StudioPalette.SECONDARY);
        if (clip != null && h >= 184) {
            int timelineY = y + 47;
            StudioSkin.draw(g, "slider_track", left, timelineY, inner, 3);
            int startX = (int) Math.round(inner * (clip.startMillis() / (double) sourceMillis));
            int endX = (int) Math.round(inner * (clip.endMillis() / (double) sourceMillis));
            StudioSkin.draw(g, "slider_fill", left + Math.min(inner - 1, startX), timelineY, Math.max(1, endX - startX), 3);
            text(g, time(clip.durationMillis()) + " / " + time(sourceMillis), left, timelineY + 11,
                    inner, StudioNanoVG.SMALL, StudioPalette.SECONDARY);
        }
        int footer = y + h - 34;
        g.fill(left, footer, left + inner, footer + 1, StudioSkin.modulate(StudioPalette.SEPARATOR));
        if (clip != null) {
            long bytes = prepared == null ? clip.estimatedBytes() : prepared.compressedBytes();
            String size = tr(KEY + (prepared == null ? "estimated" : "actual"), kib(bytes),
                    kib(MusicTracks.MAX_FILE_BYTES)).getString();
            text(g, size, left, footer - 24, inner, StudioNanoVG.SMALL, StudioPalette.LABEL);
        }
        int lines = clip == null ? 2 : 1;
        int statusY = footer - 10 - (lines - 1) * 12;
        for (String line : StudioNanoVG.get().wrap(StudioTypography.separateScripts(status.getString()), inner, StudioNanoVG.SMALL, lines)) {
            text(g, line, left, statusY, inner, StudioNanoVG.SMALL, error ? StudioPalette.ERROR : StudioPalette.SECONDARY);
            statusY += 12;
        }
        extractControls(g, mx, my, delta);
    }

    private static void text(GuiGraphicsExtractor g, String text, int x, int y, int width, int size, int ink) {
        var typography = StudioNanoVG.get();
        String fitted = typography.fit(StudioTypography.separateScripts(text), width, size);
        typography.draw(g, fitted, x, y, ink, size);
    }

    private static String time(long millis) {
        return String.format(Locale.ROOT, "%d:%02d.%03d", millis / 60_000, millis / 1000 % 60, millis % 1000);
    }

    private static String kib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1024.0);
    }

    @FunctionalInterface private interface Worker<T> { T run() throws IOException, InterruptedException; }

    private final class ClipSlider extends AbstractSliderButton {
        private final Parameter parameter;
        private final StudioMotion.Control motion = new StudioMotion.Control();

        ClipSlider(Parameter parameter, int x, int y, int width) {
            super(x, y, width, 25, Component.empty(), 0);
            this.parameter = parameter;
        }

        private long min() { return parameter == Parameter.END ? 1 : 0; }

        private long max() {
            if (clip == null) return min();
            return switch (parameter) {
                case START -> sourceMillis - 1;
                case END -> sourceMillis;
                case FADE_IN -> clip.durationMillis() - clip.fadeOutMillis();
                case FADE_OUT -> clip.durationMillis() - clip.fadeInMillis();
            };
        }

        private long selected() {
            if (clip == null) return 0;
            return switch (parameter) {
                case START -> clip.startMillis();
                case END -> clip.endMillis();
                case FADE_IN -> clip.fadeInMillis();
                case FADE_OUT -> clip.fadeOutMillis();
            };
        }

        private void refresh() {
            long span = max() - min();
            active = clip != null && span > 0 && task == null && !closing;
            value = span > 0 ? (selected() - min()) / (double) span : 0;
            updateMessage();
        }

        @Override protected void updateMessage() {
            setMessage(Component.empty().append(tr(KEY + parameter.key)).append(" ")
                    .append(clip == null ? "—" : time(selected())));
        }

        @Override protected void applyValue() {
            update(parameter, min() + Math.round(value * (max() - min())));
        }

        @Override public boolean keyPressed(KeyEvent event) {
            if (!active) return false;
            long step = event.hasShiftDown() ? 1_000 : 100;
            long next = switch (event.key()) {
                case KEY_LEFT, KEY_DOWN -> Math.max(min(), selected() - step);
                case KEY_RIGHT, KEY_UP -> selected() + Math.min(step, max() - selected());
                case KEY_HOME -> min();
                case KEY_END -> max();
                default -> -1;
            };
            if (next < 0) return super.keyPressed(event);
            update(parameter, next);
            return true;
        }

        @Override public void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            int x = getX(), y = getY(), w = getWidth();
            motion.overlay(g, x, y, w, getHeight(), active && isHovered(), isFocused());
            String label = tr(KEY + parameter.key).getString();
            var type = StudioNanoVG.get();
            String amount = clip == null ? "—" : time(selected());
            int amountWidth = (int) Math.ceil(type.width(amount, StudioNanoVG.SMALL));
            text(g, label, x + 4, y + 7, Math.max(0, w - amountWidth - 14), StudioNanoVG.SMALL, StudioPalette.LABEL);
            type.draw(g, amount, x + w - amountWidth - 4, y + 7, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            int start = x + 4, length = w - 8;
            int filled = (int) Math.round(length * value);
            StudioSkin.draw(g, "slider_track", start, y + 17, length, 3);
            if (filled > 0) StudioSkin.draw(g, "slider_fill", start, y + 17, filled, 3);
            if (clip != null) StudioSkin.draw(g, "slider_knob", start + filled - 3, y + 15, 7, 7);
        }
    }
}
