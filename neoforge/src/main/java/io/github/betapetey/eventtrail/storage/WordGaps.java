package io.github.betapetey.eventtrail.storage;

import java.util.ArrayList;
import java.util.List;

/**
 * What counts as white space, in a stored search name and in a typed lookup alike: every space, tab and line end that Java
 * knows, also the wide space of Chinese and Japanese keyboards and the three that never break a line. (An old sign for a
 * new line, U+0085, isn't one for Java.) A name in the log can hold any of them, and most people can only type the
 * ordinary one.
 */
public final class WordGaps {
    /** @param start where the word begins in the whole text */
    public record Word(String text, int start) {
    }

    private WordGaps() {
    }

    public static boolean isGap(char character) {
        // The first question leaves out the three that never break a line, the second one tabs and line ends.
        return Character.isWhitespace(character) || Character.isSpaceChar(character);
    }

    /** The text with one ordinary space for each run of white space. */
    public static String squeeze(String text) {
        StringBuilder squeezed = new StringBuilder(text.length());
        boolean afterGap = false;
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            boolean gap = isGap(character);
            if (!gap) squeezed.append(character);
            else if (!afterGap) squeezed.append(' ');
            afterGap = gap;
        }
        return squeezed.toString();
    }

    public static List<Word> words(String text) {
        List<Word> words = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            boolean gap = i == text.length() || isGap(text.charAt(i));
            if (gap && start >= 0) {
                words.add(new Word(text.substring(start, i), start));
                start = -1;
            } else if (!gap && start < 0) {
                start = i;
            }
        }
        return words;
    }

    public static String[] split(String text) {
        return words(text).stream().map(Word::text).toArray(String[]::new);
    }
}
