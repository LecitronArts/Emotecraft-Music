package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import com.zigythebird.playeranimcore.animation.ExtraAnimationData;
import com.zigythebird.playeranimcore.animation.keyframe.BoneAnimation;
import com.zigythebird.playeranimcore.animation.keyframe.Keyframe;
import com.zigythebird.playeranimcore.animation.keyframe.KeyframeStack;
import com.zigythebird.playeranimcore.animation.keyframe.event.data.CustomInstructionKeyframeData;
import com.zigythebird.playeranimcore.animation.keyframe.event.data.ParticleKeyframeData;
import com.zigythebird.playeranimcore.animation.keyframe.event.data.SoundKeyframeData;
import io.github.kosmx.emotes.common.CommonData;
import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.github.kosmx.emotes.main.EmoteHolder;
import io.netty.buffer.Unpooled;
import net.minecraft.network.chat.Component;
import org.redlance.mocha.parser.ast.Expression;
import org.redlance.mocha.parser.ast.FloatExpression;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static dev.emotecraftmusic.MusicText.tr;

final class MusicChoreography {
    record Action(UUID id, Component title, String search) {}

    private static final int SAMPLES_PER_TICK = 2_400;
    private static final byte[] SILENCE_20_MS = {(byte) 0xf8, (byte) 0xff, (byte) 0xfe};
    private static final byte[] SILENCE_10_MS = {(byte) 0xf0, (byte) 0xff, (byte) 0xfe};

    private static final List<Expression> ZERO = List.of(FloatExpression.ZERO);
    private static final List<Expression> ONE = List.of(FloatExpression.ONE);

    private MusicChoreography() {}

    // Resolve on the client thread. The selected Animation can then be used by the audio loader.
    static Animation resolve(UUID id) throws IOException {
        EmoteHolder holder = EmoteHolder.getEmoteFromUuid(id);
        if (holder == null || holder.getEmote() == null) {
            throw new MusicText.Failure("emotecraft_music.preset.missing_action");
        }
        return holder.getEmote();
    }

    static Component title(UUID id) {
        EmoteHolder holder = EmoteHolder.getEmoteFromUuid(id);
        return holder == null ? tr("emotecraft_music.preset.missing_action") : holder.name;
    }

    static List<Action> actions() {
        return EmoteHolder.list.values().stream()
                .filter(holder -> holder.getEmote() != null)
                .map(holder -> new Action(holder.getUuid(), holder.name,
                        holder.name.getString() + ' ' + holder.author.getString() + ' '
                                + (holder.fileName == null ? "" : holder.fileName.getString()) + ' ' + holder.getUuid()))
                .sorted(Comparator.comparing((Action action) -> action.title().getString(), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Action::id))
                .toList();
    }

    /** A positive offset delays the action. A negative offset prepends silence on the shared wire timeline. */
    static Animation combine(Animation music, Animation action, int actionOffsetTicks) throws IOException {
        if (actionOffsetTicks < -MusicPreset.MAX_OFFSET_TICKS || actionOffsetTicks > MusicPreset.MAX_OFFSET_TICKS
                || !Float.isFinite(action.length()) || action.length() <= 0) {
            throw new MusicText.Failure("emotecraft_music.preset.invalid_timing");
        }
        if (!(music.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound audio)) {
            throw new MusicText.Failure("emotecraft_music.error.empty_track");
        }
        if (actionOffsetTicks < 0) audio = prependSilence(audio, -actionOffsetTicks);
        int delay = Math.max(0, actionOffsetTicks);
        var metadata = action.data().copy();
        metadata.data().remove(SongPacket.NBS_KEY);
        metadata.put(SongPacket.OPUS_KEY, audio);
        metadata.put(ExtraAnimationData.UUID_KEY, MusicPlayback.newId());
        float length = Math.max(Math.ceilDiv(audio.playable(), SAMPLES_PER_TICK) + 2, action.length() + delay);
        // Keep the one-shot network animation alive for both tracks even if the action used an explicit end tick.
        metadata.put(ExtraAnimationData.END_TICK_KEY, length);
        var animation = new Animation(metadata, length, Animation.LoopType.PLAY_ONCE,
                delay == 0 ? action.boneAnimations() : delayBones(action, delay),
                delay == 0 ? action.keyFrames() : delayEvents(action.keyFrames(), delay), action.bones(), action.parents());
        verifyBudget(new EmotePacket.Builder().configureToStreamEmote(animation).build(), PacketBound.SERVER);
        verifyBudget(new EmotePacket.Builder().configureToStreamEmote(animation, new UUID(0, 0)).build(), PacketBound.CLIENT);
        return animation;
    }

    private static void verifyBudget(EmotePacket packet, PacketBound bound) throws IOException {
        var buffer = Unpooled.buffer();
        try {
            packet.write(buffer, bound);
            if (!packet.data.skippedPackets.isEmpty() || buffer.readableBytes() > CommonData.MAX_PACKET_SIZE) {
                throw new MusicText.Failure("emotecraft_music.preset.packet_size");
            }
        } catch (RuntimeException e) {
            throw new MusicText.Failure(e, "emotecraft_music.preset.incompatible_action");
        } finally {
            buffer.release();
        }
    }

    private static HashMap<String, BoneAnimation> delayBones(Animation animation, int ticks) {
        var shifted = new HashMap<String, BoneAnimation>();
        animation.boneAnimations().forEach((name, bone) -> shifted.put(name, new BoneAnimation(
                delayStack(bone.rotationKeyFrames(), ticks, ZERO), delayStack(bone.positionKeyFrames(), ticks, ZERO),
                delayStack(bone.scaleKeyFrames(), ticks, ONE), delayFrames(bone.bendKeyFrames(), ticks, ZERO))));
        return shifted;
    }

    private static KeyframeStack delayStack(KeyframeStack stack, int ticks, List<Expression> neutral) {
        return new KeyframeStack(delayFrames(stack.xKeyframes(), ticks, neutral), delayFrames(stack.yKeyframes(), ticks, neutral),
                delayFrames(stack.zKeyframes(), ticks, neutral));
    }

    private static List<Keyframe> delayFrames(List<Keyframe> frames, int ticks, List<Expression> neutral) {
        if (frames.isEmpty()) return frames;
        // Keyframe lengths are deltas. Hold the channel default until the original timeline starts.
        var delayed = new ArrayList<Keyframe>(frames.size() + 1);
        delayed.add(new Keyframe(ticks, neutral, neutral));
        delayed.addAll(frames);
        return delayed;
    }

    private static Animation.Keyframes delayEvents(Animation.Keyframes events, int ticks) {
        return new Animation.Keyframes(
                Arrays.stream(events.sounds()).map(event -> new SoundKeyframeData(event.getStartTick() + ticks, event.getSound()))
                        .toArray(SoundKeyframeData[]::new),
                Arrays.stream(events.particles()).map(event -> new ParticleKeyframeData(event.getStartTick() + ticks,
                        event.getEffect(), event.getLocator(), event.script())).toArray(ParticleKeyframeData[]::new),
                Arrays.stream(events.customInstructions()).map(event -> new CustomInstructionKeyframeData(
                        event.getStartTick() + ticks, event.getInstructions())).toArray(CustomInstructionKeyframeData[]::new));
    }

    private static OpusSound prependSilence(OpusSound audio, int ticks) throws IOException {
        // libopus emits these mono silence packets at 48 kHz. Two 20 ms and one 10 ms packet equal one game tick.
        // Keep the original Opus packets, output gain, pre-skip and end trim. Start the shared timeline at tick zero.
        int packets = ticks * 3;
        int bytes = packets * SILENCE_20_MS.length;
        byte[] data = new byte[bytes + audio.data().length];
        int[] offsets = new int[packets + audio.packetCount() + 1];
        for (int i = 0; i < packets; i++) {
            byte[] packet = i % 3 == 2 ? SILENCE_10_MS : SILENCE_20_MS;
            offsets[i] = i * packet.length;
            System.arraycopy(packet, 0, data, offsets[i], packet.length);
        }
        System.arraycopy(audio.data(), 0, data, bytes, audio.data().length);
        for (int i = 0; i < audio.packetCount(); i++) offsets[packets + i] = bytes + audio.offset(i);
        offsets[offsets.length - 1] = data.length;
        Integer r128Gain = parseTrackGain(audio.comment("R128_TRACK_GAIN"));
        Integer loop = audio.loopStart() == OpusSound.NO_LOOP ? null : audio.loopStart() + ticks * SAMPLES_PER_TICK;
        try {
            return new OpusSound(audio.preSkip(), audio.endTrim(), audio.outputGain(), r128Gain, loop, data, offsets);
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.preset.packet_size");
        }
    }

    private static Integer parseTrackGain(String value) {
        return Optional.ofNullable(value).map(gain -> {
            try { return Integer.valueOf(gain.strip()); }
            catch (NumberFormatException e) { return null; }
        }).orElse(null);
    }
}
