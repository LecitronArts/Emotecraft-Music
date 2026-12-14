package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Studio controls for transmitting an image and inspecting receptions from multiple sources. */
final class SstvPanel {
    private static final String FILE_PATTERNS = "*.png;*.jpg;*.jpeg;*.bmp;*.gif;*.wbmp;*.tif;*.tiff";
    private static final int GAP = 6, PAD = 7, BAR_HEIGHT = 3;
    private static final int VIEW_BACKGROUND = 0xff242934;
    private final StudioMotion.Value sendProgress = new StudioMotion.Value(0);
    private final StudioMotion.Value receiveProgress = new StudioMotion.Value(0);
    private final StudioMotion.Value receiveReveal = new StudioMotion.Value(0);
    private Minecraft client;
    private MusicMod music;
    private SstvScreen screen;
    private StudioActionButton choose, transmit, cancel, save, clear, history, previousSource, nextSource;
    private long selectedReceiveId;
    private final SstvImage outgoingImage = new SstvImage("sstv_selected");
    private final SstvImage incomingImage = new SstvImage("sstv_studio_received");
    private PreviewSource source;
    private Component pendingStatus;
    private SstvTransfer.Preview preview;
    private SstvTransfer.Mode mode = SstvTransfer.Mode.DIGITAL;
    private Thread previewTask;
    private long previewRevision;
    private boolean previewPending;
    private int[] uploadedPreview;
    private int uploadedPreviewRows;
    private int[] uploadedReceivePixels;
    private int uploadedReceiveRows;
    private Component message;
    private boolean error, picking, sending, sentSelection;
    private long saveResultId;
    private Component saveResult;
    private boolean saveFailed;
    private long receiveId = Long.MIN_VALUE;
    private int x, y, height, sendWidth, receiveX, receiveWidth;

    void mount(Minecraft client, MusicMod music, SstvScreen screen, int x, int y, int width, int height,
               Consumer<AbstractWidget> add, BiConsumer<AbstractWidget, Component> tooltip) {
        this.client = client;
        this.music = music;
        this.screen = screen;
        this.x = x;
        this.y = y;
        this.height = Math.max(1, height);
        sendWidth = (width - GAP) * 46 / 100;
        receiveX = x + sendWidth + GAP;
        receiveWidth = width - sendWidth - GAP;
        int footer = y + this.height - StudioLayout.CONTROL_HEIGHT - PAD;
        int buttonGap = 3;
        int half = (sendWidth - 2 * PAD - buttonGap) / 2;
        choose = new StudioActionButton(x + PAD, footer, half, label("choose"), false, ignored -> choose());
        int actionX = x + PAD + half + buttonGap;
        int actionWidth = x + sendWidth - PAD - actionX;
        transmit = new StudioActionButton(actionX, footer, actionWidth, label("send"), true, ignored -> send());
        cancel = new StudioActionButton(actionX, footer, actionWidth, label("cancel"), false, ignored -> cancel());
        int receiveButtonWidth = Math.min(66, (receiveWidth - 2 * PAD - 2 * buttonGap) / 3);
        int clearX = receiveX + receiveWidth - PAD - receiveButtonWidth;
        save = new StudioActionButton(clearX - buttonGap - receiveButtonWidth, footer, receiveButtonWidth,
                label("save"), true, ignored -> save());
        clear = new StudioActionButton(clearX, footer, receiveButtonWidth,
                label("clear"), false, ignored -> {
                    var reception = selectedReception(SstvTransfer.snapshot());
                    if (reception != null) SstvTransfer.clearReceived(reception.id());
                    screen.setFocused(choose);
                    update();
                });
        history = new StudioActionButton(receiveX + PAD, footer, receiveButtonWidth,
                label("history"), false, ignored -> client.gui.setScreen(new SstvHistoryScreen(screen, music)));
        for (var button : List.of(choose, transmit, cancel, history, save, clear)) {
            add.accept(button);
            tooltip.accept(button, button == save ? label("save_hint") : button.getMessage());
        }
        previousSource = new StudioActionButton(receiveX + PAD, y + 20, 24, Component.literal("<"), false,
                ignored -> changeSource(-1));
        nextSource = new StudioActionButton(receiveX + receiveWidth - PAD - 24, y + 20, 24, Component.literal(">"), false,
                ignored -> changeSource(1));
        add.accept(previousSource);
        add.accept(nextSource);
        tooltip.accept(previousSource, label("previous_source"));
        tooltip.accept(nextSource, label("next_source"));
        update();
    }

    private SstvTransfer.Reception selectedReception(SstvTransfer.Snapshot snapshot) {
        for (var reception : snapshot.receptions()) {
            if (reception.id() == selectedReceiveId) return reception;
        }
        var reception = snapshot.receive();
        selectedReceiveId = reception == null ? 0 : reception.id();
        return reception;
    }

    private void changeSource(int direction) {
        var snapshot = SstvTransfer.snapshot();
        var reception = selectedReception(snapshot);
        if (reception == null) return;
        int index = snapshot.receptions().indexOf(reception);
        selectedReceiveId = snapshot.receptions().get(Math.floorMod(index + direction, snapshot.receptions().size())).id();
        update(snapshot);
    }

    void update() { update(SstvTransfer.snapshot()); }

    private void update(SstvTransfer.Snapshot snapshot) {
        boolean busy = active(snapshot.send());
        choose.active = !busy && !picking;
        transmit.visible = !busy;
        transmit.active = preview != null && !picking && !busy;
        cancel.active = cancel.visible = busy;
        if (screen.getFocused() == transmit && busy) screen.setFocused(cancel);
        else if (screen.getFocused() == cancel && !busy) screen.setFocused(transmit.active ? transmit : choose);
        var reception = selectedReception(snapshot);
        previousSource.active = nextSource.active = snapshot.receptions().size() > 1;
        previousSource.visible = nextSource.visible = previousSource.active;
        clear.active = clear.visible = reception != null && terminal(reception);
        save.visible = clear.visible;
        save.active = reception != null && reception.complete() && !SstvHistory.CLIENT.saving(reception.id());
        if ((!save.visible && screen.getFocused() == save) || (!clear.visible && screen.getFocused() == clear)) {
            screen.setFocused(choose);
        }
        if (!previousSource.visible && (screen.getFocused() == previousSource || screen.getFocused() == nextSource)) {
            screen.setFocused(choose);
        }
    }

    boolean canEditSend() { return !active(SstvTransfer.snapshot().send()) && !picking; }

    SstvTransfer.Mode mode() { return mode; }

    void selectMode(SstvTransfer.Mode selectedMode) {
        if (mode == selectedMode || !canEditSend()) return;
        mode = selectedMode;
        if (source != null) preparePreview(source);
        else setMessage(null, false);
    }

    void selectDropped(List<Path> files) {
        if (!choose.active) return;
        if (files.size() == 1) select(files.getFirst());
        else setMessage(label("one_file"), true);
    }

    private void choose() {
        if (!choose.active) return;
        picking = true;
        update();
        var labels = new LocalFilePicker.Labels(label("choose_title").getString(), label("images").getString(),
                MusicText.tr("emotecraft_music.picker.all").getString());
        try {
            LocalFilePicker.choose(labels, FILE_PATTERNS, (file, failed) -> client.execute(() -> {
                picking = false;
                if (client.gui.screen() == screen) {
                    if (failed) setMessage(label("picker_failed"), true);
                    else if (file != null && !active(SstvTransfer.snapshot().send())) select(file.toPath());
                    update();
                }
            }));
        } catch (RuntimeException | LinkageError failure) {
            picking = false;
            setMessage(label("picker_failed"), true);
            update();
        }
    }

    private void select(Path file) {
        if (!Files.isRegularFile(file)) {
            setMessage(label("invalid_file"), true);
            return;
        }
        preparePreview(new PreviewSource(file.getFileName().toString(), "preview_loading", "preview_failed",
                selectedMode -> SstvTransfer.preview(file, music.sstvFfmpeg(), music.sstvTracks(), selectedMode)));
    }

    void selectOnline(URI uri) {
        if (!canEditSend()) return;
        preparePreview(new PreviewSource(label("online_image").getString(), "online_loading", "online_failed",
                selectedMode -> SstvTransfer.preview(uri, music.sstvFfmpeg(), music.sstvTracks(), selectedMode)));
    }

    @FunctionalInterface
    private interface PreviewWork {
        SstvTransfer.Preview run(SstvTransfer.Mode mode) throws IOException, InterruptedException;
    }

    private record PreviewSource(String name, String loadingKey, String failedKey, PreviewWork work) {}

    private void preparePreview(PreviewSource requestedSource) {
        source = requestedSource;
        var selectedMode = mode;
        pendingStatus = label(requestedSource.loadingKey());
        sentSelection = false;
        preview = null;
        previewPending = true;
        long revision = ++previewRevision;
        setMessage(null, false);
        update();
        if (previewTask != null) previewTask.interrupt();
        previewTask = Thread.ofVirtual().name("emusic-sstv-preview").start(() -> {
            SstvTransfer.Preview effect;
            try {
                effect = requestedSource.work().run(selectedMode);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                effect = null;
            } catch (IOException | RuntimeException failure) {
                effect = null;
            }
            var result = effect;
            client.execute(() -> {
                if (revision != previewRevision) return;
                previewTask = null;
                previewPending = false;
                preview = result;
                if (result == null) setMessage(label(requestedSource.failedKey()), true);
                if (client.gui.screen() == screen) update();
            });
        });
    }

    private void send() {
        if (preview == null || picking || active(SstvTransfer.snapshot().send())) return;
        setMessage(null, false);
        sentSelection = SstvTransfer.send(music, client, source.name(), preview, (result, failed) -> client.execute(() -> {
            setMessage(result, failed);
            update();
        })) != 0;
        update();
    }

    private void cancel() {
        SstvTransfer.cancelSend(client, (result, failed) -> client.execute(() -> {
            setMessage(result, failed);
            update();
        }));
    }

    private void save() {
        var reception = selectedReception(SstvTransfer.snapshot());
        if (reception == null || !reception.complete()) return;
        SstvHistory.CLIENT.save(client, reception, success -> {
            saveResultId = reception.id();
            saveFailed = !success;
            saveResult = label(success ? "saved" : "save_failed");
            if (client.gui.screen() == screen) update();
        });
        update();
    }

    void close() {
        if (client != null) {
            outgoingImage.release(client);
            incomingImage.release(client);
        }
        uploadedReceivePixels = null;
        receiveId = Long.MIN_VALUE;
        uploadedPreview = null;
        if (previewTask != null) {
            previewTask.interrupt();
            previewTask = null;
            previewRevision++;
            previewPending = false;
            source = null;
        }
    }

    private static boolean active(SstvTransfer.Transmission transmission) {
        return transmission != null && transmission.active();
    }

    private void setMessage(Component message, boolean error) {
        this.message = message;
        this.error = error;
    }

    void extract(GuiGraphicsExtractor g) {
        var snapshot = SstvTransfer.snapshot();
        update(snapshot);
        StudioSkin.draw(g, "group", x, y, sendWidth, height);
        StudioSkin.draw(g, "group", receiveX, y, receiveWidth, height);
        extractSend(g, snapshot.send());
        extractReceive(g, selectedReception(snapshot));
        if (snapshot.receptions().size() > 1) {
            int index = snapshot.receptions().indexOf(selectedReception(snapshot)) + 1;
            centerText(g, label("source_position", index, snapshot.receptions().size()),
                    receiveX + PAD + 25, y + 31, receiveWidth - 2 * PAD - 50, StudioPalette.SECONDARY);
        }
    }

    private void extractSend(GuiGraphicsExtractor g, SstvTransfer.Transmission transmission) {
        int left = x + PAD, width = sendWidth - 2 * PAD;
        int footer = choose.getY();
        boolean active = active(transmission);
        if (active != sending) sendProgress.snap(0);
        sending = active;
        float progress = active ? unit((float) transmission.progress()) : 0;
        text(g, label("tx"), left, y + 11, StudioPalette.LABEL, width - (active ? 32 : 0), StudioNanoVG.BODY);
        if (active) rightText(g, percent(progress), left + width, y + 11, StudioPalette.ACCENT);
        int statusY = footer - 14;
        int viewY = y + 20;
        int viewHeight = statusY - 10 - viewY;
        int[] pixels = active ? transmission.argb() : preview == null ? null : preview.pixels();
        Component fileName = active ? Component.literal(transmission.name())
                : source == null ? label("drop") : Component.literal(source.name());
        if (viewHeight >= 42) {
            rect(g, left, viewY, width, viewHeight, VIEW_BACKGROUND);
            if (pixels != null && pixels.length > 0) {
                int imageWidth = active ? transmission.width() : preview.width();
                int imageHeight = active ? transmission.height() : preview.height();
                int rows = active && transmission.digital() ? transmission.lines() : imageHeight;
                boolean reset = uploadedPreview != pixels || rows < uploadedPreviewRows;
                if (reset || rows > uploadedPreviewRows) {
                    outgoingImage.upload(client, pixels, reset ? 0 : uploadedPreviewRows, rows, reset, imageWidth, imageHeight);
                    uploadedPreview = pixels;
                    uploadedPreviewRows = rows;
                }
                outgoingImage.draw(g, left, viewY, width, viewHeight - 15);
            } else {
                imageIcon(g, left + (width - 16) / 2, viewY + (viewHeight - 28) / 2 - 2, 16, 0xffa8b2c4);
            }
            centerText(g, fileName, left, viewY + viewHeight - 8, width - 8, 0xffe2e6ee);
        } else if (statusY >= y + 32) {
            text(g, fileName, left, y + 26, StudioPalette.SECONDARY, width, StudioNanoVG.BODY);
        }
        Component status;
        if (picking) status = label("picking");
        else if (previewPending) status = pendingStatus;
        else if (message != null) status = message;
        else if (transmission == null || !active && !sentSelection) status = preview == null ? label(mode == SstvTransfer.Mode.DIGITAL ? "digital_hint" : "mode")
                : preview.digital() == null ? label("preview_effect")
                : label("digital_effect", preview.width(), preview.height());
        else status = sendStatus(transmission);
        if (statusY >= y + 22) text(g, status, left, statusY,
                error && status == message ? StudioPalette.ERROR : StudioPalette.SECONDARY, width, StudioNanoVG.SMALL);
        if (active) bar(g, left, footer - 6, width, sendProgress.approach(progress, 180_000_000L), StudioPalette.ACCENT);
    }

    private void extractReceive(GuiGraphicsExtractor g, SstvTransfer.Reception reception) {
        int left = receiveX + PAD, width = receiveWidth - 2 * PAD;
        int footer = clear.getY();
        if (reception == null && receiveId != Long.MIN_VALUE) {
            incomingImage.release(client);
            uploadedReceivePixels = null;
            receiveId = Long.MIN_VALUE;
        }
        if (reception != null && reception.id() != receiveId) {
            receiveId = reception.id();
            uploadedReceivePixels = null;
            receiveProgress.snap(0);
            receiveReveal.snap(0);
        }
        boolean active = reception != null && !terminal(reception);
        text(g, label(reception != null && reception.local() ? "local_rx" : "rx"),
                left, y + 11, StudioPalette.LABEL, width - (active ? 32 : 0), StudioNanoVG.BODY);
        float progress = reception == null ? 0 : progress(reception);
        if (active) rightText(g, percent(progress), left + width, y + 11, StudioPalette.ACCENT);

        int viewY = y + (previousSource.visible ? 46 : 20);
        int viewHeight = Math.max(0, footer - (active ? 27 : 21) - viewY);
        if (viewHeight >= 12) {
            rect(g, left, viewY, width, viewHeight, VIEW_BACKGROUND);
            if (reception != null) {
                refreshIncomingImage(reception);
                float reveal = receiveReveal.approach(1, 160_000_000L);
                float opacity = StudioSkin.alpha();
                StudioSkin.opacity(opacity * reveal);
                try {
                    incomingImage.draw(g, left, viewY, width, viewHeight);
                } finally {
                    StudioSkin.opacity(opacity);
                }
                if (active) bar(g, left, viewY + viewHeight + 3, width, receiveProgress.approach(progress, 180_000_000L), StudioPalette.ACCENT);
            } else {
                if (viewHeight >= 34) imageIcon(g, left + (width - 16) / 2, viewY + viewHeight / 2 - 14, 16, 0xffa8b2c4);
                centerText(g, label("listening"), left, viewY + viewHeight / 2 + (viewHeight >= 34 ? 8 : 0),
                        width - 8, 0xffe2e6ee);
            }
        }
        int captionY = footer - 10;
        boolean showSaveResult = reception != null && saveResult != null && reception.id() == saveResultId;
        Component caption = reception == null ? label(viewHeight >= 12 ? "auto_receive" : "listening")
                : showSaveResult ? saveResult : label("source_status", reception.sender(),
                        reception.interrupted() ? label("interrupted").getString()
                                : reception.complete() ? label("received").getString() : percent(progress).getString());
        int captionColor = showSaveResult && saveFailed ? StudioPalette.ERROR : StudioPalette.SECONDARY;
        if (captionY >= y + 28) text(g, caption, left, captionY, captionColor, width, StudioNanoVG.SMALL);
    }

    private void refreshIncomingImage(SstvTransfer.Reception reception) {
        int[] pixels = reception.argb();
        int rows = Math.clamp(reception.lines(), 0, reception.height());
        boolean reset = uploadedReceivePixels != pixels || rows < uploadedReceiveRows;
        if (reset || rows > uploadedReceiveRows) {
            incomingImage.upload(client, pixels, reset ? 0 : uploadedReceiveRows, rows, reset,
                    reception.width(), reception.height());
            uploadedReceivePixels = pixels;
            uploadedReceiveRows = rows;
        }
    }

    static boolean terminal(SstvTransfer.Reception reception) {
        return reception.complete() || reception.interrupted();
    }

    static float progress(SstvTransfer.Reception reception) {
        return reception.complete() ? 1 : unit(reception.progress());
    }

    private static float unit(float value) { return Float.isFinite(value) ? Math.clamp(value, 0, 1) : 0; }

    static Component percent(float progress) { return label("percent", Math.round(progress * 100)); }

    static Component sendStatus(SstvTransfer.Transmission transmission) {
        return label(switch (transmission.phase()) {
            case PREPARING -> "preparing";
            case SENDING -> transmission.digital() ? "digital_sending" : "sending";
            case COMPLETE -> "sent";
            case INTERRUPTED -> "send_interrupted";
            case FAILED -> "send_failed";
        });
    }

    static Component label(String key, Object... args) { return MusicText.tr("emotecraft_music.sstv." + key, args); }

    static void text(GuiGraphicsExtractor g, Component text, int x, int y, int color, int width, int size) {
        if (width <= 0) return;
        var type = StudioNanoVG.get();
        type.draw(g, type.fit(StudioTypography.separateScripts(text.getString()), width, size), x, y, color, size);
    }

    static void rightText(GuiGraphicsExtractor g, Component text, int right, int y, int color) {
        var type = StudioNanoVG.get();
        String label = text.getString();
        type.draw(g, label, right - type.width(label, StudioNanoVG.SMALL), y, color, StudioNanoVG.SMALL);
    }

    private static void centerText(GuiGraphicsExtractor g, Component text, int x, int y, int width, int color) {
        if (width <= 0) return;
        var type = StudioNanoVG.get();
        String label = type.fit(StudioTypography.separateScripts(text.getString()), width, StudioNanoVG.SMALL);
        type.draw(g, label, x + 4 + (width - type.width(label, StudioNanoVG.SMALL)) / 2, y, color, StudioNanoVG.SMALL);
    }

    static void bar(GuiGraphicsExtractor g, int x, int y, int width, float progress, int color) {
        rect(g, x, y, width, BAR_HEIGHT, 0x556b7380);
        rect(g, x, y, Math.round(width * progress), BAR_HEIGHT, color);
    }

    static void rect(GuiGraphicsExtractor g, int x, int y, int width, int height, int color) {
        if (width > 0 && height > 0) g.fill(x, y, x + width, y + height, StudioSkin.modulate(color));
    }

    static void imageIcon(GuiGraphicsExtractor g, int x, int y, int size, int color) {
        rect(g, x, y, size, 1, color);
        rect(g, x, y + size - 1, size, 1, color);
        rect(g, x, y + 1, 1, size - 2, color);
        rect(g, x + size - 1, y + 1, 1, size - 2, color);
        rect(g, x + size - 5, y + 3, 2, 2, color);
        for (int i = 0; i < 5; i++) {
            int rise = 2 - Math.abs(i - 2);
            rect(g, x + 2 + i, y + size - 2 - rise, 1, 1 + rise, color);
        }
    }
}
