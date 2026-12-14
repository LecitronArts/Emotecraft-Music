package dev.emotecraftmusic;

import com.google.gson.JsonObject;
import com.zigythebird.playeranimcore.animation.Animation;
import com.zigythebird.playeranimcore.loading.UniversalAnimLoader;
import io.github.kosmx.emotes.common.CommonData;
import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.netty.buffer.Unpooled;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

final class MusicTracks {
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final String EXTENSION = ".opus";
    // Allow 1,000 KiB of Ogg Opus. The wire format is different, so also check the actual packets.
    static final int MAX_FILE_BYTES = 1_000 * 1024;
    private static final int SAMPLES_PER_TICK = 48_000 / 20;
    private final Path directory;

    MusicTracks(Path directory) {
        this.directory = directory;
    }

    Path directory() {
        return directory;
    }

    static OpusSound sound(Animation animation) throws IOException {
        if (animation.data().getRaw(SongPacket.OPUS_KEY) instanceof OpusSound sound) return sound;
        throw new MusicText.Failure("emotecraft_music.error.empty_track");
    }

    TrackSource saveClip(TrackSource source, Animation animation) throws IOException {
        Files.createDirectories(directory);
        String slug = source.title().replaceFirst("\\.[^.]+$", "").toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (slug.isBlank()) slug = "clip";
        slug = slug.substring(0, Math.min(46, slug.length()));
        String id = slug + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path staging = Files.createTempFile(directory, "emusic-clip-", ".tmp");
        try {
            sound(animation).write(staging);
            if (Files.size(staging) > MAX_FILE_BYTES) throw new MusicText.Failure("emotecraft_music.error.track_size");
            Files.move(staging, directory.resolve(id + EXTENSION));
            return new TrackSource(TrackSource.Kind.LIBRARY, id, source.title());
        } finally { Files.deleteIfExists(staging); }
    }

    static boolean validId(String name) {
        return ID.matcher(name).matches();
    }

    List<String> list(int limit) throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(EXTENSION))
                    .map(name -> name.substring(0, name.length() - EXTENSION.length()))
                    .filter(MusicTracks::validId)
                    .limit(limit)
                    .sorted()
                    .toList();
        }
    }

    Path sourceFile(String id) throws IOException {
        if (!validId(id)) throw new MusicText.Failure("emotecraft_music.error.id");
        Path path = directory.resolve(id + EXTENSION);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new MusicText.Failure("emotecraft_music.error.track_missing", id + EXTENSION);
        }
        return path;
    }

    Animation load(String id) throws IOException {
        try (InputStream input = Files.newInputStream(sourceFile(id), LinkOption.NOFOLLOW_LINKS)) {
            return checkedAnimation(id, readSound(input));
        }
    }

    Animation external(Path path, int maxSeconds) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            var sound = readSound(input);
            if (sound.playable() > maxSeconds * 48_000) throw new MusicText.Failure("emotecraft_music.error.track_duration", maxSeconds);
            return externalReplay(sound);
        }
    }

    static Animation externalReplay(OpusSound sound) throws IOException {
        // An independent emote UUID keeps repeated sends distinct on the wire.
        return checkedAnimation("external_audio", sound);
    }

    static Animation fileTransferReplay(OpusSound sound, UUID uuid) throws IOException {
        return checkedAnimation("file_transfer", sound, uuid);
    }

    static Animation imageReplay(OpusSound sound) throws IOException {
        return checkedAnimation("sstv_image", sound, SstvEmote.newId());
    }

    static Animation voice(Path opus) throws IOException {
        try (InputStream input = Files.newInputStream(opus)) {
            return checkedAnimation("voice_chat", readSound(input), VoiceEmote.newId());
        }
    }

    private static Animation checkedAnimation(String id, OpusSound sound) throws IOException {
        return checkedAnimation(id, sound, MusicPlayback.newId());
    }

    private static Animation checkedAnimation(String id, OpusSound sound, UUID uuid) throws IOException {
        var animation = create(id, sound, uuid);
        verifyPacketBudget(new EmotePacket.Builder().configureToStreamEmote(animation).build(), PacketBound.SERVER);
        verifyPacketBudget(new EmotePacket.Builder().configureToStreamEmote(animation, new UUID(0, 0)).build(), PacketBound.CLIENT);
        return animation;
    }

    static final class PacketBudgetExceeded extends MusicText.Failure {
        PacketBudgetExceeded() { super("emotecraft_music.error.packet_size"); }
    }

    static int streamPacketBytes(Animation animation) throws IOException {
        return verifyPacketBudget(new EmotePacket.Builder().configureToStreamEmote(animation).build(), PacketBound.SERVER);
    }

    private static int verifyPacketBudget(EmotePacket packet, PacketBound target) throws IOException {
        var buffer = Unpooled.buffer();
        try {
            packet.write(buffer, target);
            if (!packet.data.skippedPackets.isEmpty() || buffer.readableBytes() > CommonData.MAX_PACKET_SIZE) {
                throw new PacketBudgetExceeded();
            }
            return buffer.readableBytes();
        } finally {
            buffer.release();
        }
    }

    Animation demo() throws IOException {
        try (InputStream input = MusicTracks.class.getResourceAsStream("/assets/emotecraft_music/demo.opus")) {
            if (input == null) throw new MusicText.Failure("emotecraft_music.error.demo_missing");
            return create("demo", readSound(input), MusicPlayback.newId());
        }
    }

    private static OpusSound readSound(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        if (bytes.length > MAX_FILE_BYTES) throw new MusicText.Failure("emotecraft_music.error.track_size");
        OpusSound sound = OpusSound.read(new ByteArrayInputStream(bytes));
        if (sound.playable() <= 0) throw new MusicText.Failure("emotecraft_music.error.empty_track");
        return sound;
    }

    private static Animation create(String id, OpusSound sound, UUID uuid) throws IOException {
        // Positive one-shot clock, with no transforms on the player. Emotecraft uses its time to play the Opus track.
        int ticks = Math.ceilDiv(sound.playable(), SAMPLES_PER_TICK) + 2;
        var metadata = new JsonObject();
        metadata.addProperty("uuid", uuid.toString());
        var name = new JsonObject();
        name.addProperty("text", "Music: " + id);
        metadata.add("name", name);
        var clip = new JsonObject();
        clip.addProperty("animation_length", ticks / 20.0);
        clip.addProperty("loop", false);
        clip.add("player_animation_library", metadata);
        clip.add("bones", new JsonObject());
        var clips = new JsonObject();
        clips.add(id, clip);
        var root = new JsonObject();
        root.add("animations", clips);
        Animation animation = UniversalAnimLoader.loadAnimations(root).get(id);
        if (animation == null) throw new MusicText.Failure("emotecraft_music.error.emote_build");
        animation.data().put(SongPacket.OPUS_KEY, sound);
        return animation;
    }
}
