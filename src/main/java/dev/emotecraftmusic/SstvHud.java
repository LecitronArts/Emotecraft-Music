package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Displays independent image transfers in the HUD. */
final class SstvHud {
    private static final long HOLD = 8_000_000_000L, STOP_HOLD = 3_000_000_000L;
    private static final long ENTER = 260_000_000L, EXIT = 180_000_000L;
    private static final int INSET = 12, IMAGE_WIDTH = 80, IMAGE_HEIGHT = 60, GAP = 12;
    static final int ROW_HEIGHT = INSET + IMAGE_HEIGHT + INSET;
    private static final int PRIMARY = 0xfff7f9ff, SECONDARY = 0xd4dce5f7;
    private final StudioMotion.Value sendReveal = new StudioMotion.Value(0);
    private final StudioMotion.Value sendProgress = new StudioMotion.Value(0);
    private final SstvImage sendImage = new SstvImage("sstv_sending", 24);
    private final Hold sendHold = new Hold();
    private final java.util.Map<Long, ReceiveRow> rows = new java.util.LinkedHashMap<>();
    private long sendTextureId;
    private int[] sentPixels;
    private int sendTextureLines = -1;

    private static final class ReceiveRow {
        final SstvImage image;
        final Hold hold = new Hold();
        final StudioMotion.Value reveal = new StudioMotion.Value(0);
        final StudioMotion.Value progress = new StudioMotion.Value(0);
        int[] pixels;
        int lines = -1;

        ReceiveRow(long id) { image = new SstvImage("sstv_received_" + id, 24); }
    }

    void tick(Minecraft client) {
        if (client.player == null) { release(client); return; }
        var snapshot = SstvTransfer.snapshot();
        long now = System.nanoTime();
        updateHolds(snapshot, now);
        var ids = snapshot.receptions().stream().map(SstvTransfer.Reception::id).collect(java.util.stream.Collectors.toSet());
        rows.entrySet().removeIf(entry -> {
            var row = entry.getValue();
            if (!ids.contains(entry.getKey()) || (!row.hold.showing(now) && row.reveal.approach(0, ENTER, EXIT) == 0)) {
                row.image.release(client);
                row.pixels = null;
                row.lines = -1;
                return !ids.contains(entry.getKey());
            }
            return false;
        });
        if (snapshot.send() == null) sendReveal.snap(0);
        if (snapshot.send() == null || (!sendHold.showing(now) && sendReveal.approach(0, ENTER, EXIT) == 0)) {
            sendImage.release(client);
            sendTextureId = 0;
            sendTextureLines = -1;
            sentPixels = null;
        }
    }

    void dismissFromShortcut() {
        long now = System.nanoTime();
        updateHolds(SstvTransfer.snapshot(), now);
        sendHold.shorten(now);
        rows.values().forEach(row -> row.hold.shorten(now));
    }

    private void updateHolds(SstvTransfer.Snapshot snapshot, long now) {
        var send = snapshot.send();
        if (sendHold.update(send == null ? 0 : send.id(), send != null && !send.active(), now)) sendProgress.snap(0);
        for (var receive : snapshot.receptions()) {
            rows.computeIfAbsent(receive.id(), ReceiveRow::new).hold.update(receive.id(), SstvPanel.terminal(receive), now);
        }
    }

    static final class Hold {
        private long id, since, duration;

        boolean update(long transfer, boolean terminal, long now) {
            boolean changed = id != transfer;
            if (changed) {
                id = transfer;
                duration = 0;
            }
            if (id != 0 && terminal && duration == 0) {
                since = now;
                duration = HOLD;
            }
            return changed;
        }

        void shorten(long now) {
            if (id != 0 && (duration == 0 || duration - (now - since) > STOP_HOLD)) {
                since = now;
                duration = STOP_HOLD;
            }
        }

        boolean showing(long now) {
            return id != 0 && (duration == 0 || now - since < duration);
        }
    }

    private void refreshReceiveTexture(Minecraft client, SstvTransfer.Reception reception, ReceiveRow row) {
        int lines = Math.clamp(reception.lines(), 0, reception.height());
        if (row.pixels != reception.argb() || row.lines < 0 || lines < row.lines) {
            row.image.upload(client, reception.argb(), 0, lines, true, reception.width(), reception.height());
        } else if (lines > row.lines) {
            row.image.upload(client, reception.argb(), row.lines, lines, false, reception.width(), reception.height());
        }
        row.pixels = reception.argb();
        row.lines = lines;
    }

    void release(Minecraft client) {
        rows.values().forEach(row -> row.image.release(client));
        rows.clear();
        sendImage.release(client);
        sendTextureId = 0;
        sendTextureLines = -1;
        sentPixels = null;
        sendHold.update(0, false, 0);
        sendReveal.snap(0);
    }

    Frame frame() {
        var snapshot = SstvTransfer.snapshot();
        long now = System.nanoTime();
        updateHolds(snapshot, now);
        var visible = new java.util.ArrayList<ReceptionFrame>();
        for (var reception : snapshot.receptions()) {
            var row = rows.get(reception.id());
            float reveal = row.reveal.approach(row.hold.showing(now) ? 1 : 0, ENTER, EXIT);
            if (reveal > 0) visible.add(new ReceptionFrame(reception, reveal));
        }
        visible.sort(java.util.Comparator.comparing(row -> SstvPanel.terminal(row.receive())));
        int hidden = Math.max(0, visible.size() - 3);
        if (hidden > 0) visible.subList(3, visible.size()).clear();
        if (snapshot.send() == null) sendReveal.snap(0);
        return new Frame(snapshot.send(), java.util.List.copyOf(visible),
                sendReveal.approach(sendHold.showing(now) ? 1 : 0, ENTER, EXIT), hidden);
    }

    record ReceptionFrame(SstvTransfer.Reception receive, float reveal) {}

    record Frame(SstvTransfer.Transmission send, java.util.List<ReceptionFrame> receptions, float sendReveal, int hidden) {
        float height() {
            float height = ROW_HEIGHT * sendReveal;
            for (var receive : receptions) height += ROW_HEIGHT * receive.reveal();
            return height + (hidden > 0 ? 22 * reveal() : 0);
        }

        float reveal() {
            float reveal = sendReveal;
            for (var receive : receptions) reveal = Math.max(reveal, receive.reveal());
            return reveal;
        }

        int fullHeight() { return ROW_HEIGHT * ((sendReveal > 0 ? 1 : 0) + receptions.size()) + (hidden > 0 ? 22 : 0); }
    }

    void draw(GuiGraphicsExtractor g, Minecraft client, StudioNanoVG font, Frame frame,
              float top, int width) {
        if (frame.sendReveal() > 0) {
            var send = frame.send();
            int lines = send.lines();
            if (sendTextureId != send.id() || sentPixels != send.argb() || sendTextureLines < 0 || lines < sendTextureLines) {
                sendImage.upload(client, send.argb(), 0, lines, true, send.width(), send.height());
                sentPixels = send.argb();
                sendTextureId = send.id();
                sendTextureLines = lines;
            } else if (lines > sendTextureLines) {
                sendImage.upload(client, send.argb(), sendTextureLines, lines, false, send.width(), send.height());
                sendTextureLines = lines;
            }
            drawRow(g, font, top, width, frame.sendReveal(), send.progress(), sendProgress,
                    SstvPanel.sendStatus(send), send.name(), sendImage);
            top += ROW_HEIGHT * frame.sendReveal();
        }
        float previousReveal = frame.sendReveal();
        for (var reception : frame.receptions()) {
            var receive = reception.receive();
            var row = rows.get(receive.id());
            if (previousReveal > 0) MusicHud.divider(g, top, Math.min(previousReveal, reception.reveal()));
            refreshReceiveTexture(client, receive, row);
            var status = receive.interrupted() ? SstvPanel.label("interrupted")
                    : receive.complete() ? SstvPanel.label("received")
                    : SstvPanel.label(receive.digital() ? "digital_receiving" : "receiving");
            drawRow(g, font, top, width, reception.reveal(), SstvPanel.progress(receive), row.progress,
                    status, receive.local() ? SstvPanel.label("local_rx").getString() : receive.sender(), row.image);
            top += ROW_HEIGHT * reception.reveal();
            previousReveal = reception.reveal();
        }
        if (frame.hidden() > 0) {
            font.draw(g, font.fit(SstvPanel.label("more_sources", frame.hidden()).getString(), width - 2 * INSET, 10),
                    INSET, top + 11, SECONDARY, 10);
        }
    }

    private static void drawRow(GuiGraphicsExtractor g, StudioNanoVG font, float top, int width, float reveal,
                                float fraction, StudioMotion.Value progress, Component status, String caption, SstvImage texture) {
        int rowBottom = (int) Math.ceil(top + ROW_HEIGHT * reveal);
        if (rowBottom <= (int) Math.ceil(top)) return;
        int textX = INSET + IMAGE_WIDTH + GAP;
        int right = width - INSET;
        float alpha = StudioSkin.opacity(1);
        StudioSkin.opacity(alpha * reveal);
        g.enableScissor(0, (int) Math.ceil(top), width, rowBottom);
        g.pose().pushMatrix().translate(0, top - 4 * (1 - reveal));
        try {
            texture.draw(g, INSET, INSET, IMAGE_WIDTH, IMAGE_HEIGHT);
            String percentage = SstvPanel.percent(fraction).getString();
            int percentWidth = (int) Math.ceil(font.width(percentage, 12));
            int percentSlot = (int) Math.ceil(font.width(SstvPanel.percent(1).getString(), 12));
            font.draw(g, font.fit(status.getString(), right - textX - percentSlot - GAP, 14), textX, 24, PRIMARY, 14);
            font.draw(g, percentage, right - percentWidth, 24, PRIMARY, 12);
            font.draw(g, font.fit(caption, right - textX, 10), textX, 44, SECONDARY, 10);
            drawProgress(g, textX, right - textX, progress.approach(fraction, 160_000_000L));
        } finally {
            g.pose().popMatrix();
            g.disableScissor();
            StudioSkin.opacity(alpha);
        }
    }

    private static void drawProgress(GuiGraphicsExtractor g, int x, int width, float amount) {
        StudioSkin.draw(g, "hud_progress", x, 61, width, 4, .24f);
        if (amount > 0) StudioSkin.draw(g, "hud_progress", x, 61, Math.max(1, Math.round(width * amount)), 4, .94f);
    }
}
