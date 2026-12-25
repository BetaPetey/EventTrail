package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import io.github.betapetey.eventtrail.storage.ThingFilter;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Suggestions while typing the value of a {@code block:}, {@code item:} or {@code entity:} lookup filter (Owner
 * 8:53 PM 12-24, point 9): the registry IDs of the game and every installed mod, whole ({@code mekanism:crusher}).
 *
 * <ul>
 *   <li>A typed text matches an ID's path and the words in it, not only the start of the ID, so "crusher" finds
 *   {@code mekanism:crusher}. {@link #rank} gives the order; at a tie the game comes before mods, then a shorter path.</li>
 *   <li>Only the member being typed is replaced, after a comma too. IDs the list already covers are left out.</li>
 *   <li>In an open quote the IDs for the typed words are offered, and taking one replaces the quote as well: the
 *   command reads quoted text as a name, so an ID inside quotes would find nothing.</li>
 *   <li>Every ID is put into the typed lookup and read back by the command's own parser before it is offered.</li>
 * </ul>
 *
 * <p>Runs on the server thread at each key press: one pass over the filter's IDs, which are read from the registry and
 * sorted once, at the first key press that needs them (registries do not change on a running server).</p>
 */
final class LookupIdSuggestions {
    /** Three screens: the chat shows ten suggestions at once, and one more letter is quicker than scrolling on. */
    static final int MAX_SUGGESTIONS = 30;

    private static final Set<String> KEYS = Set.of("block", "item", "entity");
    /** No entry is ever about air. */
    private static final Set<String> AIR = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air");
    private static final String GAME = "minecraft:";
    private static final String SHORTEST_ID = "a:a";
    private static final Pattern WORD = Pattern.compile("\\S+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private static final int WHOLE_PATH = 0;
    private static final int PATH_START = 1;
    private static final int WHOLE_WORD = 2;
    private static final int WORD_START = 3;
    private static final int MOD_START = 4;
    private static final int ANYWHERE = 5;
    private static final int RANKS = 6;
    private static final int NO_MATCH = Integer.MAX_VALUE;

    private static final Map<String, Catalog> CATALOGS = new ConcurrentHashMap<>();

    private LookupIdSuggestions() {
    }

    /** The IDs of one filter, the game's before mods', then shorter paths first, then the alphabet; and an ID's name. */
    record Catalog(List<String> ids, Function<String, String> gameName) {
        static Catalog of(Collection<String> ids, Function<String, String> gameName) {
            List<String> sorted = new ArrayList<>(ids);
            sorted.removeIf(AIR::contains);
            sorted.sort(Comparator.<String, Boolean>comparing(id -> !id.startsWith(GAME))
                    .thenComparing(id -> id.length() - id.indexOf(':'))
                    .thenComparing(Comparator.naturalOrder()));
            return new Catalog(List.copyOf(sorted), gameName);
        }
    }

    /**
     * Where the cursor is in a filter's value.
     *
     * @param key the filter: block, item or entity
     * @param from where in the typed text a suggestion goes; it replaces everything from here
     * @param before the members before this one, as typed, without their last comma; null when this is the first
     * @param partial what is typed of this member, lower case, spaces as '_' and without its opening quote
     * @param usable false when an earlier filter is unknown or given twice, so the lookup is refused anyway
     */
    private record Cursor(String key, int from, String before, String partial, boolean usable) {
    }

    /** The IDs a filter can be given, from the game's registry. */
    static Catalog catalog(String key) {
        return CATALOGS.computeIfAbsent(key, filter -> switch (filter) {
            case "block" -> read(BuiltInRegistries.BLOCK, DisplayNameResolver::blockDisplayName);
            case "item" -> read(BuiltInRegistries.ITEM, DisplayNameResolver::itemTypeName);
            default -> read(BuiltInRegistries.ENTITY_TYPE, type -> type.getDescription().getString());
        });
    }

    private static <T> Catalog read(Registry<T> registry, Function<T, String> name) {
        return Catalog.of(registry.keySet().stream().map(ResourceLocation::toString).toList(),
                id -> name.apply(registry.get(ResourceLocation.parse(id))));
    }

    /**
     * The suggestions for a lookup typed up to the cursor, best first, or null when the cursor is not in the value of a
     * block:, item: or entity: filter. They are not built with a SuggestionsBuilder, which would sort them by the
     * alphabet.
     *
     * @param typed the lookup's text from its scope to the cursor
     * @param start where that text starts in the whole input
     */
    static Suggestions suggest(String typed, int start, Function<String, Catalog> catalogs) {
        Cursor cursor = cursor(typed);
        if (cursor == null) return null;
        StringRange range = StringRange.between(start + cursor.from(), start + typed.length());
        List<Suggestion> suggestions = new ArrayList<>();
        for (String id : matches(typed, cursor, catalogs)) suggestions.add(new Suggestion(range, id));
        return new Suggestions(range, suggestions);
    }

    /** The filter value the cursor is in, by the rules the command joins and splits values with; null when in none. */
    private static Cursor cursor(String typed) {
        if (ExtendedLookup.validateLookupInput(typed) != null) return null;
        List<String> words = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        Matcher word = WORD.matcher(typed);
        while (word.find()) {
            // As mergeLookupTokens: behind the scope and the time, a word of other white space (U+3000) is no word.
            if (words.size() >= 2 && word.group().isBlank()) continue;
            words.add(word.group());
            starts.add(word.start());
        }
        String[] tokens = ExtendedLookup.mergeLookupTokens(words.toArray(String[]::new));
        if (tokens.length < 3) return null;
        String last = tokens[tokens.length - 1];
        int colon = last.indexOf(':');
        String key = last.substring(0, Math.max(colon, 0)).toLowerCase(Locale.ROOT);
        if (!KEYS.contains(key)) return null;

        int firstWord = words.size() - last.split(" ").length;
        int valueStart = starts.get(firstWord) + colon + 1;
        String value = typed.substring(valueStart);
        int memberStart = 0;
        int textStart = -1;
        char openQuote = 0;
        boolean closedQuote = false;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (openQuote != 0) {
                if (character == openQuote) {
                    openQuote = 0;
                    closedQuote = true;
                }
            } else if (character == ',') {
                memberStart = i + 1;
                textStart = -1;
                closedQuote = false;
            } else if (textStart < 0 && !Character.isWhitespace(character)) {
                textStart = i;
                if (character == '"' || character == '\'') openQuote = character;
            }
        }
        if (closedQuote) return null;
        String text = textStart < 0 ? "" : value.substring(openQuote == 0 ? textStart : textStart + 1);
        // A space after an unquoted ID ends the value: the next filter is being typed.
        if (openQuote == 0 && SPACES.matcher(text).find()) return null;

        // "block: oak_log" is read, "block: minecraft:oak_log" is not: a first member also replaces the space before it.
        // A later one keeps plain spaces only: any other white space would be read as a part of the ID.
        int from = memberStart;
        while (memberStart > 0 && from < value.length() && value.charAt(from) == ' ') from++;
        String before = memberStart == 0 ? null : SPACES.matcher(value.substring(0, memberStart - 1)).replaceAll(" ");
        String partial = SPACES.matcher(text.stripLeading().toLowerCase(Locale.ROOT)).replaceAll("_");
        return new Cursor(key, valueStart + from, before, partial, filtersReadSoFar(tokens));
    }

    /** False when a filter is unknown or given twice. */
    private static boolean filtersReadSoFar(String[] tokens) {
        Set<String> used = new HashSet<>();
        for (int i = 2; i < tokens.length; i++) {
            int colon = tokens[i].indexOf(':');
            if (colon <= 0) continue;
            String key = tokens[i].substring(0, colon).toLowerCase(Locale.ROOT);
            if (!ExtendedLookup.isSupportedLookupFilter(key) || !used.add(key)) return false;
        }
        return true;
    }

    private static List<String> matches(String typed, Cursor cursor, Function<String, Catalog> catalogs) {
        // A '*' is a pattern the player is writing, which an ID would replace.
        if (!cursor.usable() || cursor.partial().indexOf('*') >= 0) return List.of();
        List<LookupThingValue.Member> members = List.of();
        if (cursor.before() != null) {
            LookupThingValue.Result before = LookupThingValue.parseThings(cursor.key(), cursor.before());
            if (!before.successful()) return List.of();
            members = before.members();
        }
        // Where the shortest ID there can be does not fit, none does: no ID is compared with an overlong list.
        if (!isReadBack(typed, cursor, members.size(), SHORTEST_ID)) return List.of();
        Set<String> listed = new HashSet<>();
        List<String> patterns = new ArrayList<>();
        for (LookupThingValue.Member member : members) {
            if (!member.quoted()) (member.value().indexOf('*') < 0 ? listed : patterns).add(member.value());
        }

        Catalog catalog = catalogs.apply(cursor.key());
        int colon = cursor.partial().indexOf(':');
        String mod = colon < 0 ? null : cursor.partial().substring(0, colon);
        String path = cursor.partial().substring(colon + 1);
        List<List<String>> ranked = new ArrayList<>();
        for (int i = 0; i < 2 * RANKS; i++) ranked.add(new ArrayList<>());
        for (String id : catalog.ids()) {
            int rank = rank(id, mod, path);
            if (rank == NO_MATCH) continue;
            List<String> sameRank = ranked.get(rank);
            if (sameRank.size() < MAX_SUGGESTIONS && !coveredById(id, listed, patterns)) sameRank.add(id);
        }

        String typedHere = typed.substring(cursor.from());
        List<String> best = new ArrayList<>();
        for (List<String> sameRank : ranked) {
            for (String id : sameRank) {
                if (best.size() == MAX_SUGGESTIONS) return best;
                // As with the game's own suggestions, what is already typed whole is not offered.
                if (id.equals(typedHere) || coveredByName(id, members, catalog)) continue;
                if (isReadBack(typed, cursor, members.size(), id)) best.add(id);
            }
        }
        return best;
    }

    /**
     * How well an ID fits, 0 the best: its whole path, the start of its path, a whole word in it, the start of a word,
     * the start of its mod's name, anywhere in its path. With a mod typed ("mekanism:cru") the ID's mod starts with
     * it; the IDs of exactly that mod come before all others.
     *
     * @param mod the text typed before ':', or null when no ':' is typed
     */
    private static int rank(String id, String mod, String path) {
        int pathStart = id.indexOf(':') + 1;
        if (mod == null) {
            if (path.isEmpty()) return id.startsWith(GAME) ? WHOLE_PATH : PATH_START;
            int rank = pathRank(id, pathStart, path);
            return rank > MOD_START && id.startsWith(path) ? MOD_START : rank;
        }
        if (!id.startsWith(mod)) return NO_MATCH;
        int rank = pathRank(id, pathStart, path);
        return rank == NO_MATCH || pathStart - 1 == mod.length() ? rank : rank + RANKS;
    }

    private static int pathRank(String id, int pathStart, String text) {
        if (text.isEmpty()) return PATH_START;
        int best = NO_MATCH;
        for (int at = id.indexOf(text, pathStart); at >= 0; at = id.indexOf(text, at + 1)) {
            int end = at + text.length();
            if (at == pathStart) return end == id.length() ? WHOLE_PATH : PATH_START;
            int rank = !isBetweenWords(id.charAt(at - 1)) ? ANYWHERE
                    : end == id.length() || isBetweenWords(id.charAt(end)) ? WHOLE_WORD : WORD_START;
            best = Math.min(best, rank);
        }
        return best;
    }

    private static boolean isBetweenWords(char character) {
        return character == '_' || character == '/' || character == '.' || character == '-';
    }

    /**
     * True when an unquoted member already finds this ID, by {@link ThingFilter}'s rule: without a mod, a member is
     * compared with the path.
     *
     * @param listed the members without a '*' (chest, minecraft:chest)
     * @param patterns the members with one (*_chest, ae2:*)
     */
    private static boolean coveredById(String id, Set<String> listed, List<String> patterns) {
        String path = id.substring(id.indexOf(':') + 1);
        if (listed.contains(path) || listed.contains(id)) return true;
        for (String pattern : patterns) {
            if (matchesStars(pattern, pattern.indexOf(':') < 0 ? path : id)) return true;
        }
        return false;
    }

    /** True when a quoted member is this ID's game name ("Ender Chest"). Slower, so asked for the best matches only. */
    private static boolean coveredByName(String id, List<LookupThingValue.Member> members, Catalog catalog) {
        for (LookupThingValue.Member member : members) {
            if (member.quoted() && ThingFilter.nameMatches(
                    ThingFilter.foldName(member.value()), catalog.gameName().apply(id))) return true;
        }
        return false;
    }

    /** True when the whole text matches the pattern, where '*' is any run of characters. */
    static boolean matchesStars(String pattern, String text) {
        int star = pattern.indexOf('*');
        if (star < 0) return pattern.equals(text);
        String end = pattern.substring(pattern.lastIndexOf('*') + 1);
        int limit = text.length() - end.length();
        if (limit < star || !text.startsWith(pattern.substring(0, star)) || !text.endsWith(end)) return false;
        int at = star;
        for (int next = pattern.indexOf('*', star + 1); next >= 0; next = pattern.indexOf('*', star + 1)) {
            String part = pattern.substring(star + 1, next);
            int found = text.indexOf(part, at);
            if (found < 0 || found + part.length() > limit) return false;
            at = found + part.length();
            star = next;
        }
        return true;
    }

    /** True when the typed lookup with the ID put in is read by the command with this ID as the filter's last member. */
    private static boolean isReadBack(String typed, Cursor cursor, int membersBefore, String id) {
        String completed = typed.substring(0, cursor.from()) + id;
        if (ExtendedLookup.validateLookupInput(completed) != null) return false;
        String[] tokens = ExtendedLookup.mergeLookupTokens(completed.trim().split("\\s+"));
        if (ExtendedLookup.validateMergedLookupTokens(tokens) != null) return false;
        String last = tokens[tokens.length - 1];
        int colon = last.indexOf(':');
        if (!last.substring(0, colon).equalsIgnoreCase(cursor.key())) return false;
        LookupThingValue.Result read = LookupThingValue.parseThings(cursor.key(), last.substring(colon + 1));
        if (!read.successful() || read.members().size() != membersBefore + 1) return false;
        LookupThingValue.Member member = read.members().getLast();
        return !member.quoted() && member.value().equals(id);
    }
}
