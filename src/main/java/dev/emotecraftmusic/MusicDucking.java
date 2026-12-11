package dev.emotecraftmusic;

/** Client-thread envelope for the temporary background-music gain. */
final class MusicDucking {
    static final float DUCKED_GAIN = 0f;
    static final long ATTACK_MS = 450;
    static final long RELEASE_MS = 900;

    private float gain = 1f;
    private float from = 1f;
    private float target = 1f;
    private long started;

    float gain() { return gain; }

    boolean update(boolean playing, long now) {
        float previous = gain;
        if (gain != target) {
            long duration = target == DUCKED_GAIN ? ATTACK_MS : RELEASE_MS;
            float t = Math.clamp((now - started) / (float) duration, 0f, 1f);
            gain = t == 1f ? target : from + (target - from) * (t * t * (3f - 2f * t));
        }
        float desired = playing ? DUCKED_GAIN : 1f;
        if (desired != target) {
            from = gain;
            target = desired;
            started = now;
        }
        return gain != previous;
    }
}
