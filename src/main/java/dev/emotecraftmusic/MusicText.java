package dev.emotecraftmusic;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.io.IOException;

final class MusicText {
    private MusicText() {}

    static MutableComponent tr(String key, Object... args) {
        return Component.translatable(key, args);
    }

    static Component title(TrackSource source) {
        return switch (source.kind()) {
            case DEMO -> tr("emotecraft_music.track.demo");
            default -> Component.literal(source.title());
        };
    }

    static Component failure(Exception exception, Component fallback) {
        return exception instanceof Failure localized ? localized.message() : fallback;
    }

    // Store translation arguments without resolving them on the I/O thread.
    static class Failure extends IOException {
        private final String key;
        private final Object[] arguments;
        private final String fallback;

        Failure(String key, Object... arguments) {
            this(null, key, arguments);
        }

        Failure(Throwable cause, String key, Object... arguments) {
            this(cause, key, arguments, null);
        }

        private Failure(Throwable cause, String key, Object[] arguments, String fallback) {
            super(key, cause);
            this.key = key;
            this.fallback = fallback;
            this.arguments = arguments;
        }

        static Failure withFallback(String key, String fallback, Object... arguments) {
            return new Failure(null, key, arguments, fallback);
        }

        Component message() {
            return fallback == null ? tr(key, arguments) : Component.translatableWithFallback(key, fallback, arguments);
        }
    }
}
