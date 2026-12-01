package dev.emotecraftmusic;

import java.util.Objects;
import java.util.UUID;

record MusicPreset(UUID id, String name, TrackSource source, UUID actionId, int startMillis,
                   int lengthMillis, int actionOffsetTicks) {
    static final int MAX_NAME = 80;
    static final int MAX_OFFSET_TICKS = 600;

    MusicPreset {
        Objects.requireNonNull(id);
        Objects.requireNonNull(source);
        Objects.requireNonNull(actionId);
        name = Objects.requireNonNull(name).strip();
        if (name.isBlank() || name.length() > MAX_NAME || startMillis < 0 || lengthMillis < 0 || (startMillis > 0 && lengthMillis == 0)
                || lengthMillis > AudioClip.MAX_DURATION_MILLIS
                || actionOffsetTicks < -MAX_OFFSET_TICKS || actionOffsetTicks > MAX_OFFSET_TICKS) {
            throw new IllegalArgumentException("Invalid music preset");
        }
    }

    AudioClip clip() {
        return lengthMillis == 0 ? null : new AudioClip(startMillis, (long) startMillis + lengthMillis, 0, 0);
    }
}
