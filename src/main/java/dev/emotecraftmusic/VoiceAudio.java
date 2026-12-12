package dev.emotecraftmusic;

import org.lwjgl.openal.ALUtil;
import org.lwjgl.system.MemoryStack;

import java.util.Arrays;
import java.util.List;

import static org.lwjgl.openal.AL10.AL_FORMAT_MONO16;
import static org.lwjgl.openal.ALC10.ALC_NO_ERROR;
import static org.lwjgl.openal.ALC10.alcGetError;
import static org.lwjgl.openal.ALC10.alcGetIntegerv;
import static org.lwjgl.openal.ALC11.*;

final class VoiceAudio {
    private static final int CAPTURE_BUFFER = VoiceEmote.RATE / 2;

    static List<String> microphones() {
        var list = ALUtil.getStringList(0, ALC_CAPTURE_DEVICE_SPECIFIER);
        return list == null ? List.of() : list.stream().filter(s -> !s.isBlank()).distinct().toList();
    }

    static final class Recording {
        enum Command { HOLD, RELEASE, CANCEL }
        volatile Command command = Command.HOLD;
        volatile int samples;
        volatile float peak;

        short[] capture(String microphone, int gain) throws InterruptedException {
            if (command != Command.HOLD) return null;
            long device = alcCaptureOpenDevice(microphone.isEmpty() ? (CharSequence) null : microphone,
                    VoiceEmote.RATE, AL_FORMAT_MONO16, CAPTURE_BUFFER);
            if (device == 0) throw new IllegalStateException("Could not open the selected microphone");
            short[] pcm = new short[VoiceEmote.MAX_SAMPLES];
            try (var stack = MemoryStack.stackPush()) {
                if (command != Command.HOLD) return null;
                var pending = stack.mallocInt(1);
                alcCaptureStart(device);
                check(device);
                try {
                    while (samples < pcm.length && command != Command.CANCEL) {
                        boolean released = command == Command.RELEASE;
                        alcGetIntegerv(device, ALC_CAPTURE_SAMPLES, pending);
                        check(device);
                        int count = Math.min(pending.get(0), pcm.length - samples);
                        if (count > 0) {
                            try (var batch = MemoryStack.stackPush()) {
                                var buffer = batch.mallocShort(count);
                                alcCaptureSamples(device, buffer, count);
                                check(device);
                                buffer.get(pcm, samples, count);
                            }
                            int max = applyGain(pcm, samples, count, gain);
                            peak = Math.max(peak * .65f, max / 32768f);
                            samples += count;
                        }
                        if (released) break;
                        Thread.sleep(12);
                    }
                } finally {
                    alcCaptureStop(device);
                }
            } finally {
                alcCaptureCloseDevice(device);
                peak = 0;
            }
            while (command == Command.HOLD) Thread.sleep(15);
            return command == Command.RELEASE && samples >= VoiceEmote.RATE / 10
                    ? Arrays.copyOf(pcm, samples) : null;
        }
    }

    static int applyGain(short[] pcm, int offset, int count, int gainPercent) {
        int peak = 0;
        float gain = gainPercent / 100f;
        for (int i = offset; i < offset + count; i++) {
            int sample = Math.clamp(Math.round(pcm[i] * gain), Short.MIN_VALUE, Short.MAX_VALUE);
            pcm[i] = (short) sample;
            peak = Math.max(peak, Math.abs(sample));
        }
        return peak;
    }

    private static void check(long device) {
        if (alcGetError(device) != ALC_NO_ERROR) throw new IllegalStateException("OpenAL capture failed");
    }
}
