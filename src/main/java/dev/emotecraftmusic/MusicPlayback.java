package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import com.zigythebird.playeranimcore.animation.ExtraAnimationData;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;

import java.util.UUID;

/** Identifies one intentional music start across Emotecraft relays and tracking repeats. */
final class MusicPlayback {
    private static final long NAMESPACE = 0x656d6d7573696301L;

    private MusicPlayback() {}

    static UUID newId() {
        return new UUID(NAMESPACE, UUID.randomUUID().getLeastSignificantBits());
    }

    static boolean matches(Animation animation) {
        return animation != null && animation.uuid().getMostSignificantBits() == NAMESPACE
                && animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound
                && sound.loopStart() == OpusSound.NO_LOOP && sound.playable() > 0;
    }

    static boolean isDuplicate(Animation incoming, Animation active, boolean forced) {
        return !forced && active != null && matches(incoming) && incoming.uuid().equals(active.uuid());
    }

    static Animation restart(Animation animation) {
        var metadata = animation.data().copy();
        metadata.put(ExtraAnimationData.UUID_KEY, newId());
        return new Animation(metadata, animation.length(), animation.loopType(), animation.boneAnimations(),
                animation.keyFrames(), animation.bones(), animation.parents());
    }
}
