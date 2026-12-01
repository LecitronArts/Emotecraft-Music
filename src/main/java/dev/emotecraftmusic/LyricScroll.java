package dev.emotecraftmusic;

/** A one-way pan along a lyric, driven by audio time (so it freezes with the track). */
final class LyricScroll {
    private LyricScroll() {}

    static float offset(float overflow, long elapsed, long duration) {
        long hold = Math.min(520, duration / 5);
        float travel = Math.max(1, Math.min(Math.max(550, overflow * 24), duration - hold * 2));
        float t = Math.clamp((elapsed - hold) / travel, 0, 1);
        // Mostly linear for readability, with softened takeoff and landing.
        float eased = t < .1f ? t * t / .18f : t > .9f ? 1 - (1 - t) * (1 - t) / .18f : (t - .05f) / .9f;
        return overflow * eased;
    }
}
