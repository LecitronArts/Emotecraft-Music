package dev.emotecraftmusic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Displays the current transfer and shares the receive texture with the Studio. */
final class SstvHud {
    private static final long HOLD = 8_000_000_000L, STOP_HOLD = 3_000_000_000L;
    private static final long ENTER = 260_000_000L, EXIT = 180_000_000L;
    private static final int INSET = 12, IMAGE_WIDTH = 80, IMAGE_HEIGHT = 60, GAP = 12;
    static final int ROW_HEIGHT = INSET + IMAGE_HEIGHT + INSET;
    private static final int PRIMARY = 0xfff7f9ff, SECONDARY = 0xd4dce5f7;
    private final StudioMotion.Value sendReveal = new StudioMotion.Value(0);
    private final StudioMotion.Value receiveReveal = new StudioMotion.Value(0);
    private final StudioMotion.Value sendProgress = new StudioMotion.Value(0);
    private final StudioMotion.Value receiveProgress = new StudioMotion.Value(0);
    private final SstvImage image = new SstvImage("sstv_received", 24);
    private final SstvImage sendImage = new SstvImage("sstv_sending", 24);
    private final Hold sendHold = new Hold();
    private final Hold receiveHold = new Hold();
    private long textureId, sendTextureId;
    private int[] receivedPixels, sentPixels;
    private int textureLines = -1, sendTextureLines = -1;

    void tick(Minecraft client) {
        var snapshot = SstvTransfer.snapshot();
        var receive = client.player == null ? null : snapshot.receive();
        var send = client.player == null ? null : snapshot.send();
        long now = System.nanoTime();
        updateHolds(send, receive, now);
        if (receive == null) {
            image.release(client);
            textureLines = -1;
            receivedPixels = null;
            receiveReveal.snap(0);
        }
        if (send == null) sendReveal.snap(0);
        // Advance exits while the HUD is hidden as well, so textures outlive the animation.
        if (send == null || (!sendHold.showing(now) && sendReveal.approach(0, ENTER, EXIT) == 0)) {
            sendImage.release(client);
            sendTextureId = 0;
            sendTextureLines = -1;
            sentPixels = null;
        }
    }

    void dismissFromShortcut() {
        var snapshot = SstvTransfer.snapshot();
        long now = System.nanoTime();
        updateHolds(snapshot.send(), snapshot.receive(), now);
        sendHold.shorten(now);
        receiveHold.shorten(now);
    }

    private void updateHolds(SstvTransfer.Transmission send, SstvTransfer.Reception receive, long now) {
        if (sendHold.update(send == null ? 0 : send.id(), send != null && !send.active(), now)) sendProgress.snap(0);
        if (receiveHold.update(receive == null ? 0 : receive.id(), receive != null && SstvPanel.terminal(receive), now)) {
            receiveProgress.snap(0);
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

    void drawImage(GuiGraphicsExtractor g, Minecraft client, SstvTransfer.Reception reception,
                   int x, int y, int width, int height) {
        refreshReceiveTexture(client, reception);
        image.draw(g, x, y, width, height);
    }

    private void refreshReceiveTexture(Minecraft client, SstvTransfer.Reception reception) {
        int lines = Math.clamp(reception.lines(), 0, reception.height());
        if (textureId != reception.id() || receivedPixels != reception.argb() || textureLines < 0 || lines < textureLines) {
            image.upload(client, reception.argb(), 0, lines, true, reception.width(), reception.height());
            receivedPixels = reception.argb();
            textureId = reception.id();
            textureLines = lines;
        } else if (lines > textureLines) {
            image.upload(client, reception.argb(), textureLines, lines, false, reception.width(), reception.height());
            textureLines = lines;
        }
    }

    void release(Minecraft client) {
        image.release(client);
        sendImage.release(client);
        sendTextureId = 0;
        textureId = 0;
        textureLines = sendTextureLines = -1;
        receivedPixels = sentPixels = null;
        sendHold.update(0, false, 0);
        receiveHold.update(0, false, 0);
        sendReveal.snap(0);
        receiveReveal.snap(0);
    }

    Frame frame() {
        var snapshot = SstvTransfer.snapshot();
        long now = System.nanoTime();
        var send = snapshot.send();
        var receive = snapshot.receive();
        updateHolds(send, receive, now);
        boolean showSend = sendHold.showing(now);
        boolean showReceive = receiveHold.showing(now);
        if (send == null) sendReveal.snap(0);
        if (receive == null) receiveReveal.snap(0);
        return new Frame(send, receive, sendReveal.approach(showSend ? 1 : 0, ENTER, EXIT),
                receiveReveal.approach(showReceive ? 1 : 0, ENTER, EXIT));
    }

    record Frame(SstvTransfer.Transmission send, SstvTransfer.Reception receive, float sendReveal, float receiveReveal) {
        float height() { return ROW_HEIGHT * (sendReveal + receiveReveal); }

        float reveal() { return Math.max(sendReveal, receiveReveal); }

        int fullHeight() {
            return (sendReveal > 0 ? ROW_HEIGHT : 0) + (receiveReveal > 0 ? ROW_HEIGHT : 0);
        }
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
        if (frame.receiveReveal() > 0) {
            if (frame.sendReveal() > 0) MusicHud.divider(g, top, Math.min(frame.sendReveal(), frame.receiveReveal()));
            var receive = frame.receive();
            refreshReceiveTexture(client, receive);
            var status = receive.interrupted() ? SstvPanel.label("interrupted")
                    : receive.complete() ? SstvPanel.label("received")
                    : SstvPanel.label(receive.digital() ? "digital_receiving" : "receiving");
            drawRow(g, font, top, width, frame.receiveReveal(), SstvPanel.progress(receive), receiveProgress,
                    status, receive.local() ? SstvPanel.label("local_rx").getString() : receive.sender(), image);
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
