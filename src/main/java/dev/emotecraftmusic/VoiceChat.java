package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity;
import net.minecraft.client.player.LocalPlayer;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Input, connection and HUD state are owned by the client thread. Audio devices are owned by workers. */
final class VoiceChat {
    private static final System.Logger LOG = System.getLogger(VoiceChat.class.getName());
    private static final long FEEDBACK_NANOS = TimeUnit.SECONDS.toNanos(3);
    private final MusicMod music;
    private VoiceSettings settings = VoiceSettings.DEFAULT;
    private long saveGainAt;
    private KeyMapping pushToTalk;
    private KeyMapping cancelVoice;
    private ClientLevel level;
    private boolean armed;
    private VoiceAudio.Recording recording;
    private Thread worker;
    private PreparedMusic outgoing;
    private LocalPlayer sender;
    private VoiceHud.Row playing;
    private Component feedback;
    private long feedbackUntil;

    VoiceChat(MusicMod music) { this.music = music; }

    void register(KeyMapping.Category category) {
        try { settings = VoiceSettings.load(); }
        catch (IOException | IllegalArgumentException e) { LOG.log(System.Logger.Level.WARNING, "Could not load voice settings", e); }
        pushToTalk = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.emotecraft_music.voice",
                InputConstants.Type.MOUSE, InputConstants.MOUSE_BUTTON_5, category));
        cancelVoice = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.emotecraft_music.voice_cancel",
                InputConstants.Type.MOUSE, InputConstants.MOUSE_BUTTON_4, category));
    }

    VoiceSettings settings() { return settings; }

    void settings(VoiceSettings next) throws IOException {
        next.save();
        saveGainAt = 0;
        if (next.enabled() != settings.enabled() || !next.microphone().equals(settings.microphone())) reset();
        settings = next;
    }

    void microphoneGain(int gain) {
        if (settings.microphoneGain() == gain) return;
        settings = new VoiceSettings(settings.enabled(), settings.microphone(), gain);
        saveGainAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(350);
    }

    void flushGain() {
        if (saveGainAt == 0) return;
        try {
            settings.save();
            saveGainAt = 0;
        } catch (IOException e) {
            saveGainAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            LOG.log(System.Logger.Level.WARNING, "Could not save microphone gain", e);
        }
    }

    Component key() { return pushToTalk.getTranslatedKeyMessage(); }

    Component cancelKey() { return cancelVoice.getTranslatedKeyMessage(); }

    void reset() {
        cancelRecording();
        outgoing = null;
        sender = null;
        playing = null;
        armed = false;
        level = null;
        feedback = null;
    }

    private void cancelRecording() {
        if (recording != null) recording.command = VoiceAudio.Recording.Command.CANCEL;
        if (worker != null) worker.interrupt();
        worker = null;
        recording = null;
    }

    private boolean consumeCancel() {
        boolean requested = false;
        while (cancelVoice.consumeClick()) requested = true;
        return requested;
    }

    private void discardRecording() {
        cancelRecording();
        armed = false;
        feedback = label("cancelled");
        feedbackUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1050);
    }

    private static boolean acceptsInput(Minecraft client) {
        return client.player != null && !client.player.isSpectator() && client.isWindowActive()
                && client.gui.screen() == null;
    }

    void tick(Minecraft client) {
        if (saveGainAt != 0 && System.nanoTime() - saveGainAt >= 0) flushGain();
        if (client.level != level) {
            reset();
            level = client.level;
        }
        while (pushToTalk.consumeClick()) { /* This binding uses held state. */ }
        boolean cancelled = consumeCancel();
        if (!settings.enabled() || client.player == null || level == null) return;
        updatePlayback(client);
        boolean held = pushToTalk.isDown();
        if (!acceptsInput(client)) {
            armed = false;
            cancelRecording();
        } else if (cancelled && recording != null) {
            discardRecording();
        } else if (!held) {
            armed = true;
            if (recording != null && recording.command == VoiceAudio.Recording.Command.HOLD) {
                recording.command = VoiceAudio.Recording.Command.RELEASE;
            }
        } else if (armed) {
            armed = false;
            if (!cancelled && recording == null) startRecording(client);
        }
    }

    boolean owns(Object player) { return outgoing != null && player == sender; }

    private boolean available(Minecraft client) {
        return !music.busy() && music.playing(client) == null
                && client.player instanceof IPlayerEntity emotes && !emotes.isPlayingEmote();
    }

    private void startRecording(Minecraft client) {
        if (!available(client)) {
            feedback("busy");
            return;
        }
        var session = new VoiceAudio.Recording();
        recording = session;
        var player = client.player;
        var world = client.level;
        feedback = null;
        String microphone = settings.microphone();
        int gain = settings.microphoneGain();
        worker = Thread.startVirtualThread(() -> {
            String error = "mic_failed";
            try {
                var pcm = session.capture(microphone, gain);
                error = "send_failed";
                var prepared = pcm == null ? null : VoiceEmote.prepare(pcm, music.sstvFfmpeg());
                client.execute(() -> {
                    // A queued click also wins if encoding finishes before the next input tick.
                    if (recording == session && acceptsInput(client) && consumeCancel()) {
                        discardRecording();
                        return;
                    }
                    if (!finish(session) || client.player != player || client.level != world || !acceptsInput(client)) return;
                    if (prepared == null) feedback("too_short");
                    else if (!available(client)) feedback("busy");
                    else {
                        outgoing = prepared;
                        sender = player;
                        if (!MusicMod.playLocalAudio(player, prepared.animation(), 0)) {
                            outgoing = null;
                            sender = null;
                            feedback("send_failed");
                        }
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                client.execute(() -> finish(session));
            } catch (IOException | RuntimeException | LinkageError e) {
                LOG.log(System.Logger.Level.WARNING, "Voice capture failed", e);
                String message = error;
                client.execute(() -> { if (finish(session)) feedback(message); });
            }
        });
    }

    private boolean finish(VoiceAudio.Recording session) {
        if (recording != session) return false;
        recording = null;
        worker = null;
        return true;
    }

    boolean hideRemote(UUID sender) {
        return !settings.enabled() || Minecraft.getInstance().getPlayerSocialManager().shouldHideMessageFrom(sender);
    }

    private void updatePlayback(Minecraft client) {
        playing = null;
        if (outgoing != null && (!(client.player instanceof IPlayerEntity local) || client.player != sender
                || local.emotecraft$getEmote().getCurrentAnimationInstance() != outgoing.animation())) {
            outgoing = null;
            sender = null;
        }
        double nearest = Double.POSITIVE_INFINITY;
        for (var player : level.players()) {
            if (!(player instanceof IPlayerEntity emotes) || !emotes.isPlayingEmote()
                    || (player != client.player && hideRemote(player.getUUID()))) continue;
            var controller = emotes.emotecraft$getEmote();
            var animation = controller.getCurrentAnimationInstance();
            if (!VoiceEmote.matches(animation)) continue;
            float progress = VoiceEmote.progress(animation, controller.getAnimationTime());
            double distance = client.player.distanceToSqr(player);
            if (progress < 1 && distance < nearest) {
                nearest = distance;
                var title = player == client.player ? label("preview") : label("playing", player.getDisplayName());
                playing = new VoiceHud.Row(title, "", progress, VoiceHud.Kind.PLAYBACK);
            }
        }
    }

    private void feedback(String key) {
        feedback = label(key);
        feedbackUntil = System.nanoTime() + FEEDBACK_NANOS;
    }

    VoiceHud.Row captureRow() {
        if (!settings.enabled()) return null;
        if (recording != null) {
            int samples = recording.samples;
            int tenths = (samples * 10 + VoiceEmote.RATE / 2) / VoiceEmote.RATE;
            var duration = label("duration", tenths / 10 + "." + tenths % 10);
            var kind = recording.command == VoiceAudio.Recording.Command.RELEASE ? VoiceHud.Kind.SENDING
                    : samples >= VoiceEmote.MAX_SAMPLES ? VoiceHud.Kind.WAITING : VoiceHud.Kind.RECORDING;
            String state = switch (kind) {
                case SENDING -> "sending";
                case WAITING -> "release";
                default -> "recording";
            };
            return new VoiceHud.Row(label(state), duration.getString(), recording.peak, kind);
        }
        return feedback != null && System.nanoTime() - feedbackUntil < 0
                ? new VoiceHud.Row(feedback, "", -1, VoiceHud.Kind.NOTICE) : null;
    }

    VoiceHud.Row playbackRow() { return settings.enabled() ? playing : null; }

    static Component label(String key, Object... args) { return MusicText.tr("emotecraft_music.voice." + key, args); }
}
