package io.github.betapetey.eventtrail.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The longest text each name list column holds (Owner C4 B, 12-03: widened while the format is open), and the one
 * way a longer text is made to fit. A text over its cap is never refused and its row is never dropped: it is stored
 * shortened, ending in {@link #MARK} and the first 16 hex digits of the SHA-256 of the whole text's UTF-8 bytes, so
 * the result is exactly at the cap, two different long texts with the same beginning stay two different entries, and
 * the same long text always gives the same stored text (so a lookup that shortens its search text the same way finds
 * it). A text at or under its cap is kept exactly.
 *
 * <p>Caps are in characters (Unicode code points, as VARCHAR counts them on MySQL utf8mb4 and PostgreSQL) for the
 * indexed columns, and in UTF-8 bytes for the block state (MySQL MEDIUMTEXT counts bytes). SQLite has no length
 * limit; the same caps apply there, so every database stores the same text.</p>
 */
public final class StoredListText {
    /** Server ids are checked at config load; the list column is VARCHAR(64). */
    public static final int SERVER_ID_CHARS = 64;
    /** EventTrail's own action codes (a fixed set, all far shorter). */
    public static final int ACTION_CHARS = 64;
    /** A player's UUID (36) or the environment id. */
    public static final int PLAYER_UUID_CHARS = 64;
    /** A player's indexed name: the audit model already bounds it to 512 UTF-16 units, so it is never shortened. */
    public static final int PLAYER_NAME_CHARS = 512;
    /** A dimension id: twice the longest known case (256 characters). */
    public static final int WORLD_CHARS = 512;
    /**
     * A block state or other subject identity: 16 times the longest known case (65 536 bytes). A backstop only (own
     * check M3): the writer refuses any single entry over 256 KiB at admission (an older limit, unchanged), and a
     * text over 1 MiB of UTF-8 is far over that, so no admitted row reaches this cap today. "Never dropped" holds up
     * to that entry-size limit.
     */
    public static final int BLOCK_STATE_UTF8_BYTES = 1_048_576;

    /** Starts the end of every shortened text; only lower-case letters and '-', so a shortened dimension id stays a
     * valid resource location. */
    public static final String MARK = "--eventtrail-shortened-";
    private static final int HASH_HEX_DIGITS = 16;
    /** Length of the mark plus its hash: 39 characters, ASCII. */
    public static final int MARK_LENGTH = MARK.length() + HASH_HEX_DIGITS;
    /** The mark and its hash at the very end ({@code \z}: a text ending in a line break after them is not marked). */
    private static final Pattern MARKED =
            Pattern.compile(Pattern.quote(MARK) + "[0-9a-f]{" + HASH_HEX_DIGITS + "}\\z");

    private StoredListText() {
    }

    /** {@code text} as a column capped at {@code maxCodePoints} characters stores it. */
    public static String fitCharacters(String text, int maxCodePoints) {
        if (text == null) return null;
        if (maxCodePoints <= MARK_LENGTH) throw new IllegalArgumentException("cap too small for the mark");
        if (text.length() <= maxCodePoints || text.codePointCount(0, text.length()) <= maxCodePoints) return text;
        int keep = maxCodePoints - MARK_LENGTH;
        return text.substring(0, text.offsetByCodePoints(0, keep)) + mark(text);
    }

    /** {@code text} as a column capped at {@code maxBytes} UTF-8 bytes stores it. */
    public static String fitUtf8Bytes(String text, int maxBytes) {
        if (text == null) return null;
        if (maxBytes <= MARK_LENGTH) throw new IllegalArgumentException("cap too small for the mark");
        // A Java char is at most 3 UTF-8 bytes (a surrogate pair is 4 bytes for 2 chars).
        if ((long) text.length() * 3L <= maxBytes || utf8Length(text) <= maxBytes) return text;
        int budget = maxBytes - MARK_LENGTH;
        int used = 0;
        int end = 0;
        while (end < text.length()) {
            int codePoint = text.codePointAt(end);
            int bytes = utf8Bytes(codePoint);
            if (used + bytes > budget) break;
            used += bytes;
            end += Character.charCount(codePoint);
        }
        return text.substring(0, end) + mark(text);
    }

    /** True when {@code text} ends in the mark a shortened text carries. */
    public static boolean isShortened(String text) {
        return text != null && text.length() >= MARK_LENGTH && MARKED.matcher(text).find();
    }

    /** {@link #MARK} and the first 16 hex digits of the SHA-256 of the whole text's UTF-8 bytes. */
    static String mark(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return MARK + HexFormat.of().formatHex(Arrays.copyOf(digest, HASH_HEX_DIGITS / 2));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is unavailable", missing);
        }
    }

    /** UTF-8 length as the JDBC drivers send the text (a lone surrogate becomes one '?' byte). */
    public static long utf8Length(String text) {
        long bytes = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            bytes += utf8Bytes(codePoint);
            index += Character.charCount(codePoint);
        }
        return bytes;
    }

    private static int utf8Bytes(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        if (Character.isSurrogate((char) codePoint) && codePoint <= 0xFFFF) return 1;
        if (codePoint < 0x10000) return 3;
        return 4;
    }
}
