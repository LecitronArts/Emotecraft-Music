package dev.emotecraftmusic;

import com.google.gson.JsonParser;
import com.zigythebird.playeranimcore.loading.UniversalAnimLoader;
import io.github.kosmx.emotes.common.network.EmotePacket;
import io.github.kosmx.emotes.common.network.PacketBound;
import io.github.kosmx.emotes.common.network.objects.SongPacket;
import io.github.kosmx.emotes.common.opus.OpusSound;
import io.netty.buffer.Unpooled;

import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class MusicPresetSmoke {
    public static void main(String[] args) throws Exception {
        var dir = Files.createTempDirectory("music-preset-smoke-");
        var path = dir.resolve("music-presets.json");
        try {
            var preset = new MusicPreset(UUID.randomUUID(), "副歌", TrackSource.demo(), UUID.randomUUID(), 500, 700, -3);
            var store = new MusicPresetStore(path);
            store.put(preset);
            String current = Files.readString(path);
            String retired = current.substring(current.indexOf('{'), current.lastIndexOf('}') + 1)
                    .replace("\"DEMO\"", "\"NETEASE\"").replace(preset.id().toString(), UUID.randomUUID().toString());
            Files.writeString(path, current.substring(0, current.lastIndexOf(']')) + "," + retired + "]");
            store = new MusicPresetStore(path);
            store.load();
            check(store.entries().equals(java.util.List.of(preset)), "persistent preset survives retired tracks");
            check(preset.clip().equals(new AudioClip(500, 1200, 0, 0)), "shared clip bounds");
            store.delete(preset.id());
            store.load();
            check(store.entries().isEmpty(), "persistent delete");
            var music = new MusicTracks(dir).demo();
            var action = UniversalAnimLoader.loadAnimations(JsonParser.parseString("""
                    {"animations":{"pose":{"animation_length":1.0,"loop":true,"bones":{"head":{"rotation":{"0.0":[35,0,0],"0.5":[10,0,0],"1.0":[0,0,0]}}}}}}
                    """).getAsJsonObject()).get("pose");
            var original = sound(music);
            for (int offset : new int[]{-3, 0, 5, 40}) {
                var combined = MusicChoreography.combine(music, action, offset);
                var server = roundTrip(new EmotePacket.Builder().configureToStreamEmote(combined).build(), PacketBound.SERVER);
                var listener = roundTrip(new EmotePacket.Builder().configureToStreamEmote(server.data.emoteData, UUID.randomUUID()).build(), PacketBound.CLIENT);
                var result = listener.data.emoteData;
                check(result.uuid().equals(combined.uuid()), "wire UUID");
                check(MusicPlayback.isDuplicate(result, combined, false), "choreography repeats retain playback identity");
                var restarted = MusicPlayback.restart(combined);
                check(!MusicPlayback.isDuplicate(restarted, combined, false), "choreography seek starts a new playback");
                check(restarted.boneAnimations() == combined.boneAnimations() && restarted.keyFrames() == combined.keyFrames()
                        && restarted.length() == combined.length(), "choreography restart retains action timing");
                check(result.boneAnimations().get("head").rotationKeyFrames().getLastXAxisKeyframeTime()
                        == action.boneAnimations().get("head").rotationKeyFrames().getLastXAxisKeyframeTime() + Math.max(offset, 0), "wire action offset");
                if (offset > 0) {
                    var frames = result.boneAnimations().get("head").rotationKeyFrames().xKeyframes();
                    var hold = com.zigythebird.playeranimcore.animation.keyframe.Keyframe.getKeyframeAtTime(frames, offset / 2f);
                    check(hold.startValue().equals(java.util.List.of(org.redlance.mocha.parser.ast.FloatExpression.ZERO))
                            && hold.startValue().equals(hold.endValue()), "wire lead-in holds neutral rotation");
                }
                int delaySamples = Math.max(-offset, 0) * 2400;
                var audio = sound(result);
                check(audio.playable() == original.playable() + delaySamples, "wire audio offset");
                if (offset < 0) {
                    var originalPcm = original.decoded().get(10, TimeUnit.SECONDS).samples();
                    var pcm = audio.decoded().get(10, TimeUnit.SECONDS).samples();
                    check(pcm.length == originalPcm.length + delaySamples, "decoded lead duration");
                    for (int i = 0; i < delaySamples - audio.preSkip(); i++) check(Math.abs(pcm[i]) <= 4, "initial lead is silent");
                }
            }
            System.out.println("PASS persistent preset and deletion, exact clip bounds, +/- action offsets through both network directions, decoded silent lead-in");
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(dir);
        }
    }

    private static OpusSound sound(com.zigythebird.playeranimcore.animation.Animation animation) {
        return (OpusSound) animation.data().getRaw(SongPacket.OPUS_KEY);
    }

    private static EmotePacket roundTrip(EmotePacket packet, PacketBound direction) {
        var buffer = Unpooled.buffer();
        try {
            packet.write(buffer, direction);
            check(packet.data.skippedPackets.isEmpty(), "all packet pieces written");
            return new EmotePacket(buffer, direction);
        } finally { buffer.release(); }
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }
}
