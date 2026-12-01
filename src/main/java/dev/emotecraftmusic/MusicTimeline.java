package dev.emotecraftmusic;

final class MusicTimeline {
    private MusicTimeline() {}

    static long seekPosition(long millis, long duration) {
        // Allow the emote and its decoded sound to start before reaching EOF.
        return Math.clamp(millis, 0, Math.max(0, duration - 300));
    }

    static float animateProgress(float current, float target, long elapsedNanos) {
        if (elapsedNanos <= 0) return current;
        // Exponential settling is frame-rate independent and keeps the capsule moving smoothly.
        float amount = 1 - (float) Math.exp(-elapsedNanos / 180_000_000.0);
        return Math.fma(target - current, Math.clamp(amount, 0, 1), current);
    }

    static float progress(long position, long duration) {
        return duration > 0 ? Math.clamp(position, 0, duration) / (float) duration : 0;
    }

    static String time(long millis) {
        if (millis < 0) return "--:--";
        long seconds = millis / 1000;
        return (seconds / 60) + ":" + (seconds % 60 < 10 ? "0" : "") + (seconds % 60);
    }
}
