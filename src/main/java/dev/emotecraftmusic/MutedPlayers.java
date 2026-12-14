package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Client-local mute list keyed by stable player UUIDs. */
final class MutedPlayers {
    private final Path file;
    private final Set<UUID> players = new HashSet<>();

    MutedPlayers(Path file) {
        this.file = file;
        if (!Files.isRegularFile(file)) return;
        try {
            for (var line : Files.readAllLines(file)) {
                try { players.add(UUID.fromString(line.trim())); }
                catch (IllegalArgumentException ignored) { }
            }
        } catch (IOException e) {
            System.getLogger(MutedPlayers.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not load muted player list", e);
        }
    }

    boolean contains(UUID player) { return players.contains(player); }

    boolean set(UUID player, boolean muted) throws IOException {
        boolean changed = muted ? players.add(player) : players.remove(player);
        if (!changed) return false;
        try {
            Files.createDirectories(file.getParent());
            var contents = players.stream().map(UUID::toString).sorted().toList();
            Files.write(file, contents);
            return true;
        } catch (IOException e) {
            if (muted) players.remove(player);
            else players.add(player);
            throw e;
        }
    }

    Set<UUID> snapshot() { return Set.copyOf(players); }
}
