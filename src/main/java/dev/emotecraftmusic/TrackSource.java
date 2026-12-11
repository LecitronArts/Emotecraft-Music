package dev.emotecraftmusic;

import java.util.Objects;

record TrackSource(Kind kind, String value, String title) {
    static final int MAX_VALUE_LENGTH = 8192;

    enum Kind { LIBRARY, DEMO, FILE, URL, SOURCE, NETEASE_ONLINE, CHAT_SPEECH }

    TrackSource {
        Objects.requireNonNull(kind);
        if (value == null || value.isBlank() || value.length() > MAX_VALUE_LENGTH) throw new IllegalArgumentException("Invalid audio source.");
        if (title == null || title.isBlank()) title = kind.name();
        title = title.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        if (title.length() > 180) title = title.substring(0, 180);
    }

    boolean isOnlineSong() { return kind == Kind.SOURCE || kind == Kind.NETEASE_ONLINE; }

    // The retired provider's track IDs cannot be resolved by an arbitrary installed script.
    static boolean isRetiredTrackEntry(com.google.gson.JsonElement entry) {
        return entry instanceof com.google.gson.JsonObject record
                && record.get("source") instanceof com.google.gson.JsonObject track
                && track.get("kind") instanceof com.google.gson.JsonPrimitive kind
                && kind.isString() && "NETEASE".equals(kind.getAsString());
    }

    static TrackSource library(String id) { return new TrackSource(Kind.LIBRARY, id, id); }
    static TrackSource chatSpeech() { return new TrackSource(Kind.CHAT_SPEECH, "chat_speech", "Chat speech"); }
    static TrackSource demo() { return new TrackSource(Kind.DEMO, "demo", "Demo"); }
}
