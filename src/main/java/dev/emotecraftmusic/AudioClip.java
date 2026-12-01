package dev.emotecraftmusic;

/** Half-open source range with linear fades, in milliseconds. */
record AudioClip(long startMillis, long endMillis, long fadeInMillis, long fadeOutMillis) {
    static final long MAX_DURATION_MILLIS = 360_000;

    AudioClip {
        if (startMillis < 0 || endMillis <= startMillis || endMillis - startMillis > MAX_DURATION_MILLIS) {
            throw new IllegalArgumentException("Invalid clip range");
        }
        long length = endMillis - startMillis;
        if (fadeInMillis < 0 || fadeInMillis > length || fadeOutMillis < 0 || fadeOutMillis > length - fadeInMillis) {
            throw new IllegalArgumentException("Invalid clip fades");
        }
    }

    long durationMillis() {
        return endMillis - startMillis;
    }

    /** Nominal Opus target, capped at the encoder's file budget. VBR output can differ. */
    long estimatedBytes() {
        return Math.min(MusicTracks.MAX_FILE_BYTES, (durationMillis() * AudioSources.MAX_OPUS_STREAM_RATE + 7_999) / 8_000);
    }
}
