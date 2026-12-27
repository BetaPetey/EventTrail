package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.commands.investigation.PlayerInvestigationRegistry.PlannedLookupPage;
import io.github.betapetey.eventtrail.commands.investigation.PlayerInvestigationRegistry.RequestTransition;
import io.github.betapetey.eventtrail.storage.AdvancedQuery;

import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Function;

/** Asks for another page of the lookup that a player has on screen. Server thread only, except for the search. */
final class LookupPageRequest {
    static final String NOTHING_TO_PAGE = "There's no lookup result for this page any more. Run the lookup again.";

    private LookupPageRequest() {}

    /**
     * The game around a page request, so that the order of the steps can be tested without a server.
     *
     * @param <P> the player
     * @param <R> what a search brings back
     */
    interface Surroundings<P, R> {
        /** The search, which runs on the queue's thread; null when nothing can be searched right now. */
        Function<AdvancedQuery, R> search();

        String unavailable();

        /** One red line for the person who asked. */
        void refuse(String text);

        Executor serverThread();

        /** The player who is online under this ID now, or null. After a respawn that's another object. */
        P playerNow();

        /** The queue has taken the request. Until then, everything on screen stays as it is. */
        void taken(RequestTransition request);

        void answered(RequestTransition request, P player, R result);

        void failed(RequestTransition request, P player, AdvancedQuery query, Throwable error);
    }

    /** 1 when the page was asked for; 0 when not, and then the player can go on turning the pages he has. */
    static <P, R> int ask(UUID playerId, P player, RememberedLookup remembered, int page, Surroundings<P, R> game) {
        Function<AdvancedQuery, R> search = game.search();
        if (search == null) return refused(game, game.unavailable());

        PlannedLookupPage<RememberedLookup> plan =
                InvestigationSessions.REGISTRY.planLookupPage(playerId).orElse(null);
        if (plan == null || !plan.context().equals(remembered)) return refused(game, NOTHING_TO_PAGE);

        RequestTransition request = plan.transition();
        // The same query with another page number keeps its mark, so entries logged since don't move the pages.
        AdvancedQuery query = remembered.query().withPage(page);
        boolean taken = EventTrailQueryDispatcher.submitPlayerAndDispatch(
                playerId,
                () -> search.apply(query),
                () -> game.taken(request),
                game.serverThread(),
                // Logging out ends the request, so whoever logs in again hears nothing of it.
                () -> game.playerNow() == null || !InvestigationSessions.REGISTRY.isPending(request) ? null : player,
                player,
                (same, result) -> game.answered(request, game.playerNow(), result),
                (same, error) -> game.failed(request, game.playerNow(), query, error)).accepted();
        return taken ? 1 : refused(game, EventTrailQueryDispatcher.busyMessage());
    }

    private static int refused(Surroundings<?, ?> game, String text) {
        game.refuse(text);
        return 0;
    }
}
