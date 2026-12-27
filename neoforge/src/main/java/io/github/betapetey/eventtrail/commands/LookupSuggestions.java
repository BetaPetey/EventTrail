package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.permissions.EventTrailPermissions;
import io.github.betapetey.eventtrail.storage.WordGaps;
import net.minecraft.commands.CommandSourceStack;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/** What the chat offers while somebody types a lookup. Asked at every key press, on the server thread. */
final class LookupSuggestions {
    private static final int[] HANDY_RADII = {5, 10, 25, 50, 100, 250, 500};
    /** One of our tests counts on 2h and 2w being the only ones that begin with a 2. */
    static final List<String> HANDY_TIMES = List.of(
            "5m", "10m", "30m", "1h", "2h", "4h", "8h", "1d", "3d", "1w", "2w", "4w");

    /** What can be offered to the one who types. */
    interface Choices {
        int largestRadius();

        boolean may(String permission);

        List<String> dimensions();

        /** The IDs for {@code block:}, {@code item:} or {@code entity:}, or null when the cursor isn't in one. */
        Suggestions ids(String lookup, int start);

        /** Offers the options that fit after the finished words. */
        void options(SuggestionsBuilder here, String word, List<String> finished);
    }

    private LookupSuggestions() {
    }

    static CompletableFuture<Suggestions> suggest(
            CommandContext<CommandSourceStack> context, SuggestionsBuilder builder) {
        return suggest(builder, new ChoicesOf(context.getSource()));
    }

    static CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder, Choices choices) {
        String typed = builder.getRemaining();
        if (typed.startsWith(ExtendedLookup.INTERNAL_TELEPORT_PREFIX)) return Suggestions.empty();

        int wordStart = typed.length();
        while (wordStart > 0 && !WordGaps.isGap(typed.charAt(wordStart - 1))) wordStart--;
        String word = typed.substring(wordStart);
        List<String> finished = List.of(
                ExtendedLookup.mergeLookupTokens(WordGaps.split(typed.substring(0, wordStart))));
        // Everything before the word at the cursor stays as typed.
        SuggestionsBuilder here = builder.createOffset(builder.getStart() + wordStart);

        if (finished.isEmpty() || !ExtendedLookup.isCompleteScope(finished.get(0))) {
            offerScopes(here, word, choices);
        } else if (finished.size() < 2 || !begins(finished.get(1), "time:")) {
            offerTimes(here, word);
        } else {
            int scopeStart = 0;
            while (WordGaps.isGap(typed.charAt(scopeStart))) scopeStart++;
            Suggestions ids = choices.ids(typed.substring(scopeStart), builder.getStart() + scopeStart);
            if (ids != null) return CompletableFuture.completedFuture(ids);
            choices.options(here, word, finished);
        }
        return here.buildFuture();
    }

    /** Offers a word if it begins with what's typed so far, in any letter case. */
    static void offer(SuggestionsBuilder here, String offered, String typed) {
        if (begins(offered, typed)) here.suggest(offered);
    }

    /** The names of the players online now. */
    static Collection<String> onlineNames(CommandSourceStack source) {
        return source.getOnlinePlayerNames();
    }

    private static void offerScopes(SuggestionsBuilder here, String word, Choices choices) {
        offer(here, "radius:", word);
        if (begins(word, "radius:")) {
            int largest = choices.largestRadius();
            for (int radius : HANDY_RADII) {
                if (radius <= largest) offer(here, "radius:" + radius, word);
            }
        }
        if (choices.may(ExtendedLookup.WORLD_PERMISSION)) {
            offer(here, "world:", word);
            if (begins(word, "world:")) {
                for (String dimension : choices.dimensions()) offer(here, "world:" + dimension, word);
            }
        }
        if (choices.may(ExtendedLookup.GLOBAL_PERMISSION)) offer(here, "global", word);
    }

    private static void offerTimes(SuggestionsBuilder here, String word) {
        offer(here, "time:", word);
        for (String time : HANDY_TIMES) offer(here, "time:" + time, word);
    }

    private static boolean begins(String text, String start) {
        return text.toLowerCase(Locale.ROOT).startsWith(start.toLowerCase(Locale.ROOT));
    }

    private record ChoicesOf(CommandSourceStack source) implements Choices {
        @Override
        public int largestRadius() {
            return EventTrailConfig.LOOKUP_MAX_RADIUS.get();
        }

        @Override
        public boolean may(String permission) {
            return EventTrailPermissions.hasExactPermission(source, permission);
        }

        @Override
        public List<String> dimensions() {
            return ExtendedLookup.loadedWorldIds(source);
        }

        @Override
        public Suggestions ids(String lookup, int start) {
            return LookupIdSuggestions.suggest(lookup, start, LookupIdSuggestions::catalog);
        }

        @Override
        public void options(SuggestionsBuilder here, String word, List<String> finished) {
            LookupOptions.suggest(source, here, word, finished);
        }
    }
}
