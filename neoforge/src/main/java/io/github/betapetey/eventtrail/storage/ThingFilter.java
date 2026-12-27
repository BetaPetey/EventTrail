package io.github.betapetey.eventtrail.storage;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One value of a {@code block:}, {@code item:} or {@code entity:} lookup filter (Owner 11-22 5:12 AM, items 4-6).
 *
 * <ul>
 *   <li>{@link Form#ID}: an unquoted registry ID. With a namespace ({@code minecraft:oak_log}) it matches exactly
 *   that ID; without one ({@code oak_log}) it matches exactly that path in any namespace. So {@code oak_log} never
 *   matches {@code minecraft:stripped_oak_log}.</li>
 *   <li>{@link Form#NAME}: a quoted name. It matches the thing's normal name (the registry IDs whose game name
 *   equals it, resolved when the lookup is parsed, in {@link #normalIds()}) or the name shown in the log, custom
 *   names included: the whole name, ignoring case ({@link #foldName}), in the key name form ({@link #keyName}).</li>
 * </ul>
 *
 * <p>{@code *} is the only wildcard, in both forms; every other character is literal. A value matches a row's
 * {@link ThingKeys} ({@link #matchesIdKey}, {@link #matchesNameKey}); {@link #keyTerms} is the same test as SQL on
 * the stored keys. Immutable and safe on any thread.</p>
 */
public record ThingFilter(Form form, String value, List<String> normalIds) {
    /** How the value was typed. */
    public enum Form { ID, NAME }

    /** An unquoted ID: a lowercase namespace and path, {@code *} allowed in either. */
    public static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_.*-]+(:[a-z0-9_./*-]+)?");

    /**
     * The longest name in code points, in a key and in a quoted value: a longer shown name is keyed by its first
     * 512 code points; a longer quoted value is refused.
     */
    public static final int MAX_NAME_CODE_POINTS = 512;

    private static final char REPLACEMENT = '�';

    public ThingFilter {
        Objects.requireNonNull(form, "form");
        Objects.requireNonNull(value, "value");
        if (form == Form.ID && !ID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Not a lowercase ID: " + value);
        }
        if (form == Form.NAME
                && (value.isEmpty() || !value.equals(foldName(value)) || !value.equals(sanitize(value)))) {
            throw new IllegalArgumentException("A name value must be folded and not blank");
        }
        if (form == Form.NAME && value.codePointCount(0, value.length()) > MAX_NAME_CODE_POINTS) {
            throw new IllegalArgumentException("A name value must be at most " + MAX_NAME_CODE_POINTS + " characters");
        }
        normalIds = form == Form.ID || normalIds == null ? List.of() : List.copyOf(normalIds);
    }

    public static ThingFilter id(String id) {
        return new ThingFilter(Form.ID, id, List.of());
    }

    /** A quoted name: folded ({@link #foldName}), with U+0000 and lone surrogates as U+FFFD ({@link #sanitize}). */
    public static ThingFilter name(String name, List<String> normalIds) {
        return new ThingFilter(Form.NAME, sanitize(foldName(name)), normalIds);
    }

    /**
     * The name compare form: lower case ({@link Locale#ROOT}), runs of white space of any kind as one ordinary space
     * ({@link WordGaps}), trimmed. The log shows a name as it is; only the search takes them for the same.
     */
    public static String foldName(String name) {
        if (name == null) return "";
        return WordGaps.squeeze(name.toLowerCase(Locale.ROOT)).trim();
    }

    /**
     * The key name form of a shown name, the text a name key holds after its tag: {@link #foldName}, then
     * {@link #sanitize}, then cut to its first {@value #MAX_NAME_CODE_POINTS} code points, then without trailing
     * spaces. Empty for a null or blank name.
     */
    public static String keyName(String name) {
        String text = sanitize(foldName(name));
        if (text.codePointCount(0, text.length()) > MAX_NAME_CODE_POINTS) {
            text = text.substring(0, text.offsetByCodePoints(0, MAX_NAME_CODE_POINTS));
        }
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') end--;
        return text.substring(0, end);
    }

    /**
     * The text with U+0000 and every lone surrogate replaced by U+FFFD, so it is valid Unicode every backend stores
     * and compares by code point. Null stays null.
     */
    public static String sanitize(String text) {
        if (text == null) return null;
        StringBuilder clean = null;
        int length = text.length();
        for (int index = 0; index < length; index++) {
            char character = text.charAt(index);
            boolean pair = Character.isHighSurrogate(character) && index + 1 < length
                    && Character.isLowSurrogate(text.charAt(index + 1));
            boolean bad = !pair && (character == '\u0000' || Character.isSurrogate(character));
            if (bad && clean == null) clean = new StringBuilder(length).append(text, 0, index);
            if (clean != null) {
                if (bad) {
                    clean.append(REPLACEMENT);
                } else {
                    clean.append(character);
                    if (pair) clean.append(text.charAt(index + 1));
                }
            }
            if (pair) index++;
        }
        return clean == null ? text : clean.toString();
    }

    /** True when an ID value names its namespace (the part before ':'). */
    boolean hasNamespace() {
        return form == Form.ID && value.indexOf(':') >= 0;
    }

    /**
     * True when a stored registry ID matches: an ID value by its rule, a name value when the ID is one of its
     * normal-name IDs. A stored ID without a ':' has no namespace and matches no ID value.
     */
    boolean matchesId(String storedId) {
        if (storedId == null) return false;
        if (form == Form.NAME) return normalIds.contains(storedId);
        int colon = storedId.indexOf(':');
        if (colon <= 0) return false;
        return hasNamespace() ? glob(value, storedId) : glob(value, storedId.substring(colon + 1));
    }

    /** True when this value matches a registry ID key ({@code bd|}, {@code id|}, {@code ed|}) by {@link #matchesId}. */
    boolean matchesIdKey(String key) {
        return ThingKeys.isIdKey(key) && matchesId(key.substring(ThingKeys.TAG_LENGTH));
    }

    /** True when this name value matches a name key ({@code bn|}, {@code in|}, {@code en|}): the glob, whole key. */
    boolean matchesNameKey(String key) {
        return form == Form.NAME && ThingKeys.isNameKey(key) && glob(value, key.substring(ThingKeys.TAG_LENGTH));
    }

    /** True when this name value matches a name shown in the log (whole name, ignoring case, key name form). */
    boolean matchesShownName(String shown) {
        return form == Form.NAME && shown != null && glob(value, keyName(shown));
    }

    /**
     * True when a folded name pattern ({@code *} the wildcard) matches the whole of a name, ignoring case: the
     * pattern sanitised ({@link #sanitize}) against the name's key name form ({@link #keyName}).
     */
    public static boolean nameMatches(String foldedPattern, String name) {
        return foldedPattern != null && name != null && glob(sanitize(foldedPattern), keyName(name));
    }

    /**
     * This value's test on one family's stored keys, as SQL runs it on a binary collation (PostgreSQL "C", MySQL
     * utf8mb4_bin, SQLite BINARY): a key equal to one of {@link KeyTerms#equalKeys()}, or inside one of
     * {@link KeyTerms#ranges()}. It decides exactly what {@link #matchesIdKey} and {@link #matchesNameKey} decide on
     * the same keys.
     *
     * <ul>
     *   <li>A quoted name: its normal-name IDs as ID keys; the name key itself when it has no {@code *}, otherwise a
     *   range from the name key's literal start.</li>
     *   <li>An ID with a namespace: the ID key when it has no {@code *}, otherwise a range from its literal
     *   start.</li>
     *   <li>An ID without a namespace: the family's whole ID range, LIKE {@code <tag>%:<path>} (a keyed ID has
     *   exactly one ':').</li>
     * </ul>
     */
    public KeyTerms keyTerms(ThingKeys.Family family) {
        Objects.requireNonNull(family, "family");
        Set<String> equal = new LinkedHashSet<>();
        List<KeyRange> ranges = new ArrayList<>(1);
        if (form == Form.NAME) {
            for (String id : normalIds) {
                if (ThingKeys.isKeyableId(id)) equal.add(family.idTag() + id);
            }
            addGlob(equal, ranges, family.nameTag(), value);
        } else if (hasNamespace()) {
            addGlob(equal, ranges, family.idTag(), value);
        } else {
            String lower = family.idTag();
            ranges.add(new KeyRange(lower, upperBound(lower), likeLiteral(lower) + "%:" + likeGlob(value)));
        }
        return new KeyTerms(List.copyOf(equal), List.copyOf(ranges));
    }

    private static void addGlob(Set<String> equal, List<KeyRange> ranges, String tag, String pattern) {
        int star = pattern.indexOf('*');
        if (star < 0) {
            equal.add(tag + pattern);
            return;
        }
        String lower = tag + pattern.substring(0, star);
        ranges.add(new KeyRange(lower, upperBound(lower), likeLiteral(tag) + likeGlob(pattern)));
    }

    /**
     * The exclusive upper bound of every text starting with {@code lower}, in code point order: {@code lower} with
     * its last code point raised by one (U+D7FF to U+E000, past the surrogates); a last U+10FFFF is dropped and the
     * code point before it raised. Null when every code point is U+10FFFF (no bound; a key's tag never is).
     */
    public static String upperBound(String lower) {
        int end = lower.length();
        while (end > 0) {
            int codePoint = lower.codePointBefore(end);
            int start = end - Character.charCount(codePoint);
            if (codePoint < Character.MAX_CODE_POINT) {
                int next = codePoint + 1 == Character.MIN_SURROGATE ? Character.MAX_SURROGATE + 1 : codePoint + 1;
                return lower.substring(0, start) + new String(Character.toChars(next));
            }
            end = start;
        }
        return null;
    }

    /**
     * SQL LIKE patterns (escape '!') of which a stored text holding this ID value matches at least one: the text is
     * {@code prefix + ID + suffix} for each suffix given, where the prefix is literal text. Without a namespace the
     * ID part is {@code %:path}. A name value has no ID pattern (empty list): only the Java check can decide it.
     */
    List<String> idLikePatterns(String prefix, List<String> likeSuffixes) {
        if (form == Form.NAME) return List.of();
        String id = hasNamespace() ? likeGlob(value) : "%:" + likeGlob(value);
        List<String> patterns = new ArrayList<>(likeSuffixes.size());
        for (String suffix : likeSuffixes) patterns.add(likeLiteral(prefix) + id + suffix);
        return List.copyOf(patterns);
    }

    /** The text with the LIKE escape character '!' before '!', '%' and '_'. */
    static String likeLiteral(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /** A {@code *} pattern as a LIKE pattern: literal parts escaped, each {@code *} as '%'. */
    static String likeGlob(String pattern) {
        StringBuilder like = new StringBuilder();
        int start = 0;
        for (int star = pattern.indexOf('*'); star >= 0; star = pattern.indexOf('*', start)) {
            like.append(likeLiteral(pattern.substring(start, star))).append('%');
            start = star + 1;
        }
        return like.append(likeLiteral(pattern.substring(start))).toString();
    }

    /** True when the whole text matches the pattern, where {@code *} matches any run of characters. */
    static boolean glob(String pattern, String text) {
        int p = 0;
        int t = 0;
        int star = -1;
        int resume = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                resume = t;
            } else if (p < pattern.length() && pattern.charAt(p) == text.charAt(t)) {
                p++;
                t++;
            } else if (star >= 0) {
                p = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }

    /**
     * One value's SQL test on stored keys: {@code key IN (equalKeys)} OR, for each range,
     * {@code key >= lower AND key < upper AND key LIKE like ESCAPE '!'}.
     */
    public record KeyTerms(List<String> equalKeys, List<KeyRange> ranges) {
        public KeyTerms {
            equalKeys = List.copyOf(equalKeys);
            ranges = List.copyOf(ranges);
        }
    }

    /**
     * A glob on stored keys: {@code key >= lower AND key < upper AND key LIKE like ESCAPE '!'}. The bounds narrow
     * an index range to the keys starting with the glob's literal start; the LIKE decides. {@code upper} is null
     * only when no bound exists ({@link #upperBound}).
     */
    public record KeyRange(String lower, String upper, String like) {
        public KeyRange {
            Objects.requireNonNull(lower, "lower");
            Objects.requireNonNull(like, "like");
        }
    }
}
