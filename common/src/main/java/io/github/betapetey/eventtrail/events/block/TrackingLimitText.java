package io.github.betapetey.eventtrail.events.block;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Subject text of a tracking-limit summary row (Owner rule, 10:13 PM 12-06: whenever an EventTrail tracking limit is
 * reached, a summary row names the player, what, where, how many, and that the detail was not recorded, plus one
 * server-log warning). The row is a place or break row whose subject is the operation {@link #TECHNICAL_IDENTITY}
 * at the area's centre; this text, the one a lookup shows, carries the count, the source, the limit and the area:
 * <ul>
 *   <li>"5,000 blocks with Copy-Paste Gadget (block-by-block detail not recorded: size limit; area 100 64 200 to 140
 *       80 260)": the count is exact;</li>
 *   <li>"at least 5,000 blocks with ...": the count is a lower bound;</li>
 *   <li>"1 block with Building Gadget (block-by-block detail not recorded: per-player limit)": an area of one block
 *       (min = max) leaves the area part out; the row's own coordinates are that block.</li>
 * </ul>
 * The source is a fixed label the caller writes in code ({@link #isSourceLabel}), never an item's custom name, so
 * player text never enters the row text. The payload format is unchanged; the production codec and the audit record
 * accept exactly the texts {@link #presentation} produces ({@link #isPresentation}). The longest text is 218
 * characters, under the 256-character display bound, so it is never cut.
 */
public final class TrackingLimitText {
    public static final String TECHNICAL_IDENTITY = "eventtrail:detail_not_recorded";

    /** Largest count the text carries (nine digits, as {@link ExplosionTruncationText#MAX_COUNT}). */
    public static final long MAX_COUNT = 999_999_999L;

    /** Longest source label, in characters. */
    public static final int MAX_SOURCE_LABEL_CHARS = 48;

    private static final String LABEL_REGEX = "[A-Za-z0-9][A-Za-z0-9 '+.-]{0,47}";
    private static final Pattern LABEL = Pattern.compile(LABEL_REGEX);
    private static final String DETAIL = " (block-by-block detail not recorded: ";
    private static final String COORDINATE = "(-?[0-9]{1,10})";
    private static final Pattern TEXT = Pattern.compile(
            "(at least )?([1-9][0-9]{0,2}(?:,[0-9]{3}){0,2}) blocks? with (" + LABEL_REGEX + ")"
                    + Pattern.quote(DETAIL)
                    + "(per-player limit|server-wide limit|size limit|memory limit)"
                    + "(?:; area " + COORDINATE + " " + COORDINATE + " " + COORDINATE
                    + " to " + COORDINATE + " " + COORDINATE + " " + COORDINATE + ")?\\)");

    private TrackingLimitText() {
    }

    /** Which EventTrail limit stopped the block-by-block record; the phrase is the text's own words. */
    public enum Limit {
        PER_PLAYER("per-player limit"),
        SERVER_TOTAL("server-wide limit"),
        SIZE("size limit"),
        MEMORY("memory limit");

        private final String phrase;

        Limit(String phrase) {
            this.phrase = phrase;
        }

        public String phrase() {
            return phrase;
        }

        static Optional<Limit> fromPhrase(String value) {
            for (Limit limit : values()) {
                if (limit.phrase.equals(value)) return Optional.of(limit);
            }
            return Optional.empty();
        }
    }

    /**
     * Whether {@code label} may name the source: 1 to 48 characters of letters, digits, space, apostrophe, plus, dot
     * and hyphen, starting with a letter or digit, with no trailing space and no two spaces in a row (display text is
     * stored with runs of spaces collapsed and ends trimmed, so such a label would not survive storage unchanged).
     */
    public static boolean isSourceLabel(String label) {
        return label != null
                && LABEL.matcher(label).matches()
                && !label.endsWith(" ")
                && !label.contains("  ");
    }

    /**
     * The text for {@code count} blocks whose block-by-block detail {@code sourceLabel}'s work did not record because
     * of {@code limit}, in the area from the min corner to the max corner (inclusive). {@code exact} false means the
     * count is a lower bound ("at least").
     *
     * @throws IllegalArgumentException when the count is outside 1..{@link #MAX_COUNT}, the label is not a
     *                                  {@linkplain #isSourceLabel source label}, or a min coordinate is above its max
     */
    public static String presentation(long count, boolean exact, String sourceLabel, Limit limit,
                                      int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (count < 1L || count > MAX_COUNT) {
            throw new IllegalArgumentException("count must be 1.." + MAX_COUNT);
        }
        if (!isSourceLabel(sourceLabel)) {
            throw new IllegalArgumentException("sourceLabel is not a fixed source label");
        }
        Objects.requireNonNull(limit, "limit");
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("the min corner must not be above the max corner");
        }
        StringBuilder text = new StringBuilder(224);
        if (!exact) text.append("at least ");
        text.append(ExplosionPartText.grouped(count)).append(count == 1L ? " block" : " blocks")
                .append(" with ").append(sourceLabel)
                .append(DETAIL).append(limit.phrase());
        if (minX != maxX || minY != maxY || minZ != maxZ) {
            text.append("; area ").append(minX).append(' ').append(minY).append(' ').append(minZ)
                    .append(" to ").append(maxX).append(' ').append(maxY).append(' ').append(maxZ);
        }
        return text.append(')').toString();
    }

    /** Whether {@code text} is exactly one text {@link #presentation} can produce. */
    public static boolean isPresentation(String text) {
        if (text == null) return false;
        Matcher matched = TEXT.matcher(text);
        if (!matched.matches()) return false;
        try {
            boolean exact = matched.group(1) == null;
            long count = Long.parseLong(matched.group(2).replace(",", ""));
            String label = matched.group(3);
            Limit limit = Limit.fromPhrase(matched.group(4)).orElse(null);
            if (limit == null) return false;
            int minX = 0;
            int minY = 0;
            int minZ = 0;
            int maxX = 0;
            int maxY = 0;
            int maxZ = 0;
            if (matched.group(5) != null) {
                minX = Integer.parseInt(matched.group(5));
                minY = Integer.parseInt(matched.group(6));
                minZ = Integer.parseInt(matched.group(7));
                maxX = Integer.parseInt(matched.group(8));
                maxY = Integer.parseInt(matched.group(9));
                maxZ = Integer.parseInt(matched.group(10));
            }
            // Regenerate and compare: refuses "-0", leading zeros, misplaced commas, a one-block area written out,
            // min above max, "1 blocks", "2 block" and every other near miss.
            return text.equals(presentation(count, exact, label, limit, minX, minY, minZ, maxX, maxY, maxZ));
        } catch (IllegalArgumentException notProduced) {
            return false;
        }
    }
}
