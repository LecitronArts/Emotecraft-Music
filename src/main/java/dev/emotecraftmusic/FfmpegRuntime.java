package dev.emotecraftmusic;

import java.io.IOException;
import java.nio.file.Path;

final class FfmpegRuntime {
    private final RuntimeSetup runtime;

    FfmpegRuntime(Path cache) { this(new RuntimeSetup(cache)); }

    FfmpegRuntime(RuntimeSetup runtime) { this.runtime = runtime; }

    String executable() throws IOException {
        try {
            return runtime.executable(RuntimeSetup.Tool.FFMPEG);
        } catch (IOException e) {
            throw new MusicText.Failure(e, "emotecraft_music.error.ffmpeg_prepare");
        }
    }
}
