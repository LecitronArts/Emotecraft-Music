package dev.emotecraftmusic;

import java.util.LinkedHashSet;
import java.util.UUID;

/** Recent local emotes whose play packets may be relayed back to this client. */
final class LocalPlaybackEchoes {
    private static final int MAX_RECENT_PLAYS = 128;
    private final LinkedHashSet<Play> recent = new LinkedHashSet<>();

    synchronized boolean remember(UUID player, UUID animation) {
        var play = new Play(player, animation);
        boolean alreadyRemembered = recent.remove(play);
        recent.add(play);
        if (recent.size() > MAX_RECENT_PLAYS) recent.removeFirst();
        return !alreadyRemembered;
    }

    synchronized void forget(UUID player, UUID animation) {
        recent.remove(new Play(player, animation));
    }

    synchronized boolean isEcho(UUID player, UUID animation, boolean forced) {
        return !forced && recent.contains(new Play(player, animation));
    }

    synchronized void clear() { recent.clear(); }

    private record Play(UUID player, UUID animation) {}
}
