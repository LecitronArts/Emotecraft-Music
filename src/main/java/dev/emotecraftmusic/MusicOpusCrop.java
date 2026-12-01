package dev.emotecraftmusic;

import io.github.kosmx.emotes.common.opus.OpusFormatException;
import io.github.kosmx.emotes.common.opus.OpusPackets;
import io.github.kosmx.emotes.common.opus.OpusSound;

import java.util.Arrays;

/** Sample-accurate slicing without re-encoding eligible, non-looping Opus streams. */
final class MusicOpusCrop {
    private static final int SAMPLES_PER_MILLISECOND = OpusPackets.SAMPLE_RATE / 1000;
    // Keep at least 80 ms of decoder warm-up before the cut when available (RFC 7845 搂4.2).
    private static final int PREROLL = 80 * SAMPLES_PER_MILLISECOND;

    private MusicOpusCrop() {}

    static OpusSound slice(OpusSound source, AudioClip clip) throws OpusFormatException {
        if (clip.startMillis() >= Math.ceilDiv(source.playable(), SAMPLES_PER_MILLISECOND)) return null;
        int startSample = (int) clip.startMillis() * SAMPLES_PER_MILLISECOND;
        int start = source.preSkip() + startSample;
        int end = source.preSkip() + (int) Math.min(source.playable(), startSample + clip.durationMillis() * SAMPLES_PER_MILLISECOND);
        int latestFirst = Math.max(0, start - PREROLL);
        int firstPacket = 0;
        int firstSample = 0;
        int packetEnd = 0;
        int packet = 0;
        byte[] originalData = source.data();
        while (packet < source.packetCount() && packetEnd < end) {
            if (packetEnd <= latestFirst) {
                firstPacket = packet;
                firstSample = packetEnd;
            }
            int length = OpusPackets.sampleCount(originalData, source.offset(packet), source.length(packet), OpusPackets.SAMPLE_RATE);
            if (length <= 0) return null;
            packetEnd += length;
            packet++;
        }
        if (packetEnd < end || packet <= firstPacket) return null;
        int firstByte = source.offset(firstPacket);
        int lastByte = source.offset(packet - 1) + source.length(packet - 1);
        int[] offsets = new int[packet - firstPacket + 1];
        for (int i = firstPacket; i < packet; i++) offsets[i - firstPacket] = source.offset(i) - firstByte;
        offsets[offsets.length - 1] = lastByte - firstByte;
        var sliced = new OpusSound(start - firstSample, packetEnd - end, source.outputGain(),
                trackGain(source), null, Arrays.copyOfRange(originalData, firstByte, lastByte), offsets);
        return sliced.playable() == end - start ? sliced : null;
    }

    private static Integer trackGain(OpusSound source) {
        String gain = source.comment("R128_TRACK_GAIN");
        if (gain == null) return null;
        try { return Integer.valueOf(gain.strip()); }
        catch (NumberFormatException ignored) { return null; }
    }
}
