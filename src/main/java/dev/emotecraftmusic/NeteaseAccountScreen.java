package dev.emotecraftmusic;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;

import static dev.emotecraftmusic.MusicText.tr;

final class NeteaseAccountScreen extends StudioListPanel {
    private final NeteaseMusic provider;
    private NeteaseMusic.LoginAttempt attempt;
    private long nextPoll, deadline;
    private Component status = label("account_help");
    private boolean error, renderedSignedIn;

    NeteaseAccountScreen(Screen parent, MusicMod music) {
        super(parent, music, label("account"));
        provider = music.sources().netease();
        if (provider.account() != null) status = label("signed_in");
    }

    @Override protected void init() {
        super.init();
        button(tr("emotecraft_music.studio.back"), left, bottom - 28, 54, this::onClose);
        var account = provider.account();
        renderedSignedIn = account != null;
        var action = button(label(account != null ? "sign_out" : attempt == null ? "sign_in" : "refresh_qr"),
                left + span - 82, bottom - 28, 82, account == null ? this::start : () ->
                        confirmAction(label("sign_out"), label("sign_out_confirm", account.displayName()), label("sign_out"), () -> {
                            if (account.equals(provider.account())) logout();
                        }));
        action.active = NeteaseMusic.supported() && !loading();
    }

    private void start() {
        attempt = null;
        error = false;
        status = label("qr_loading");
        load(provider::startQr, value -> {
            attempt = new NeteaseMusic.LoginAttempt(value);
            nextPoll = System.nanoTime() + 2_000_000_000L;
            deadline = System.nanoTime() + 300_000_000_000L;
            status = label("qr_scan");
        }, failure -> {
            error = true;
            status = MusicText.failure(failure, label("unavailable"));
        });
        rebuildWidgets();
    }

    private void logout() {
        NeteaseMusic.Session previous;
        try { previous = provider.signOut(); }
        catch (IOException e) {
            error = true;
            status = label("logout_storage_failed");
            return;
        }
        attempt = null;
        error = false;
        status = label("signed_out");
        load(() -> { provider.revoke(previous); return true; }, ignored -> {}, failure -> {
            error = true;
            status = label("signed_out_local");
        });
        rebuildWidgets();
    }

    @Override protected void tickWindow() {
        if (renderedSignedIn && provider.account() == null) {
            error = true;
            status = tr("emotecraft_music.netease.expired");
            rebuildWidgets();
        }
        if (attempt == null || loading()) return;
        long now = System.nanoTime();
        if (!attempt.confirmed() && now >= deadline) {
            expireQr();
            rebuildWidgets();
        } else if (now >= nextPoll) {
            var pending = attempt;
            load(() -> provider.poll(pending), result -> {
                error = false;
                nextPoll = System.nanoTime() + 2_000_000_000L;
                switch (result.code()) {
                    case 800 -> expireQr();
                    case 801 -> status = label("qr_scan");
                    case 802 -> status = label("qr_confirm");
                    case 803 -> {
                        attempt = null;
                        try {
                            provider.signIn(result.session());
                            status = label("signed_in");
                        } catch (IOException e) {
                            error = true;
                            status = label("login_storage_failed");
                        }
                    }
                    default -> expireQr();
                }
            }, failure -> {
                error = true;
                if (failure instanceof MusicText.Failure localized
                        && ("emotecraft_music.netease.expired".equals(localized.getMessage())
                        || "emotecraft_music.netease.qr_credentials_missing".equals(localized.getMessage()))) {
                    attempt = null;
                    status = localized.message();
                } else {
                    status = label(pending.confirmed() ? "qr_profile_retrying" : "qr_retrying");
                    nextPoll = System.nanoTime() + 4_000_000_000L;
                }
            });
        }
    }

    private void expireQr() { attempt = null; error = true; status = label("qr_expired"); }
    @Override public void removed() {
        super.removed();
        if (attempt != null) { attempt = null; status = label("account_help"); }
    }

    @Override protected void extractPanel(GuiGraphicsExtractor g, int mx, int my, float delta) {
        text(g, getTitle(), left, top + 18, span, StudioPalette.LABEL, StudioNanoVG.SECTION);
        var account = provider.account();
        if (account != null) {
            StudioTrackArtwork.drawNetease(g, account.avatar(), left, top + 34, 35, true, "account");
            text(g, Component.literal(account.displayName()), left + 44, top + 45, span - 44, StudioPalette.LABEL, StudioNanoVG.TITLE);
            text(g, label("account_uid", account.id()), left + 44, top + 61, span - 44, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        }
        var message = !NeteaseMusic.supported() ? label("unsupported") : status;
        int messageY = top + (account == null ? 39 : 82);
        text(g, message, left, messageY, span, error ? StudioPalette.ERROR : StudioPalette.SECONDARY, StudioNanoVG.SMALL);
        if (attempt != null && !attempt.confirmed()) drawQr(g, messageY + 11, attempt.qr);
    }

    private void drawQr(GuiGraphicsExtractor g, int y, NeteaseMusic.Qr qr) {
        // Integer cells and a four-module quiet zone keep the code scannable at any GUI scale.
        int extent = qr.size() + 8;
        int scale = Math.min(4, Math.min(span, bottom - 38 - y) / extent);
        if (scale < 1) {
            text(g, label("qr_enlarge"), left, y + 5, span, StudioPalette.SECONDARY, StudioNanoVG.SMALL);
            return;
        }
        int x = left + (span - extent * scale) / 2;
        g.fill(x, y, x + extent * scale, y + extent * scale, StudioSkin.modulate(0xffffffff));
        for (int row = 0; row < qr.size(); row++) for (int col = 0; col < qr.size(); col++) {
            if (qr.bits().charAt(row * qr.size() + col) == '1') {
                int px = x + (col + 4) * scale, py = y + (row + 4) * scale;
                g.fill(px, py, px + scale, py + scale, StudioSkin.modulate(0xff151219));
            }
        }
    }

    static Component label(String key, Object... args) { return tr("emotecraft_music.netease." + key, args); }
}
