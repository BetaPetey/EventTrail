package io.github.betapetey.eventtrail;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Turns the bytes of the settings file into text, so that a letter such as ü is right whether the file was saved as
 * UTF-8 or in the older encoding of Windows, where every byte is one letter.
 */
final class EventTrailConfigText {
    /** Some Windows editors put this at the start of a UTF-8 file. Nobody sees it. */
    private static final byte[] MARK = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private static final String MARK_AS_TEXT = "\uFEFF";

    private EventTrailConfigText() {}

    /**
     * The whole file as text. The mark is taken off when a setting follows it in the same line: it would become part
     * of that setting's name, and a retention.days in the first line would quietly count as missing. An editor can
     * have put it there more than once.
     *
     * @param markTakenOff run when a first line counts that wouldn't have with the mark
     */
    static String read(byte[] contents, Runnable markTakenOff) {
        int start = 0;
        while (isMarkAt(contents, start)) start += MARK.length;
        if (start == 0) return decode(contents);

        String text = decode(Arrays.copyOfRange(contents, start, contents.length));
        int first = 0;
        while (first < text.length() && " \t\f".indexOf(text.charAt(first)) >= 0) first++;
        // Alone in its line, the mark has hidden nothing.
        if (first == text.length() || "\r\n".indexOf(text.charAt(first)) >= 0) return text;
        // Before a comment the mark stays, because the formatter would lose that comment without it. The line then
        // reads as an unknown setting. If it ends in a backslash, it swallows the line after it.
        if (text.charAt(first) == '#' || text.charAt(first) == '!') return MARK_AS_TEXT + text;
        markTakenOff.run();
        return text;
    }

    private static boolean isMarkAt(byte[] contents, int start) {
        return contents.length >= start + MARK.length
                && Arrays.equals(contents, start, start + MARK.length, MARK, 0, MARK.length);
    }

    /**
     * One comment line, looked at by itself. A comment has no value that has to be read the same everywhere, so it
     * keeps its letters also in a file whose other lines are in the other encoding.
     *
     * @param line the line with every byte as one letter
     */
    static String commentLine(String line) {
        return decode(line.getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * One decision for all the bytes: UTF-8 if every one of them fits, else each byte is one letter. A decoder that
     * mends what doesn't fit would put a wrong letter into a password.
     */
    private static String decode(byte[] bytes) {
        String text = asUtf8(bytes);
        return text != null ? text : new String(bytes, StandardCharsets.ISO_8859_1);
    }

    /** Whether every byte of the file fits, with or without the mark. Then nobody has to guess a letter. */
    static boolean isUtf8(byte[] contents) {
        return asUtf8(contents) != null;
    }

    private static String asUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notUtf8) {
            return null;
        }
    }
}
