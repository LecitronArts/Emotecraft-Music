package dev.emotecraftmusic;

/** Display-only spacing. Search terms, file paths, links and history entries keep their original values. */
final class StudioTypography {
    private StudioTypography() {}

    static String separateScripts(String text) {
        StringBuilder spaced = null;
        int previous = -1;
        for (int i = 0; i < text.length();) {
            int current = text.codePointAt(i);
            if (previous >= 0 && ((isHan(previous) && isLatinOrDigit(current))
                    || (isLatinOrDigit(previous) && isHan(current)))) {
                if (spaced == null) spaced = new StringBuilder(text.length() + 8).append(text, 0, i);
                spaced.append(' ');
            }
            if (spaced != null) spaced.appendCodePoint(current);
            previous = current;
            i += Character.charCount(current);
        }
        return spaced == null ? text : spaced.toString();
    }

    private static boolean isHan(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN && Character.isLetter(codePoint);
    }

    private static boolean isLatinOrDigit(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.LATIN && Character.isLetter(codePoint)
                || codePoint >= '0' && codePoint <= '9';
    }
}
