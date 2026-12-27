package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.storage.AdvancedQuery;

/**
 * What a player's lookup leaves behind so that he can turn its pages.
 *
 * @param radius       only means something with a radius as the scope
 * @param dimension    null for the whole server
 * @param timeWord     the time as it was typed
 * @param commandText  the search written out again
 * @param windowMillis how far back the search goes
 * @param query        the query that was really run; its mark keeps all pages on the same set of entries
 */
record RememberedLookup(ExtendedLookup.Scope scope, int radius, String dimension, String timeWord, String commandText,
                        long windowMillis, int perPage, AdvancedQuery query) {

    static RememberedLookup of(LookupRequest request, AdvancedQuery query) {
        return new RememberedLookup(request.scope(), request.radius(), request.dimension(), request.timeWord(),
                request.commandText(), request.windowMillis(), request.perPage(), query);
    }

    /** The same result, showing the page of this query. */
    RememberedLookup showing(AdvancedQuery pageQuery) {
        return new RememberedLookup(
                scope, radius, dimension, timeWord, commandText, windowMillis, perPage, pageQuery);
    }
}
