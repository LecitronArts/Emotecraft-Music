package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;

import java.util.UUID;

/** Identifies image audio before playback, including after an Emotecraft relay. */
final class SstvEmote {
    private static final long NAMESPACE = 0x656d737374760001L;

    private SstvEmote() {}

    static UUID newId() { return new UUID(NAMESPACE, UUID.randomUUID().getLeastSignificantBits()); }

    static boolean matches(Animation animation) {
        return animation != null && animation.uuid().getMostSignificantBits() == NAMESPACE
                && animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound
                && sound.loopStart() == OpusSound.NO_LOOP && sound.playable() > 0;
    }
}
