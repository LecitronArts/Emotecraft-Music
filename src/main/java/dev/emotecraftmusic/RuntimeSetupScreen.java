package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static dev.emotecraftmusic.MusicText.tr;
import static dev.emotecraftmusic.RuntimeSetup.Phase;
import static dev.emotecraftmusic.RuntimeSetup.Tool;
import static dev.emotecraftmusic.StudioLayout.CONTROL_HEIGHT;

/** Optional runtime discovery and explicit, per-session download consent. */
public final class RuntimeSetupScreen extends StudioWindow {
    private static final int MAX_WIDTH = 348, PADDING = 16, ROW_HEIGHT = 48, LINE_HEIGHT = 11;
    private static final long PROGRESS_EASE = 150_000_000L;
    private final Screen parent; // Null returns to Minecraft's normal screen for the current world state.
    private final RuntimeSetup setup;
    private final Runnable onClosed;
    private final StudioMotion.Value nodeProgress = new StudioMotion.Value(0);
    private final StudioMotion.Value ffmpegProgress = new StudioMotion.Value(0);
    private Snapshot snapshot;
    private StudioActionButton later, rescan, download, retry, done, cancel;
    private boolean cancelRequested, installRequested, closed;
    private List<String> intro = List.of(), consent = List.of();
    private int left, top, span, panelHeight, contentX, contentWidth, bodyTop, bodyBottom, footerY, scroll, maxScroll;

    public RuntimeSetupScreen(Screen parent, RuntimeSetup setup) {
        this(parent, setup, () -> {});
    }

    public RuntimeSetupScreen(Screen parent, RuntimeSetup setup, Runnable onClosed) {
        super(label("title"));
        this.parent = parent;
        this.setup = Objects.requireNonNull(setup);
        this.onClosed = Objects.requireNonNull(onClosed);
    }

    @Override protected void init() {
        snapshot = readStatus();
        if (!snapshot.busy() && (snapshot.node().phase() == Phase.IDLE || snapshot.ffmpeg().phase() == Phase.IDLE)) {
            setup.scan();
            snapshot = readStatus();
        }

        span = Math.min(MAX_WIDTH, Math.max(1, width - 24));
        left = (width - span) / 2;
        int inset = Math.min(PADDING, span / 10);
        contentX = left + inset;
        contentWidth = Math.max(1, span - 2 * inset);
        intro = wrap(label("intro"), contentWidth - 6);
        consent = wrap(label("consent"), contentWidth);
        int gap = 5;
        boolean stacked = contentWidth < 248;
        int buttonRows = stacked ? 2 : 1;
        int footerHeight = inset + buttonRows * CONTROL_HEIGHT + (buttonRows - 1) * gap;
        int fullBodyHeight = intro.size() * LINE_HEIGHT + 9 + 2 * ROW_HEIGHT;
        int consentHeight = consent.size() * LINE_HEIGHT + 9;
        int headerHeight = 34;
        panelHeight = Math.min(Math.max(1, height - 16), headerHeight + fullBodyHeight + consentHeight + footerHeight);
        top = (height - panelHeight) / 2;
        footerY = top + panelHeight - footerHeight;
        bodyTop = top + headerHeight;
        bodyBottom = Math.max(bodyTop, footerY - consentHeight);
        maxScroll = Math.max(0, fullBodyHeight - (bodyBottom - bodyTop));
        scroll = Math.clamp(scroll, 0, maxScroll);

        int leftWidth = stacked ? (contentWidth - gap) / 2 : (contentWidth - 2 * gap) * 28 / 100;
        int middleWidth = stacked ? contentWidth - gap - leftWidth : (contentWidth - 2 * gap) * 31 / 100;
        int primaryX = stacked ? contentX : contentX + leftWidth + middleWidth + 2 * gap;
        int primaryWidth = contentX + contentWidth - primaryX;
        int primaryY = stacked ? footerY + CONTROL_HEIGHT + gap : footerY;
        later = button(contentX, footerY, leftWidth, "later", false, this::leave);
        rescan = button(contentX + leftWidth + gap, footerY, middleWidth, "rescan", false, this::rescan);
        download = button(primaryX, primaryY, primaryWidth, "download", true, this::download);
        retry = button(primaryX, primaryY, primaryWidth, "retry", true, this::download);
        done = button(primaryX, primaryY, primaryWidth, "done", true, this::leave);
        cancel = button(contentX + leftWidth + gap, footerY, middleWidth, "cancel", false, this::cancelWork);
        updateControls(false);
    }

    private StudioActionButton button(int x, int y, int width, String key, boolean primary, Runnable action) {
        return addRenderableWidget(new StudioActionButton(x, y, Math.max(1, width), label(key), primary, ignored -> action.run()));
    }

    @Override protected void setInitialFocus() { focusSafeAction(); }

    private void focusSafeAction() {
        if (later.active) setInitialFocus(later);
        else if (done.active) setInitialFocus(done);
        else if (cancel.active) setInitialFocus(cancel);
        else clearFocus();
    }

    @Override protected void tickWindow() { refresh(); }

    private void refresh() {
        Snapshot previous = snapshot;
        boolean wasCancelling = cancelRequested;
        snapshot = readStatus();
        if (!snapshot.busy()) {
            cancelRequested = false;
            installRequested = false;
        }
        updateControls(true);
        if (!snapshot.sameNarration(previous) || wasCancelling != cancelRequested) scheduleNarration();
    }

    private void updateControls(boolean preserveFocus) {
        boolean busy = snapshot.busy();
        boolean offerDownload = !busy && snapshot.canInstall();
        boolean showRetry = snapshot.retryable();
        boolean wasFocused = getFocused() != null;
        setAvailable(later, !snapshot.ready() && (!busy || !installRequested && !snapshot.installing()) && !cancelRequested);
        setAvailable(rescan, !busy);
        setAvailable(download, offerDownload && !showRetry);
        setAvailable(retry, offerDownload && showRetry);
        setAvailable(done, !busy && snapshot.ready());
        cancel.visible = busy;
        cancel.active = busy && !cancelRequested;
        cancel.setMessage(label(cancelRequested ? "cancelling" : "cancel"));
        if (preserveFocus && (wasFocused || minecraft.getLastInputType().isKeyboard())
                && (!(getFocused() instanceof StudioActionButton button) || !button.active)) {
            // A repeated click or Enter on Download must not become a Cancel action.
            if (installRequested && cancel.active) clearFocus();
            else focusSafeAction();
        }
    }

    private static void setAvailable(StudioActionButton button, boolean available) {
        button.visible = available;
        button.active = available;
    }

    private void rescan() {
        if (readStatus().busy()) return;
        setup.scan();
        refresh();
    }

    private void download() {
        Snapshot current = readStatus();
        if (current.busy() || !current.canInstall()) return;
        installRequested = true;
        setup.installMissing();
        refresh();
    }

    private void cancelWork() {
        if (cancelRequested || !readStatus().busy()) return;
        cancelRequested = true;
        setup.cancel();
        refresh();
        scheduleNarration();
    }

    @Override public void onClose() {
        if (cancelRequested || readStatus().busy()) cancelWork();
        else leave();
    }

    private void leave() {
        Snapshot latest = readStatus();
        if (cancelRequested || latest.installing() || (installRequested && latest.busy())) return;
        dismiss(() -> {
            if (closed) return;
            closed = true;
            try {
                onClosed.run();
            } finally {
                minecraft.gui.setScreen(parent);
            }
        });
    }

    @Override protected boolean scrollWindow(double mx, double my, double sx, double sy) {
        if (maxScroll > 0 && mx >= left && mx < left + span && my >= bodyTop && my < bodyBottom && sy != 0) {
            scrollBy((int) Math.copySign(Math.max(LINE_HEIGHT, Math.abs(sy) * 2 * LINE_HEIGHT), -sy));
            return true;
        }
        return super.scrollWindow(mx, my, sx, sy);
    }

    @Override protected boolean handleKey(KeyEvent event) {
        if (maxScroll > 0 && (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN)) {
            int page = Math.max(LINE_HEIGHT, bodyBottom - bodyTop - LINE_HEIGHT);
            scrollBy(event.key() == InputConstants.KEY_PAGEUP ? -page : page);
            return true;
        }
        return super.handleKey(event);
    }

    private void scrollBy(int amount) { scroll = Math.clamp(scroll + amount, 0, maxScroll); }

    @Override protected void extractBaseBackground(GuiGraphicsExtractor g, float delta) {
        if (parent instanceof TitleScreen) {
            extractPanorama(g, delta);
            g.fill(0, 0, width, height, 0x8C10151D);
        }
    }

    @Override protected void extractWindow(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        StudioSkin.window(g, left, top, span, panelHeight);
        draw(g, title.getString(), contentX, top + 19, contentWidth, StudioPalette.LABEL, StudioNanoVG.TITLE);
        if (bodyBottom > bodyTop) {
            int rowWidth = contentWidth - (maxScroll > 0 ? 8 : 0);
            g.enableScissor(contentX, bodyTop, contentX + contentWidth, bodyBottom);
            try {
                int y = bodyTop + 5 - scroll;
                lines(g, intro, contentX, y, rowWidth, StudioPalette.SECONDARY);
                y += intro.size() * LINE_HEIGHT + 4;
                row(g, Tool.NODE, snapshot.node(), nodeProgress, y, rowWidth);
                row(g, Tool.FFMPEG, snapshot.ffmpeg(), ffmpegProgress, y + ROW_HEIGHT, rowWidth);
            } finally {
                g.disableScissor();
            }
            if (maxScroll > 0) drawScrollThumb(g);
        }
        rule(g, contentX, bodyBottom, contentWidth, StudioPalette.SEPARATOR);
        lines(g, consent, contentX, bodyBottom + 8, contentWidth, StudioPalette.SECONDARY);
        extractControls(g, mouseX, mouseY, delta);
    }

    private void row(GuiGraphicsExtractor g, Tool tool, RuntimeSetup.Item item, StudioMotion.Value motion, int y, int w) {
        int phaseWidth = w / 2;
        Component stage = stage(item);
        int ink = item.phase() == Phase.FAILED ? StudioPalette.ERROR : StudioPalette.SECONDARY;
        draw(g, name(tool).getString(), contentX, y + 10, w - phaseWidth - 6, StudioPalette.LABEL, StudioNanoVG.SECTION);
        drawRight(g, stage.getString(), contentX + w, y + 10, phaseWidth, ink);
        Component explanation = explanation(tool, item);
        if (explanation != null) draw(g, explanation.getString(), contentX, y + 24, w, ink, StudioNanoVG.BODY);

        if (determinate(item) && !cancelRequested) {
            double fraction = fraction(item);
            drawRight(g, label("transfer", mib(Math.min(item.received(), item.total())), mib(item.total()), percent(item)).getString(),
                    contentX + w, y + 24, w, StudioPalette.SECONDARY);
            int fill = Math.round(w * motion.approach((float) fraction, PROGRESS_EASE));
            g.fill(contentX, y + 34, contentX + w, y + 37, StudioSkin.modulate(StudioPalette.SEPARATOR));
            if (fill > 0) g.fill(contentX, y + 34, contentX + fill, y + 37, StudioSkin.modulate(StudioPalette.ACCENT));
        } else {
            motion.snap(0);
            if (busy(item.phase()) && !cancelRequested) StudioMotion.activity(g, contentX + w - 16, y + 33);
        }
        if (tool == Tool.NODE) rule(g, contentX, y + ROW_HEIGHT - 1, w, StudioPalette.SEPARATOR);
    }

    private void drawScrollThumb(GuiGraphicsExtractor g) {
        int viewport = bodyBottom - bodyTop;
        int thumb = Math.min(viewport, Math.max(8, viewport * viewport / (viewport + maxScroll)));
        int start = bodyTop + Math.round((viewport - thumb) * (scroll / (float) maxScroll));
        int x = contentX + contentWidth - 2;
        g.fill(x, bodyTop, x + 2, bodyBottom, StudioSkin.modulate(StudioPalette.SEPARATOR));
        g.fill(x, start, x + 2, start + thumb, StudioSkin.modulate(StudioPalette.TERTIARY));
    }

    private Component stage(RuntimeSetup.Item item) {
        if (cancelRequested && busy(item.phase())) return label("cancelling");
        return label("phase." + item.phase().name().toLowerCase(Locale.ROOT));
    }

    private static Component explanation(Tool tool, RuntimeSetup.Item item) {
        return switch (item.phase()) {
            case DOWNLOADING -> determinate(item) ? null : label("transfer_unknown", mib(Math.max(0, item.received())));
            case UNSUPPORTED -> label("unsupported_hint");
            case FAILED -> label(switch (Objects.toString(item.detail(), "")) {
                case "download_size", "archive_integrity", "archive_entry", "binary_integrity", "incompatible_binary" -> "failure_integrity";
                case "unsafe_runtime_directory", "local_io" -> "failure_local";
                default -> "failure";
            });
            default -> label(tool == Tool.NODE ? "node_usage" : "ffmpeg_usage");
        };
    }

    private static void rule(GuiGraphicsExtractor g, int x, int y, int width, int color) {
        g.fill(x, y, x + width, y + 1, StudioSkin.modulate(color));
    }

    private List<String> wrap(Component value, int maxWidth) {
        return font.getSplitter().splitLines(value, Math.max(1, maxWidth), Style.EMPTY).stream()
                .map(line -> line.getString()).toList();
    }

    private static void lines(GuiGraphicsExtractor g, List<String> values, int x, int y, int w, int color) {
        for (String value : values) {
            draw(g, value, x, y, w, color, StudioNanoVG.BODY);
            y += LINE_HEIGHT;
        }
    }

    private static void draw(GuiGraphicsExtractor g, String value, int x, int y, int w, int color, int size) {
        if (w <= 0) return;
        var text = StudioNanoVG.get();
        text.draw(g, text.fit(StudioTypography.separateScripts(value), w, size), x, y, color, size);
    }

    private static void drawRight(GuiGraphicsExtractor g, String value, int right, int y, int w, int color) {
        if (w <= 0) return;
        var text = StudioNanoVG.get();
        String fitted = text.fit(StudioTypography.separateScripts(value), w, StudioNanoVG.BODY);
        text.draw(g, fitted, right - text.width(fitted, StudioNanoVG.BODY), y, color, StudioNanoVG.BODY);
    }

    @Override protected void updateNarrationState(NarrationElementOutput output) {
        super.updateNarrationState(output);
        if (snapshot == null) return;
        // Vanilla puts the focused button title at depth 1; keep task and tool updates separate.
        var content = output.nest().nest();
        content.add(NarratedElementType.TITLE, label("intro"), label("consent"));
        var node = content.nest();
        node.add(NarratedElementType.TITLE, narration(Tool.NODE, snapshot.node()));
        node.nest().add(NarratedElementType.TITLE, narration(Tool.FFMPEG, snapshot.ffmpeg()));
    }

    private Component narration(Tool tool, RuntimeSetup.Item item) {
        Component status = stage(item);
        if (determinate(item) && !cancelRequested) status = label("narrate_progress", status, milestone(item));
        var result = label("narrate_tool", name(tool), status);
        if (item.phase() == Phase.FAILED || item.phase() == Phase.UNSUPPORTED) result.append(" ").append(explanation(tool, item));
        return result;
    }

    private Snapshot readStatus() { return new Snapshot(setup.status(Tool.NODE), setup.status(Tool.FFMPEG), setup.busy()); }
    private static MutableComponent label(String key, Object... args) { return tr("emotecraft_music.runtime." + key, args); }
    private static Component name(Tool tool) { return label(tool == Tool.NODE ? "node" : "ffmpeg"); }
    private static String mib(long bytes) { return String.format(Locale.ROOT, "%.1f", bytes / 1048576.0); }
    private static boolean determinate(RuntimeSetup.Item item) { return item.phase() == Phase.DOWNLOADING && item.total() > 0 && item.received() >= 0; }
    private static double fraction(RuntimeSetup.Item item) { return Math.clamp(item.received() / (double) item.total(), 0, 1); }
    private static int percent(RuntimeSetup.Item item) { return (int) (fraction(item) * 100); }
    private static int milestone(RuntimeSetup.Item item) { return determinate(item) ? percent(item) / 25 * 25 : -1; }

    private static boolean busy(Phase phase) { return phase == Phase.SCANNING || installing(phase); }
    private static boolean installing(Phase phase) { return phase == Phase.DOWNLOADING || phase == Phase.VERIFYING || phase == Phase.INSTALLING; }
    private static boolean retryable(Phase phase) { return phase == Phase.FAILED || phase == Phase.CANCELLED; }
    private static boolean installable(Phase phase) { return phase == Phase.MISSING || retryable(phase); }

    private record Snapshot(RuntimeSetup.Item node, RuntimeSetup.Item ffmpeg, boolean busy) {
        boolean installing() { return RuntimeSetupScreen.installing(node.phase()) || RuntimeSetupScreen.installing(ffmpeg.phase()); }
        boolean ready() { return node.phase() == Phase.READY && ffmpeg.phase() == Phase.READY; }
        boolean canInstall() { return installable(node.phase()) || installable(ffmpeg.phase()); }
        boolean retryable() { return RuntimeSetupScreen.retryable(node.phase()) || RuntimeSetupScreen.retryable(ffmpeg.phase()); }
        boolean sameNarration(Snapshot previous) {
            return node.phase() == previous.node.phase() && ffmpeg.phase() == previous.ffmpeg.phase()
                    && milestone(node) == milestone(previous.node) && milestone(ffmpeg) == milestone(previous.ffmpeg);
        }
    }
}
