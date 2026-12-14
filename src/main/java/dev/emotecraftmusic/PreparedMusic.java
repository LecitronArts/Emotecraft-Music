package dev.emotecraftmusic;

import com.zigythebird.playeranimcore.animation.Animation;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Keeps Emotecraft's soft-cached PCM alive for startup and subsequent seeks. */
record PreparedMusic(Animation animation, OpusSound.DecodedSound pcm) {
    private static final int MAX_ATTEMPTS = 21;
    private static final long RETRY_MILLIS = 100;

    PreparedMusic restart() {
        return new PreparedMusic(MusicPlayback.restart(animation), pcm);
    }

    static PreparedMusic decode(Animation animation) throws IOException, InterruptedException {
        if (!(animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound audio)) {
            return new PreparedMusic(animation, null);
        }
        return new PreparedMusic(animation, awaitDecoded(audio::decoded));
    }

    static OpusSound.DecodedSound awaitDecoded(
            Function<BooleanSupplier, CompletableFuture<OpusSound.DecodedSound>> request)
            throws IOException, InterruptedException {
        var cancelled = new AtomicBoolean();
        try {
            for (int attempt = 1; ; attempt++) {
                if (Thread.interrupted()) throw new InterruptedException();
                try {
                    return request.apply(cancelled::get).get();
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof RejectedExecutionException) || attempt >= MAX_ATTEMPTS) {
                        throw new IOException("Could not decode music before playback", e.getCause());
                    }
                    // The shared Emotecraft executor may be serving remote emotes. Only retry queue rejection.
                    Thread.sleep(RETRY_MILLIS);
                }
            }
        } catch (InterruptedException e) {
            cancelled.set(true);
            throw e;
        }
    }
}
