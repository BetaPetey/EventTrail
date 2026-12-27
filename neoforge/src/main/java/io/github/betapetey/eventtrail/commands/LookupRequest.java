package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.storage.ActionSelection;
import io.github.betapetey.eventtrail.storage.ThingFilter;

import java.util.List;
import java.util.Objects;

/**
 * One search as an admin asked for it, read whole and never changed afterwards.
 *
 * @param radius        blocks around the admin; 0 unless the scope is a radius
 * @param dimension     the whole ID of the dimension; null for a search of the whole server
 * @param from          first moment of the time window, in milliseconds
 * @param until         last moment of the time window: when the lookup was typed
 * @param timeWord      the length of the window as the page shows it, such as {@code 2h}
 * @param player        the player's name as typed, or null for everybody
 * @param blocksOfItems blocks that belong to the items asked for but have another ID
 * @param commandText   the search as one line that can be typed again and then asks for exactly the same
 */
record LookupRequest(
        ExtendedLookup.Scope scope,
        int radius,
        String dimension,
        long from,
        long until,
        String timeWord,
        String player,
        ActionSelection actions,
        List<ThingFilter> blocks,
        List<ThingFilter> items,
        List<ThingFilter> entities,
        List<String> mods,
        List<String> blocksOfItems,
        int perPage,
        String commandText
) {
    LookupRequest {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(timeWord, "timeWord");
        Objects.requireNonNull(actions, "actions");
        Objects.requireNonNull(commandText, "commandText");
        blocks = List.copyOf(blocks);
        items = List.copyOf(items);
        entities = List.copyOf(entities);
        mods = List.copyOf(mods);
        blocksOfItems = List.copyOf(blocksOfItems);
    }

    /** The length of the time window in milliseconds. */
    long windowMillis() {
        return until - from;
    }
}
