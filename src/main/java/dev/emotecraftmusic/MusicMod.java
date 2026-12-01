package dev.emotecraftmusic;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.api.events.client.ClientEmoteAPI;
import io.github.kosmx.emotes.main.mixinFunctions.IPlayerEntity;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import dev.emotecraftmusic.mixin.MusicSoundClock;
import io.github.kosmx.emotes.main.emotePlay.instances.EmoteSoundInstance;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import net.minecraft.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import static dev.emotecraftmusic.MusicText.tr;

public final class MusicMod implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("Emotecraft Music");
    private final MusicTracks tracks = new MusicTracks(FabricLoader.getInstance().getConfigDir().resolve("emotecraft-music"));
    private final ExecutorService loader = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("emotecraft-music-loader").factory());
    private final RuntimeSetup runtimeSetup = new RuntimeSetup(FabricLoader.getInstance().getGameDir()
            .resolve("emotecraft-music").resolve("runtime"));
    private final AudioSources sources = new AudioSources(tracks, runtimeSetup);
    private final Path runtimePromptDismissed = tracks.directory().resolve("runtime-setup-dismissed");
    private final SearchHistory neteaseHistory = new SearchHistory(tracks.directory().resolve("search-history-netease.txt"));
    private final SearchHistory searchHistory = new SearchHistory(tracks.directory().resolve("search-history.txt"));
    private final PlaybackHistory history = new PlaybackHistory(tracks.directory().resolve("history.json"));
    // Command handlers and these fields belong to the Minecraft client thread.
    private static MusicMod instance;
    private boolean startupRuntimePromptHandled;
    private final PlaybackQueue queue = new PlaybackQueue();
    private Request loading;
    private EmoteSoundInstance activeSound;
    private ActiveTrack completed;
    private final Set<Long> attemptedOnCompletion = new HashSet<>();
    private ActiveTrack starting;
    private ActiveTrack pendingSwitch;
    private ActiveTrack owned;
    private long playbackRevision;
    private long pausedAt = -1;
    private EmoteSoundInstance pausedSound;
    private long pauseStartedAt;
    private final MusicHud hud = new MusicHud(this);
    float volume() { return MusicControls.volume(); }
    void volume(float gain) { MusicControls.volume(gain); }

    public static float trackGain(Object avatar, Object sound) {
        var mod = instance;
        if (mod == null) return 1f;
        var track = mod.starting != null ? mod.starting : mod.owned;
        return track != null && track.player() == avatar
                && track.animation().data().getRaw(SongPacket.OPUS_KEY) == sound
                ? mod.volume() : 1f;
    }

    @Override
    public void onInitializeClient() {
        instance = this;
        startupRuntimePromptHandled = Files.isRegularFile(runtimePromptDismissed);
        runtimeSetup.scan();
        hud.register();
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            runtimeSetup.cancel();
            loader.shutdownNow();
            sources.netease().close();
            try {
                history.shutdown();
            } catch (IOException e) {
                LOG.warn("Could not flush playback history", e);
            }
            hud.clear();
            StudioTrackArtwork.shutdown(client);
            StudioBackdrop.close();
            StudioNanoVG.shutdown();
        });
        try {
            Files.createDirectories(tracks.directory());
            history.load();
        } catch (IOException e) {
            LOG.warn("Could not initialize music files in {}", tracks.directory(), e);
        }
        try {
            searchHistory.load();
        } catch (IOException e) {
            LOG.warn("Could not load search history", e);
        }
        try { neteaseHistory.load(); }
        catch (IOException e) { LOG.warn("Could not load NetEase search history", e); }
        try { sources.netease().restoreSession(); }
        catch (IOException e) { LOG.warn("Could not restore saved NetEase login; sign in again to replace it"); }
        var category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("emotecraft_music", "music"));
        MusicControls.register(this, category);
        var openStudio = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.emotecraft_music.open_studio",
                InputConstants.KEY_K, category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            advancePlayback(client);
            hud.tick(client);
            maybeOfferRuntimeSetup(client);
            while (openStudio.consumeClick()) {
                if (client.gui.screen() == null) openStudio(client);
            }
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("emusic").executes(ctx -> open(ctx.getSource()))
                .then(literal("ui").executes(ctx -> open(ctx.getSource())))
                .then(literal("runtime").executes(ctx -> {
                    var client = ctx.getSource().getClient();
                    client.schedule(() -> openRuntimeSetup(client, client.gui.screen()));
                    return 1;
                }))
                .then(literal("play").then(argument("id", StringArgumentType.word())
                        .executes(ctx -> start(ctx.getSource().getClient(), StringArgumentType.getString(ctx, "id"), false, reporter(ctx.getSource())))))
                .then(literal("demo").executes(ctx -> start(ctx.getSource().getClient(), "demo", true, reporter(ctx.getSource()))))
                .then(literal("stop").executes(ctx -> stop(ctx.getSource().getClient(), reporter(ctx.getSource()))))
                .then(literal("list").executes(ctx -> list(ctx.getSource())))));
    }

    private void maybeOfferRuntimeSetup(Minecraft client) {
        if (startupRuntimePromptHandled || !(client.gui.screen() instanceof TitleScreen title)) return;
        boolean missing = false;
        for (var tool : RuntimeSetup.Tool.values()) {
            switch (runtimeSetup.status(tool).phase()) {
                case IDLE, SCANNING, DOWNLOADING, VERIFYING, INSTALLING -> { return; }
                case MISSING, FAILED, CANCELLED, UNSUPPORTED -> missing = true;
                case READY -> { }
            }
        }
        startupRuntimePromptHandled = true;
        if (missing) client.gui.setScreen(new RuntimeSetupScreen(title, runtimeSetup, this::rememberRuntimeDismissal));
    }

    private void rememberRuntimeDismissal() {
        for (var tool : RuntimeSetup.Tool.values()) {
            if (runtimeSetup.status(tool).phase() == RuntimeSetup.Phase.READY) continue;
            try {
                Files.createDirectories(runtimePromptDismissed.getParent());
                Files.createFile(runtimePromptDismissed);
            } catch (FileAlreadyExistsException ignored) {
                // Another game client for this instance already recorded the choice.
            } catch (IOException e) {
                LOG.warn("Could not remember runtime setup dismissal", e);
            }
            return;
        }
    }

    void openRuntimeSetup(Minecraft client, Screen parent) {
        startupRuntimePromptHandled = true;
        client.gui.setScreen(new RuntimeSetupScreen(parent, runtimeSetup));
    }

    private int open(FabricClientCommandSource source) {
        var client = source.getClient();
        // Chat closes after handling a command; schedule the screen for the next client tick.
        client.schedule(() -> openStudio(client));
        return 1;
    }

    private void openStudio(Minecraft client) {
        if (client.player != null) client.gui.setScreen(new MusicScreen(this));
    }

    MusicTracks tracks() {
        return tracks;
    }

    AudioSources sources() { return sources; }

    SearchHistory searchHistory(boolean netease) { return netease ? neteaseHistory : searchHistory; }

    void recordSearch(boolean netease, String keyword) {
        try {
            searchHistory(netease).record(keyword);
        } catch (IOException e) {
            LOG.warn("Could not save search history", e);
        }
    }

    PlaybackHistory history() { return history; }


    PlaybackQueue queue() { return queue; }

    long nextQueueId() {
        var mode = MusicControls.playbackMode();
        if (mode == PlaybackMode.LOOP_TRACK) return 0;
        var next = queue.nextInList(mode, attemptedOnCompletion);
        return next == null ? 0 : next.entry().id();
    }

    void confirmPlaylist(Minecraft client, Screen parent, Runnable play) {
        if (queue.size() == 0) {
            play.run();
            return;
        }
        client.gui.setScreen(new StudioConfirmation(tr("emotecraft_music.queue.play_playlist"),
                tr("emotecraft_music.queue.replace_hint"), tr("emotecraft_music.queue.replace_play"),
                tr("gui.cancel"), accepted -> {
                    client.gui.setScreen(parent);
                    if (accepted) play.run();
                }, () -> {}));
    }

    private static final net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId PLAYLIST_TOAST =
            new net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId();

    static void playlistNotice(Minecraft client, Component title, Component detail) {
        net.minecraft.client.gui.components.toasts.SystemToast.addOrUpdate(client.gui.toastManager(), PLAYLIST_TOAST, title, detail);
    }

    void playPlaylist(Minecraft client, java.util.List<TrackSource> songs, BiConsumer<Component, Boolean> report) {
        startPlaylist(client, songs, (message, failed) -> {
            report.accept(message, failed);
            if (failed) playlistNotice(client, tr("emotecraft_music.queue.playlist_notice_failed"), message);
        });
    }

    private void startPlaylist(Minecraft client, java.util.List<TrackSource> songs, BiConsumer<Component, Boolean> report) {
        if (songs.isEmpty()) {
            fail(report, tr("emotecraft_music.queue.playlist_empty"));
            return;
        }
        if (busy()) {
            fail(report, tr("emotecraft_music.playback.busy"));
            return;
        }
        LocalPlayer player = client.player;
        if (!(player instanceof IPlayerEntity emotes)) {
            fail(report, tr("emotecraft_music.playback.world_required"));
            return;
        }
        if (playing(client) == null && emotes.isPlayingEmote()) {
            fail(report, tr("emotecraft_music.playback.emote_active"));
            return;
        }
        clearContinuation();
        queue.replace(songs);
        MusicControls.setPlaybackMode(PlaybackMode.SEQUENTIAL);
        startPlaylistTrack(client, report, new java.util.HashSet<>());
    }

    private void startPlaylistTrack(Minecraft client, BiConsumer<Component, Boolean> report, java.util.Set<Long> attempted) {
        var selection = queue.nextInList(MusicControls.playbackMode(), attempted);
        if (selection == null) {
            fail(report, tr("emotecraft_music.queue.playlist_failed"));
            return;
        }
        long id = selection.entry().id();
        attempted.add(id);
        start(client, selection.source(), selection, (message, failed) -> {
            if (failed && queue.canStart(selection) && queue.hasLoadFailure(id)) {
                clearContinuation();
                startPlaylistTrack(client, report, attempted);
                return;
            }
            if (failed) {
                report.accept(message, true);
                return;
            }
            // The selection is committed only after Emotecraft accepts playback.
            boolean started = queue.currentListId() == id;
            var title = tr(started ? "emotecraft_music.queue.playlist_notice_started"
                    : "emotecraft_music.queue.playlist_notice_preparing");
            var track = MusicText.title(selection.source());
            playlistNotice(client, title, track);
            report.accept(started ? title.copy().append(": ").append(track) : message, false);
        });
    }

    int playQueue(Minecraft client, long id, BiConsumer<Component, Boolean> report) {
        return navigate(client, queue.select(id), report);
    }

    void nextTrack() { navigate(true); }
    void previousTrack() { navigate(false); }

    private void navigate(boolean forward) {
        var client = Minecraft.getInstance();
        navigate(client, forward ? queue.next(MusicControls.playbackMode()) : queue.previous(), chat(client));
    }

    private int navigate(Minecraft client, PlaybackQueue.Selection selection, BiConsumer<Component, Boolean> report) {
        if (selection == null) return fail(report, tr("emotecraft_music.queue.no_selection"));
        return start(client, selection.source(), selection, report);
    }

    private static BiConsumer<Component, Boolean> chat(Minecraft client) {
        return (message, failed) -> {
            if (failed && client.player != null) client.gui.chatListener().handleSystemMessage(
                    Component.literal("[Emotecraft Music] ").append(message), false);
        };
    }

    void stop(Minecraft client) {
        clearContinuation();
        if (loading != null) cancel();
        if (playing(client) != null) stop(client, chat(client));
        clearContinuation();
    }

    private void advancePlayback(Minecraft client) {
        if (loading != null && loading.player != client.player) cancel();
        if (owned != null && pausedAt >= 0) playing(client);
        if (owned != null && pausedAt < 0) {
            var current = MusicSoundClock.emusic$current();
            if (current != null && ((MusicSoundClock) current).emusic$avatar() == owned.player()
                    && ((MusicSoundClock) current).emusic$sound() ==
                    owned.animation().data().getRaw(SongPacket.OPUS_KEY)) {
                activeSound = current;
            }
            playing(client);
        }
        var finished = completed;
        if (finished == null) return;
        if (finished.player() != client.player) {
            clearContinuation();
            return;
        }
        if (busy()) return;
        var mode = MusicControls.playbackMode();
        if (mode == PlaybackMode.LOOP_TRACK) {
            clearContinuation();
            if (!((IPlayerEntity) finished.player()).isPlayingEmote()
                    && restartOwned(finished, 0, tr("emotecraft_music.queue.repeat_failed"), chat(client))) {
                hud.resumeLoop(client, finished.source(), finished.lyricStart(), finished.leadIn(), duration(finished.animation()));
            }
            return;
        }
        var next = queue.nextInList(mode, attemptedOnCompletion);
        if (next == null) {
            clearContinuation();
            return;
        }
        attemptedOnCompletion.add(next.entry().id());
        if (start(client, next.source(), next, 0, 0,
                progress -> sources.load(next.source(), progress), chat(client), true) == 0) clearContinuation();
    }

    private void clearContinuation() {
        completed = null;
        attemptedOnCompletion.clear();
    }

    int startPreset(Minecraft client, MusicPreset preset, BiConsumer<Component, Boolean> report) {
        try {
            var action = MusicChoreography.resolve(preset.actionId());
            AudioClip clip = preset.clip();
            long lyricStart = clip == null ? 0 : clip.startMillis();
            long leadIn = Math.max(0, -preset.actionOffsetTicks()) * 50L;
            return start(client, preset.source(), null, lyricStart, leadIn,
                    progress -> MusicChoreography.combine(sources.load(preset.source(), clip, progress), action, preset.actionOffsetTicks()), report);
        } catch (IOException | IllegalArgumentException e) {
            return fail(report, MusicText.failure(e, tr("emotecraft_music.preset.invalid_timing")));
        }
    }

    int startPrepared(Minecraft client, TrackSource source, Animation animation, BiConsumer<Component, Boolean> report) {
        return start(client, source, null, 0, 0, progress -> animation, report);
    }

    static MusicMod instance() { return instance; }
    MusicHud hud() { return hud; }

    boolean busy() {
        return loading != null;
    }

    long preparingQueueId() {
        return loading == null || loading.selection == null ? 0 : loading.selection.entry().id();
    }

    Component preparingStatus() {
        return loading == null ? null : loading.progress;
    }

    TrackSource preparing() {
        return loading == null ? null : loading.source;
    }

    TrackSource playing(Minecraft client) {
        var player = client.player;
        if (owned != null && pausedAt >= 0) {
            if (owned.player() == player && player instanceof IPlayerEntity emotes &&
                    (starting == owned || !emotes.isPlayingEmote())) return owned.source();
            // A world/player change or an externally started emote invalidates the suspended track.
            owned = null;
            pausedAt = -1;
            return null;
        }
        if (owned != null && (owned.player() != player || !(player instanceof IPlayerEntity emotes)
                || !emotes.isPlayingEmote() || (emotes.emotecraft$getEmote().getCurrentAnimationInstance() != null
                && emotes.emotecraft$getEmote().getCurrentAnimationInstance() != owned.animation()))) {
            if (owned.player() == player && player instanceof IPlayerEntity entity && !entity.isPlayingEmote()
                    && activeSound != null && activeSound.finished()) completed = owned;
            owned = null;
            activeSound = null;
        }
        return owned == null ? null : owned.source();
    }

    private EmoteSoundInstance ownedSound(Minecraft client) {
        if (playing(client) == null || pausedAt >= 0) return null;
        var audio = MusicSoundClock.emusic$current();
        if (audio == null || audio.isStopped() || audio.finished()) return null;
        var clock = (MusicSoundClock) audio;
        return clock.emusic$avatar() == owned.player()
                && clock.emusic$sound() == owned.animation().data().getRaw(SongPacket.OPUS_KEY)
                ? audio : null;
    }

    boolean hudPaused() { return pausedAt >= 0; }

    long hudPosition(Minecraft client) {
        if (pausedAt >= 0 && playing(client) != null) return pausedAt;
        var audio = ownedSound(client);
        if (audio == null) return -1;
        var clock = (MusicSoundClock) audio;
        long remaining = clock.emusic$remaining();
        if (remaining == Long.MAX_VALUE) return Math.max(0, clock.emusic$position().getAsInt() / 48L);

        // Emotecraft updates remaining on sound ticks using this same monotonic clock.
        // Include the time since that update so the HUD can advance on each render frame.
        long ticked = clock.emusic$ticked();
        long now = client.isPaused() ? ticked : Util.getMillis();
        long elapsed = Math.max(0, now - ticked);
        long duration = clock.emusic$sound().playable() / 48L;
        return Math.clamp(duration - remaining + elapsed, 0, duration);
    }

    record Playback(TrackSource source, long position, long duration, long revision, boolean paused) {
        boolean seekable() { return position >= 0 && duration > 0; }
    }

    private static long playbackDuration(OpusSound sound) {
        return sound.loopStart() == OpusSound.NO_LOOP ? sound.playable() / 48L : -1;
    }

    Playback playback(Minecraft client) {
        if (playing(client) == null) return null;
        if (!(owned.animation().data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound)) return null;
        long duration = playbackDuration(sound);
        long position = pausedAt;
        var audio = pausedAt >= 0 ? null : ownedSound(client);
        if (audio != null) {
            var clock = (MusicSoundClock) audio;
            long remaining = clock.emusic$remaining();
            position = remaining == Long.MAX_VALUE ? Math.max(0, clock.emusic$position().getAsInt() / 48L)
                    : Math.max(0, duration - remaining);
            if (remaining != Long.MAX_VALUE && !client.isPaused()) {
                // The upstream timer advances on sound ticks; interpolate only within one tick.
                position = Math.min(duration, position + Math.clamp(Util.getMillis() - clock.emusic$ticked(), 0, 50));
            }
        }
        return new Playback(owned.source(), position, duration, playbackRevision, pausedAt >= 0);
    }

    boolean seek(Minecraft client, long revision, long millis, BiConsumer<Component, Boolean> report) {
        Playback current = playback(client);
        if (busy() || current == null || current.revision() != revision || !current.seekable()) return false;
        long target = MusicTimeline.seekPosition(millis, current.duration());
        if (current.paused()) {
            pausedAt = target;
            playbackRevision++;
            return true;
        }
        var track = owned;
        if (((IPlayerEntity) track.player()).emotecraft$getEmote().getCurrentAnimationInstance() != track.animation()) return false;
        return restartOwned(track, target, tr("emotecraft_music.player.seek_failed"), report);
    }

    boolean togglePause(Minecraft client, BiConsumer<Component, Boolean> report) {
        Playback current = playback(client);
        if (busy() || current == null || current.position() < 0) return false;
        var track = owned;
        if (current.paused()) {
            long target = current.duration() < 0 ? pausedAt : MusicTimeline.seekPosition(pausedAt, current.duration());
            return restartOwned(track, target, tr("emotecraft_music.player.resume_failed"), report);
        }
        if (((IPlayerEntity) track.player()).emotecraft$getEmote().getCurrentAnimationInstance() != track.animation()) return false;
        // Stop the Emotecraft instance (including its avatar motion and network playback), but keep
        // the prepared animation, queue cursor and exact playback clock for continuation.
        if (!ClientEmoteAPI.stopEmote()) {
            report.accept(tr("emotecraft_music.player.pause_failed"), true);
            return false;
        }
        pausedAt = current.position();
        activeSound = null;
        clearContinuation();
        playbackRevision++;
        return true;
    }

    private boolean restartOwned(ActiveTrack track, long millis, Component failure, BiConsumer<Component, Boolean> report) {
        // Restart the same prepared animation at an Emotecraft tick offset, moving its audio and
        // choreography together without downloading, recording history or advancing the queue.
        starting = track;
        try {
            if (!ClientEmoteAPI.playEmote(track.animation(), millis / 50f)) {
                report.accept(failure, true);
                return false;
            }
            owned = track;
            pausedAt = -1;
            activeSound = null;
            clearContinuation();
            playbackRevision++;
            return true;
        } finally {
            starting = null;
        }
    }

    public static void syncPauseClock(Minecraft client) {
        if (instance != null) instance.updatePauseClock(client);
    }

    private void updatePauseClock(Minecraft client) {
        boolean paused = client.isPaused();
        if (!paused && pausedSound == null) return;
        var audio = ownedSound(client);
        if (paused) {
            if (pausedSound != audio) {
                pausedSound = audio;
                pauseStartedAt = Util.getMillis();
            }
        } else {
            if (audio == pausedSound) {
                var clock = (MusicSoundClock) audio;
                // Emotecraft subtracts wall-clock time since its last tick from remaining audio.
                // Move that timestamp forward by the portion of the interval spent paused.
                long lastTick = clock.emusic$ticked();
                long pausedMillis = Math.max(0, Util.getMillis() - Math.max(pauseStartedAt, lastTick));
                clock.emusic$ticked(lastTick + pausedMillis);
            }
            pausedSound = null;
        }
    }

    public static void renderHudBackdrop(net.minecraft.client.renderer.GameRenderer renderer) {
        if (instance != null) instance.hud.renderBackdrop(renderer);
    }

    // These hooks are local-client only; server-driven and remote emotes stay on the EC path.
    public static boolean startingMusic(Object player) {
        var mod = instance;
        return mod != null && mod.starting != null && mod.starting.player() == player;
    }

    public static boolean ownsPlayback(Object player) {
        var mod = instance;
        var client = Minecraft.getInstance();
        return mod != null && mod.pausedAt < 0 && player == client.player && mod.playing(client) != null;
    }

    public static boolean deferEmote(Animation animation, float tick) {
        var mod = instance;
        var client = Minecraft.getInstance();
        if (mod == null || !client.isSameThread() || client.player == null || mod.playing(client) == null) return false;
        // Only the specific start we issued may replace music without a user prompt.
        if (mod.starting != null && mod.starting.player() == client.player
                && mod.starting.animation() == animation) return false;
        var track = mod.owned;
        if (mod.pendingSwitch != null) return true;
        mod.pendingSwitch = track;
        // EC's wheel/list can close itself during the same input dispatch.
        client.schedule(() -> {
            if (mod.playing(client) == null || mod.owned != track || !client.gui.canInterruptScreen()) {
                mod.pendingSwitch = null;
                return;
            }
            var parent = client.gui.screen();
            client.gui.setScreen(new StudioConfirmation(tr("emotecraft_music.playback.switch_prompt"),
                    tr("emotecraft_music.playback.switch_detail", MusicText.title(track.source())),
                    tr("emotecraft_music.playback.switch_stop"), tr("emotecraft_music.playback.switch_keep"), confirmed -> {
                mod.pendingSwitch = null;
                client.gui.setScreen(client.player == track.player() ? parent : null);
                if (!confirmed || client.player != track.player()) return;
                var activeMusic = mod.playing(client);
                if (activeMusic != null && mod.owned != track) return;
                if (activeMusic == null && ((IPlayerEntity) track.player()).isPlayingEmote()) return;
                BiConsumer<Component, Boolean> report = (message, failed) -> {
                    if (failed) client.gui.chatListener().handleSystemMessage(Component.literal("[Emotecraft Music] ").append(message), false);
                };
                if (activeMusic != null && !mod.stopOwned((IPlayerEntity) track.player(), report)) return;
                mod.clearContinuation();
                if (mod.loading != null) mod.cancel();
                if (!ClientEmoteAPI.playEmote(animation, tick)) {
                    report.accept(tr("emotecraft_music.playback.switch_refused"), true);
                }
            }, () -> mod.pendingSwitch = null));
        });
        return true;
    }

    int start(Minecraft client, String id, boolean demo, BiConsumer<Component, Boolean> report) {
        if (!MusicTracks.validId(id)) return fail(report, tr("emotecraft_music.playback.bad_id"));
        return start(client, demo ? TrackSource.demo() : TrackSource.library(id), report);
    }

    int start(Minecraft client, TrackSource source, BiConsumer<Component, Boolean> report) {
        return start(client, source, null, report);
    }

    private int start(Minecraft client, TrackSource source, PlaybackQueue.Selection selection,
                      BiConsumer<Component, Boolean> report) {
        return start(client, source, selection, 0, 0, progress -> sources.load(source, progress), report);
    }

    @FunctionalInterface
    private interface TrackLoad { Animation load(Consumer<Component> progress) throws IOException, InterruptedException; }

    private int start(Minecraft client, TrackSource source, PlaybackQueue.Selection selection, long lyricStart, long leadIn, TrackLoad load,
                      BiConsumer<Component, Boolean> report) {
        return start(client, source, selection, lyricStart, leadIn, load, report, false);
    }

    private int start(Minecraft client, TrackSource source, PlaybackQueue.Selection selection, long lyricStart, long leadIn,
                      TrackLoad load, BiConsumer<Component, Boolean> report, boolean automatic) {
        if (loading != null && loading.player != client.player) cancel();
        if (loading != null) return fail(report, tr("emotecraft_music.playback.busy"));
        LocalPlayer player = client.player;
        if (!(player instanceof IPlayerEntity emotes)) return fail(report, tr("emotecraft_music.playback.world_required"));
        if (playing(client) == null && emotes.isPlayingEmote()) {
            return fail(report, tr("emotecraft_music.playback.emote_active"));
        }

        var request = new Request(player, source, selection, lyricStart, leadIn, automatic);
        loading = request;
        request.progress = tr("emotecraft_music.playback.loading", MusicText.title(source));
        request.task = loader.submit(() -> {
            try {
                Animation animation = load.load(message -> client.execute(() -> {
                    if (loading == request && client.player == request.player) request.progress = message;
                }));
                client.execute(() -> finish(client, request, source, animation, null, report));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                client.execute(() -> finish(client, request, source, null, e, report));
            } catch (IOException | RuntimeException e) {
                client.execute(() -> finish(client, request, source, null, e, report));
            }
        });
        report.accept(request.progress, false);
        return 1;
    }

    private void finish(Minecraft client, Request request, TrackSource source, Animation animation, Exception failure, BiConsumer<Component, Boolean> report) {
        if (loading != request) return;
        loading = null;
        // Never start a completed load in a different world or after the user has cancelled it.
        if (client.player != request.player) return;
        if (request.selection != null && !queue.canStart(request.selection)) return;
        if (failure != null) {
            if (request.selection != null) {
                queue.loadFailed(request.selection);
                if (completed != null && completed.player() == request.player) attemptedOnCompletion.add(request.selection.entry().id());
            }
            var message = MusicText.failure(failure, tr("emotecraft_music.playback.read_failed"));
            fail(report, request.automatic ? tr("emotecraft_music.queue.skipped", MusicText.title(source), message) : message);
            return;
        }
        var emotes = (IPlayerEntity) request.player;
        // Emotecraft checks whether the new start is allowed before its avatar hook
        // stops the previous emote and audio. Don't stop it ahead of that check.
        if (playing(client) == null && emotes.isPlayingEmote()) {
            clearContinuation();
            fail(report, tr("emotecraft_music.playback.emote_started"));
            return;
        }
        var track = new ActiveTrack(request.player, animation, source, request.lyricStart, request.leadIn);
        starting = track;
        try {
            if (!ClientEmoteAPI.playEmote(animation)) {
                clearContinuation();
                fail(report, tr("emotecraft_music.playback.start_refused"));
                return;
            }
            owned = track;
            pausedAt = -1;
            playbackRevision++;
            activeSound = null;
            clearContinuation();
            if (request.selection == null) queue.started(source);
            else queue.started(request.selection);
            hud.prepare(client, source, track.lyricStart(), track.leadIn(), duration(animation));
        } finally {
            starting = null;
        }
        var saved = history.record(source);
        report.accept(tr("emotecraft_music.playback.started"), false);
        saved.whenCompleteAsync((ignored, error) -> {
            if (error != null) {
                LOG.warn("Could not save playback history", error);
                if (client.player == request.player) report.accept(tr("emotecraft_music.playback.history_save_failed"), true);
            }
        }, client::execute);
    }

    private static long duration(Animation animation) {
        return animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound ? playbackDuration(sound) : -1;
    }

    int stop(Minecraft client, BiConsumer<Component, Boolean> report) {
        var player = client.player;
        clearContinuation();
        if (loading != null && loading.player == player) {
            cancel();
            report.accept(tr("emotecraft_music.playback.cancelled"), false);
            return 1;
        }
        if (playing(client) == null || !(player instanceof IPlayerEntity emotes)) {
            clearContinuation();
            return fail(report, tr("emotecraft_music.playback.nothing_to_stop"));
        }
        if (!stopOwned(emotes, report)) return 0;
        report.accept(tr("emotecraft_music.playback.stopped"), false);
        return 1;
    }

    private boolean stopOwned(IPlayerEntity emotes, BiConsumer<Component, Boolean> report) {
        if (pausedAt < 0) {
            if (emotes.emotecraft$getEmote().getCurrentAnimationInstance() != owned.animation()) {
                fail(report, tr("emotecraft_music.playback.starting"));
                return false;
            }
            if (!ClientEmoteAPI.stopEmote()) {
                fail(report, tr("emotecraft_music.playback.stop_refused"));
                return false;
            }
        }
        owned = null;
        pausedAt = -1;
        activeSound = null;
        clearContinuation();
        hud.stop();
        return true;
    }

    private void cancel() {
        var request = loading;
        loading = null;
        request.task.cancel(true);
    }

    private int list(FabricClientCommandSource source) {
        try {
            Files.createDirectories(tracks.directory());
            var names = tracks.list(41);
            feedback(source, tr("emotecraft_music.command.directory", tracks.directory().toString()));
            if (names.isEmpty()) feedback(source, tr("emotecraft_music.command.no_tracks"));
            else feedback(source, Component.literal(String.join(", ", names.subList(0, Math.min(40, names.size())))
                    + (names.size() > 40 ? ", …" : "")));
            return 1;
        } catch (IOException e) {
            return error(source, tr("emotecraft_music.command.directory_failed"));
        }
    }

    private static BiConsumer<Component, Boolean> reporter(FabricClientCommandSource source) {
        return (message, failed) -> {
            if (failed) error(source, message);
            else feedback(source, message);
        };
    }

    private static int fail(BiConsumer<Component, Boolean> report, Component message) {
        report.accept(message, true);
        return 0;
    }

    private static void feedback(FabricClientCommandSource source, Component message) {
        source.sendFeedback(Component.literal("[Emotecraft Music] ").append(message));
    }

    private static int error(FabricClientCommandSource source, Component message) {
        source.sendError(Component.literal("[Emotecraft Music] ").append(message));
        return 0;
    }

    private static final class Request {
        final LocalPlayer player;
        final TrackSource source;
        final PlaybackQueue.Selection selection;
        final boolean automatic;
        final long lyricStart, leadIn;
        Component progress;
        java.util.concurrent.Future<?> task;

        Request(LocalPlayer player, TrackSource source, PlaybackQueue.Selection selection, long lyricStart, long leadIn, boolean automatic) {
            this.player = player;
            this.source = source;
            this.selection = selection;
            this.automatic = automatic;
            this.lyricStart = lyricStart;
            this.leadIn = leadIn;
        }
    }

    private record ActiveTrack(LocalPlayer player, Animation animation, TrackSource source, long lyricStart, long leadIn) {}
}
