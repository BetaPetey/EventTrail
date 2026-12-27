package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** What Tab offers behind the scope and the time of a lookup: the options, and the values of some of them. */
final class LookupOptions {
    private static final Set<String> OPTIONS = Set.of("player", "action", "block", "item", "entity", "mod", "per-page");
    /** Only an offer: other numbers can be typed, too. */
    private static final List<Integer> PAGE_SIZES = List.of(5, 10, 25, 50);

    private LookupOptions() {}

    /**
     * Adds nothing when the lookup would be refused as it stands.
     *
     * @param source   only asked for the players online, and only behind {@code player:}
     * @param typed    the word at the cursor so far, perhaps empty
     * @param finished the words before it, the scope and the time first
     */
    static void suggest(CommandSourceStack source, SuggestionsBuilder builder, String typed, List<String> finished) {
        Set<String> used = new HashSet<>();
        for (String word : finished.subList(Math.min(2, finished.size()), finished.size())) {
            int colon = word.indexOf(':');
            if (colon < 0) continue;
            String option = word.substring(0, colon).toLowerCase(Locale.ROOT);
            if (!OPTIONS.contains(option) || !used.add(option)) return;
        }

        String begun = typed.toLowerCase(Locale.ROOT);
        int colon = begun.indexOf(':');
        if (colon < 0) {
            for (String option : OPTIONS) {
                if (!used.contains(option)) LookupSuggestions.offer(builder, option + ":", begun);
            }
            return;
        }
        String option = begun.substring(0, colon);
        if (used.contains(option)) return;
        switch (option) {
            case "action" -> ExtendedLookup.actionSuggestionsForToken(typed).forEach(builder::suggest);
            case "mod" -> ExtendedLookup.modSuggestionsForToken(typed, ExtendedLookup.installedModIds())
                    .forEach(builder::suggest);
            case "per-page" -> PAGE_SIZES.forEach(
                    size -> LookupSuggestions.offer(builder, "per-page:" + size, begun));
            case "player" -> LookupSuggestions.onlineNames(source).forEach(
                    name -> LookupSuggestions.offer(builder, "player:" + name, begun));
            default -> { }
        }
    }
}
