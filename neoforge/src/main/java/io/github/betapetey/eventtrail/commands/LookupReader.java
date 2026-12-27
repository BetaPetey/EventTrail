package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.storage.ActionSelection;
import io.github.betapetey.eventtrail.storage.ThingFilter;
import io.github.betapetey.eventtrail.storage.WordGaps;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads the words behind {@code /eventtrail lookup}. The answer is a whole request or one reason for refusing it;
 * a word that fits nowhere refuses the lookup, so a search never asks for something else than what was typed.
 * Server thread; never asks the database.
 */
final class LookupReader {
    static final String TOO_LARGE =
            "That EventTrail lookup is too large or complex. Narrow the search and try again.";
    static final String NO_SCOPE =
            "Say where to search first: radius:<blocks>, world:<dimension> or global. Example: radius:50 time:2h";
    static final String NO_TIME = "Say how far back to search, right after the scope. Example: time:2h";
    static final String NO_DIMENSION =
            "world: needs a dimension behind it, for example world:minecraft:overworld.";
    static final String NO_PLAYER = "player: needs a name behind it, for example player:Alex.";

    /** What reading depends on besides the words. Each is asked only when a word needs it. */
    interface Surroundings {
        /** The whole ID of the dimension the one who typed is in. */
        String currentDimension();

        /** The whole ID of the dimension a typed name means, or null when nobody knows it. */
        String findDimension(String typed);

        /** The whole IDs of all dimensions with this short name; more than one if two mods use it. */
        List<String> dimensionsNamed(String typed);

        int largestRadius();
    }

    sealed interface Answer {
    }

    record Understood(LookupRequest request) implements Answer {
    }

    /** @param reason one line, without a colour, for the one who typed the lookup */
    record Refused(String reason) implements Answer {
    }

    private record Area(ExtendedLookup.Scope scope, int radius, String dimension, String written) {
    }

    /** One word cut at its first colon. The key is in lower case; the value is null when there's no colon. */
    private record Word(String typed, String key, String value) {
        static Word of(String typed) {
            int colon = typed.indexOf(':');
            return colon < 0
                    ? new Word(typed, typed.toLowerCase(Locale.ROOT), null)
                    : new Word(typed, typed.substring(0, colon).toLowerCase(Locale.ROOT), typed.substring(colon + 1));
        }
    }

    /** Ends the reading at the first thing that's wrong. Never leaves this class. */
    private static final class Refusal extends Exception {
        Refusal(String reason) {
            super(reason, null, false, false);
        }
    }

    private final Surroundings surroundings;
    /** The parts of {@link LookupRequest#commandText}, in the order they were typed. */
    private final List<String> written = new ArrayList<>();

    private String player;
    private ActionSelection actions = ActionSelection.unrestricted();
    private List<ThingFilter> blocks = List.of();
    private List<ThingFilter> items = List.of();
    private List<ThingFilter> entities = List.of();
    private List<String> mods = List.of();
    private List<String> blocksOfItems = List.of();
    private int perPage = ExtendedLookup.DEFAULT_PER_PAGE;

    private LookupReader(Surroundings surroundings) {
        this.surroundings = surroundings;
    }

    /** @param now the moment the lookup was typed, in milliseconds: the end of its time window */
    static Answer read(String typed, Surroundings surroundings, long now) {
        try {
            return new Understood(new LookupReader(surroundings).readAll(typed == null ? "" : typed, now));
        } catch (Refusal refusal) {
            return new Refused(refusal.getMessage());
        }
    }

    private LookupRequest readAll(String typed, long now) throws Refusal {
        refuseWith(ExtendedLookup.validateLookupInput(typed));
        String[] words = ExtendedLookup.mergeLookupTokens(WordGaps.split(typed));
        refuseWith(ExtendedLookup.validateMergedLookupTokens(words));

        if (words.length == 0) throw new Refusal(NO_SCOPE);
        Area area = readScope(Word.of(words[0]));
        written.add(area.written());

        Word time = words.length > 1 ? Word.of(words[1]) : null;
        if (time == null || !time.key().equals("time") || time.value() == null || time.value().isEmpty()) {
            throw new Refusal(NO_TIME);
        }
        long window = TimeWord.toMillis(time.value()).orElse(0L);
        if (window == 0L) {
            throw new Refusal("\"" + time.value() + "\" isn't a time. Use a whole number and s, m, h, d or w,"
                    + " for example 30m, 2h or 7d.");
        }
        String timeWord = time.value().toLowerCase(Locale.ROOT);
        written.add("time:" + timeWord);

        for (Word option : knownOnce(words)) readOption(option);

        String commandText = String.join(" ", written);
        // A whole dimension ID can be longer than the name typed, and a line that can't be typed again is no use.
        refuseWith(ExtendedLookup.validateLookupInput(commandText));
        return new LookupRequest(area.scope(), area.radius(), area.dimension(), now - window, now, timeWord, player,
                actions, blocks, items, entities, mods, blocksOfItems, perPage, commandText);
    }

    private Area readScope(Word word) throws Refusal {
        if (word.value() == null) {
            if (word.key().equals("global")) return new Area(ExtendedLookup.Scope.GLOBAL, 0, null, "global");
        } else if (word.key().equals("radius")) {
            int radius = readRadius(word.value());
            return new Area(ExtendedLookup.Scope.RADIUS, radius, surroundings.currentDimension(), "radius:" + radius);
        } else if (word.key().equals("world")) {
            String dimension = readDimension(word.value());
            return new Area(ExtendedLookup.Scope.WORLD, 0, dimension, "world:" + dimension);
        }
        throw new Refusal("\"" + word.typed() + "\" isn't a place to search. Start with radius:<blocks>,"
                + " world:<dimension> or global.");
    }

    private int readRadius(String typed) throws Refusal {
        BigInteger radius;
        try {
            // Takes any length, so a huge number is called out of range and not "no number".
            radius = new BigInteger(typed);
        } catch (NumberFormatException noNumber) {
            throw new Refusal("radius: needs a whole number of blocks, for example radius:50. You typed \""
                    + typed + "\".");
        }
        int largest = surroundings.largestRadius();
        if (radius.signum() <= 0 || radius.compareTo(BigInteger.valueOf(largest)) > 0) {
            throw new Refusal("The radius has to be from 1 to " + largest + " blocks.");
        }
        return radius.intValueExact();
    }

    private String readDimension(String typed) throws Refusal {
        if (typed.isEmpty()) throw new Refusal(NO_DIMENSION);
        String dimension = surroundings.findDimension(typed);
        if (dimension == null) {
            List<String> alike = surroundings.dimensionsNamed(typed);
            if (alike.size() > 1) {
                throw new Refusal("More than one dimension is called \"" + typed + "\": " + String.join(" and ", alike)
                        + ". Type the whole name, for example world:" + alike.getFirst() + ".");
            }
            throw new Refusal("There's no dimension \"" + typed + "\". Type world: and pick one from the suggestions."
                    + " For a removed one, type its whole ID, such as world:mod:name.");
        }
        if (dimension.length() > ExtendedLookup.MAX_FILTER_VALUE_LENGTH) throw new Refusal(TOO_LARGE);
        return dimension;
    }

    /**
     * The words behind scope and time, each a known option that's there once. All are looked at before any value is
     * read: in {@code block:Vault North: Gate} the stray word is the mistake, not the block.
     */
    private static List<Word> knownOnce(String[] words) throws Refusal {
        List<Word> options = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (int i = 2; i < words.length; i++) {
            Word option = Word.of(words[i]);
            if (option.key().equals("name")) throw new Refusal(ExtendedLookup.NAME_FILTER_REMOVED);
            if (option.value() == null || !ExtendedLookup.isSupportedLookupFilter(option.key())) {
                throw new Refusal("\"" + option.typed() + "\" isn't an option. You can use player:, action:, block:,"
                        + " item:, entity:, mod: and per-page:.");
            }
            if (!keys.add(option.key())) {
                throw new Refusal(option.key() + ": is there twice. Use each option once.");
            }
            options.add(option);
        }
        return options;
    }

    private void readOption(Word option) throws Refusal {
        switch (option.key()) {
            case "player" -> readPlayer(option.value());
            case "action" -> readActions(option.value());
            case "block" -> blocks = readThings(option);
            case "item" -> {
                items = readThings(option);
                blocksOfItems = findBlocksOf(items);
            }
            case "entity" -> entities = readThings(option);
            case "mod" -> readMods(option.value());
            case "per-page" -> readPerPage(option.value());
            // Reached only if the list of known options grows and this one doesn't: refused, never left out.
            default -> throw new Refusal("\"" + option.typed() + "\" can't be used in a lookup.");
        }
    }

    private void readPlayer(String name) throws Refusal {
        if (name.isEmpty()) throw new Refusal(NO_PLAYER);
        player = name;
        written.add("player:" + name);
    }

    private void readActions(String value) throws Refusal {
        ExtendedLookup.ActionFilterParseResult result = ExtendedLookup.parseActionFilter(value);
        if (!result.successful()) throw new Refusal(result.error());
        actions = result.selection();
        written.add("action:" + ExtendedLookup.canonicalActions(actions));
    }

    private void readPerPage(String value) throws Refusal {
        ExtendedLookup.PerPageParseResult result = ExtendedLookup.parsePerPageValue(value);
        if (!result.successful()) throw new Refusal(result.error());
        perPage = result.perPage();
        if (perPage != ExtendedLookup.DEFAULT_PER_PAGE) written.add("per-page:" + perPage);
    }

    private void readMods(String value) throws Refusal {
        LookupThingValue.Result result = LookupThingValue.parseMods(value);
        if (!result.successful()) throw new Refusal(result.error());
        Set<String> ids = new LinkedHashSet<>();
        for (LookupThingValue.Member member : result.members()) ids.add(member.value());
        mods = List.copyOf(ids);
        written.add("mod:" + String.join(",", mods));
    }

    /** The values of {@code block:}, {@code item:} or {@code entity:}. */
    private List<ThingFilter> readThings(Word option) throws Refusal {
        String key = option.key();
        LookupThingValue.Result result = LookupThingValue.parseThings(
                key, option.value(), name -> ExtendedLookup.normalNameIds(key, name) != null);
        if (!result.successful()) throw new Refusal(result.error());

        int valuesSoFar = mods.size() + blocks.size() + items.size() + entities.size();
        if (valuesSoFar + result.members().size() > ExtendedLookup.MAX_RESOLVED_FILTER_VALUES) {
            throw new Refusal(TOO_LARGE);
        }
        List<ThingFilter> filters = new ArrayList<>();
        for (LookupThingValue.Member member : result.members()) {
            filters.add(member.quoted() ? readName(key, member) : ThingFilter.id(member.value()));
        }
        written.add(key + ":" + result.canonical());
        return filters;
    }

    private static ThingFilter readName(String key, LookupThingValue.Member member) throws Refusal {
        List<String> ids = ExtendedLookup.normalNameIds(key, ThingFilter.foldName(member.value()));
        if (ids == null) {
            throw new Refusal(key + ":" + member.typed() + " fits more than "
                    + ExtendedLookup.MAX_RESOLVED_FILTER_VALUES + " things. Type more of the name.");
        }
        return ThingFilter.name(member.value(), ids);
    }

    private static List<String> findBlocksOf(List<ThingFilter> items) throws Refusal {
        List<String> ids = ItemBlockLinks.linkedBlockIds(items);
        if (ids == null) {
            throw new Refusal("The items behind item: belong to more than " + ItemBlockLinks.MAX_LINKED_BLOCKS
                    + " other blocks. Name fewer items.");
        }
        return ids;
    }

    /** For the ready-made checks, which answer null when all is well. */
    private static void refuseWith(String reason) throws Refusal {
        if (reason != null) throw new Refusal(reason);
    }
}
