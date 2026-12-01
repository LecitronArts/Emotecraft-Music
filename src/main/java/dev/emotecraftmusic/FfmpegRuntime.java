package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Path;

final class FfmpegRuntime {
    private final BundledExecutable bundled;

    FfmpegRuntime(Path cache) {
        bundled = new BundledExecutable(cache, "ffmpeg", "ffmpeg-win-x64-[0-9.]+\\.exe");
    }

    String executable() throws IOException {
        if (!bundledPlatform()) return "ffmpeg";
        try {
            return bundled.executable();
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.error.ffmpeg_prepare");
        }
    }

    static boolean bundledPlatform() { return BundledExecutable.windowsX64(); }
}
