package dev.emotecraftmusic;

/** Time-based scrolling in GUI pixels. New destinations start at the sampled position,
 * carrying forward compatible velocity without overshooting the new destination. */
final class LyricViewportMotion {
    private final float limit;
    private float origin, target, tangent;
    private long start, duration;

    LyricViewportMotion(float offset, float limit) {
        this.limit = limit;
        origin = target = Math.clamp(offset, 0, limit);
    }

    float target() { return target; }

    boolean browse(double delta, long now, boolean reduced) {
        if (limit == 0 || !Double.isFinite(delta) || delta == 0) return false;
        moveTo((float) Math.clamp(target + delta, 0, limit), now, reduced, true);
        return true;
    }

    void follow(float offset, long now, boolean reduced) {
        moveTo(Math.clamp(offset, 0, limit), now, reduced, false);
    }

    private void moveTo(float next, long now, boolean reduced, boolean manual) {
        if (reduced) {
            origin = target = next;
            duration = 0;
            return;
        }
        if (next == target) return;
        float t = progress(now);
        float p = interpolate(t);
        float distance = next - p;
        // Derivative of the outgoing cubic, in pixels per nanosecond.
        float velocity = t >= 1 ? 0 : (1 - t) * (tangent * (1 - 3 * t) + 6 * t * (target - origin)) / duration;
        long millis = manual ? 180 : Math.clamp(180 + Math.round(Math.abs(distance) * 1.15f), 200, 340);
        duration = distance == 0 ? 0 : millis * 1_000_000L;
        // A normalized starting slope in [0, 3] keeps the cubic monotone. On a
        // reversal discard the old velocity rather than drifting past the pointer's intent.
        float slope = distance == 0 ? 0 : Math.clamp(velocity * duration / distance, 0, 3);
        if (manual && t >= 1) slope = 1.35f;
        tangent = distance * slope;
        origin = p;
        target = next;
        start = now;
    }

    float position(long now, boolean reduced) {
        if (reduced) {
            origin = target;
            duration = 0;
        }
        return interpolate(progress(now));
    }

    private float progress(long now) {
        return duration == 0 ? 1 : Math.clamp((now - start) / (float) duration, 0, 1);
    }

    private float interpolate(float t) {
        if (t >= 1) return target;
        float rest = 1 - t;
        return Math.clamp(origin + (target - origin) * t * t * (3 - 2 * t) + tangent * t * rest * rest,
                Math.min(origin, target), Math.max(origin, target));
    }
}
