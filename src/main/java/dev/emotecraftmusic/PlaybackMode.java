package dev.emotecraftmusic;

/** Controls natural continuation; explicit transport actions still take precedence. */
enum PlaybackMode {
    SEQUENTIAL("sequential"), LOOP_QUEUE("loop_queue"), LOOP_TRACK("loop_track"), SHUFFLE("shuffle");

    private final String key;

    PlaybackMode(String key) { this.key = key; }

    String key() { return key; }

    PlaybackMode next() {
        return switch (this) {
            case SEQUENTIAL -> LOOP_QUEUE;
            case LOOP_QUEUE -> LOOP_TRACK;
            case LOOP_TRACK -> SHUFFLE;
            case SHUFFLE -> SEQUENTIAL;
        };
    }

    static PlaybackMode fromKey(String key) {
        for (PlaybackMode mode : values()) if (mode.key.equals(key)) return mode;
        return SEQUENTIAL;
    }
}
