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
            case CHAT_SPEECH -> tr("emotecraft_music.chat_speech.title");
            default -> Component.literal(source.title());
        };
    }

    static Component trackMetadata(TrackSource source) {
        String platform = "";
        boolean vip = false;
        if (source.isOnlineSong()) {
            try {
                var track = OnlineTrackDetails.track(source);
                platform = track.platform();
                vip = "wy".equals(platform) && "1".equals(OnlineTrackDetails.field(track.info(), "fee"));
            } catch (IOException ignored) {
                // Old or unreadable metadata still has a known source kind.
            }
        }
        var origin = switch (platform) {
            case "wy" -> tr("emotecraft_music.hud.source.netease_online");
            case "kw", "kg", "tx", "mg" -> tr("emotecraft_music.track.platform." + platform);
            default -> tr("emotecraft_music.hud.source." + source.kind().name().toLowerCase(java.util.Locale.ROOT));
        };
        return vip ? Component.literal("VIP · ").append(origin) : origin;
    }

    record TrackCaption(Component title, Component subtitle) {}

    static TrackCaption trackCaption(TrackSource source) {
        if (source.isOnlineSong()) {
            try {
                var info = OnlineTrackDetails.track(source).info();
                String name = OnlineTrackDetails.field(info, "name");
                String artist = OnlineTrackDetails.field(info, "singer");
                Component provider = trackMetadata(source);
                return new TrackCaption(name.isBlank() ? listName(source) : Component.literal(name),
                        artist.isBlank() ? provider : Component.literal(artist).append(" · ").append(provider));
            } catch (IOException | IllegalArgumentException ignored) { }
        }
        return new TrackCaption(listName(source), trackMetadata(source));
    }

    static Component listTitle(TrackSource source) {
        return trackMetadata(source).copy().append(" | ").append(listName(source));
    }

    private static Component listName(TrackSource source) {
        Component name = title(source);
        if (source.kind() == TrackSource.Kind.SOURCE) {
            // Older catalog entries already include an English platform suffix.
            try {
                String suffix = switch (CustomMusicSources.payload(source.value()).platform()) {
                    case "kw" -> " · Kuwo";
                    case "kg" -> " · Kugou";
                    case "tx" -> " · QQ Music";
                    default -> "";
                };
                String raw = source.title();
                if (!suffix.isEmpty() && raw.endsWith(suffix) && raw.length() > suffix.length())
                    name = Component.literal(raw.substring(0, raw.length() - suffix.length()));
            } catch (IOException ignored) { }
        }
        return name;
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
