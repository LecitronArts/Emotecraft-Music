package dev.emotecraftmusic;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Caption content for the shared playback panel during local chat speech. */
final class ChatSpeechCaption {
    static final int HEIGHT = 72;
    private static final int INSET = 16, LABEL_Y = 14;
    private static final int CAPTION_SIZE = 17, FOCUS_Y = 36, LINE_STEP = 19;
    private static final float PREVIEW_OPACITY = .58f;
    private static final long CHANGE = 210_000_000L;
    private String message;
    private List<Caption> captions = List.of();
    private long duration, position, changed;
    private float layoutScale;
    private int layoutWidth;
    private int current, previous;
    private boolean ended;

    void prepare(String message, long duration) {
        clear();
        this.message = message;
        this.duration = Math.max(1, duration);
    }

    boolean present() { return message != null; }

    boolean ended() { return present() && ended; }

    void stop() { ended = true; }

    void position(long audioPosition) { position = audioPosition; }

    void clear() {
        message = null;
        captions = List.of();
        layoutScale = 0;
        position = 0;
        current = previous = -1;
        ended = false;
    }

    void draw(GuiGraphicsExtractor g, StudioNanoVG font, float scale, int width, float alpha, float height) {
        if (layoutScale != scale || layoutWidth != width) {
            captions = wrap(message, text -> font.width(text, CAPTION_SIZE) <= width - INSET * 2);
            layoutScale = scale;
            layoutWidth = width;
            current = previous = -1;
        }
        if (captions.isEmpty()) return;

        boolean reduced = StudioMotion.reduced();
        int index = captionAt(captions, position, duration);
        if (index != current) {
            previous = !reduced && index == current + 1 ? current : -1;
            current = index;
            changed = System.nanoTime();
        }

        float oldOpacity = StudioSkin.opacity(alpha);
        g.enableScissor(0, 0, width, (int) Math.ceil(height));
        try {
            String label = MusicText.tr("emotecraft_music.chat_speech.title").getString();
            drawCentered(g, font, label, width, LABEL_Y, 11, 0xffaee9df);

            g.enableScissor(INSET, 24, width - INSET, HEIGHT - 5);
            try {
                drawTranscript(g, font, width, reduced);
            } finally {
                g.disableScissor();
            }
        } finally {
            g.disableScissor();
            StudioSkin.opacity(oldOpacity);
        }
    }

    private void drawTranscript(GuiGraphicsExtractor g, StudioNanoVG font, int width, boolean reduced) {
        if (captions.size() == 1) {
            drawCaption(g, font, width, current, 43, 1);
            return;
        }

        float slide = reduced || previous < 0 ? 1 : StudioMotion.ease(StudioMotion.elapsed(changed, CHANGE));
        float offset = LINE_STEP * (1 - slide);
        if (slide < 1) {
            drawCaption(g, font, width, previous, FOCUS_Y - LINE_STEP * slide, 1 - slide);
        }
        drawCaption(g, font, width, current, FOCUS_Y + offset, Math.fma(1 - PREVIEW_OPACITY, slide, PREVIEW_OPACITY));
        if (current + 1 < captions.size()) {
            drawCaption(g, font, width, current + 1, FOCUS_Y + LINE_STEP + offset, PREVIEW_OPACITY * slide);
        }
    }

    private void drawCaption(GuiGraphicsExtractor g, StudioNanoVG font, int width, int index, float y, float opacity) {
        int alpha = Math.round(opacity * 255);
        if (alpha == 0) return;
        drawCentered(g, font, captions.get(index).text(), width, y, CAPTION_SIZE, alpha << 24 | 0xf5fafb);
    }

    private static void drawCentered(GuiGraphicsExtractor g, StudioNanoVG font, String text, int width,
                                     float y, int size, int color) {
        font.draw(g, text, (width - font.width(text, size)) / 2f, y, color, size);
    }

    // Prefer natural line breaks. Use grapheme boundaries for a long unbroken token.
    static List<Caption> wrap(String source, java.util.function.Predicate<String> fits) {
        String text = source.strip();
        var lines = BreakIterator.getLineInstance(Locale.ROOT);
        var characters = BreakIterator.getCharacterInstance(Locale.ROOT);
        lines.setText(text);
        characters.setText(text);
        var result = new ArrayList<Caption>();
        int total = 0;
        for (int start = 0; start < text.length();) {
            int end = start;
            for (int next = lines.following(start); next != BreakIterator.DONE; next = lines.next()) {
                if (!fits.test(text.substring(start, next).stripTrailing())) break;
                end = next;
            }
            if (end == start) {
                for (int next = characters.following(start); next != BreakIterator.DONE; next = characters.next()) {
                    if (!fits.test(text.substring(start, next))) break;
                    end = next;
                }
                if (end == start) end = characters.following(start);
            }
            String part = text.substring(start, end).strip();
            if (!part.isEmpty()) {
                // A relative estimate only. The synthesizer supplies audio duration, not cue times.
                total += Math.max(1, part.codePoints().filter(Character::isLetterOrDigit).count());
                result.add(new Caption(part, total));
            }
            start = end;
        }
        return result;
    }

    static int captionAt(List<Caption> captions, long position, long duration) {
        int last = captions.size() - 1;
        double offset = Math.clamp(position, 0, duration) / (double) duration * captions.get(last).endWeight();
        for (int i = 0; i < last; i++) if (offset < captions.get(i).endWeight()) return i;
        return last;
    }

    record Caption(String text, int endWeight) {}
}
