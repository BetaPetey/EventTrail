package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.commands.investigation.PlayerInvestigationRegistry.RequestTransition;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.permissions.EventTrailPermissions;
import io.github.betapetey.eventtrail.storage.AdvancedLogStorage;
import io.github.betapetey.eventtrail.storage.AdvancedQuery;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Runs {@code /eventtrail lookup}: from the typed words to the first page. Everything here is on the server thread
 * except the search itself.
 */
final class LookupStart {
    /** The player who typed the lookup. */
    interface Asker extends LookupReader.Surroundings {
        UUID id();

        /**
         * The same person as the game knows them now, or null when they aren't online. After a respawn that's another
         * object, and only that one hears anything.
         */
        Asker now();

        /** What the command was allowed when it was typed. */
        boolean mayAsTyped(String permission);

        /** What he's allowed at this moment. */
        boolean mayNow(String permission);

        /** The block he stands in at this moment. */
        BlockPos standsIn();

        void tell(Component line);

        /** Why nothing is searched, for whoever typed the command. With /execute as Bob, that isn't Bob. */
        void refuse(Component line);
    }

    private LookupStart() {
    }

    /** @return 1 when the search was taken, 0 when it was refused */
    static int run(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String typed = StringArgumentType.getString(context, "query");
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(LookupMessages.refusal(CommandTexts.PLAYERS_ONLY));
            return 0;
        }
        if (typed.startsWith(ExtendedLookup.INTERNAL_TELEPORT_PREFIX)) {
            return ExtendedLookup.handleTeleportLink(source, player, typed);
        }
        AdvancedLogStorage storage = usableStorage();
        if (storage == null) {
            source.sendFailure(LookupMessages.refusal(EventTrailAvailabilityMessages.unavailable(source)));
            return 0;
        }
        long now = System.currentTimeMillis();
        boolean taken = start(typed, now, new AskerOf(source, player), source.getServer(),
                query -> ExtendedLookup.runInitialQuery(storage, query, now),
                (remembered, result) -> ExtendedLookup.render(online(source, player.getUUID()), remembered, result));
        return taken ? 1 : 0;
    }

    /** What reading a lookup needs to know. Both may be null for a lookup that needs neither. */
    static LookupReader.Surroundings around(CommandSourceStack source, ServerPlayer player) {
        return new AskerOf(source, player);
    }

    /**
     * Reads the lookup, checks the permissions and hands the search in.
     *
     * @param search asks the storage; runs on a thread of the query queue and may use nothing of the world
     * @param show   shows the first page
     * @return true when the search was taken
     */
    static boolean start(
            String typed, long now, Asker asker, Executor serverThread,
            Function<AdvancedQuery, ExtendedLookup.QueryResult> search,
            BiConsumer<RememberedLookup, ExtendedLookup.QueryResult> show) {
        LookupRequest request;
        switch (LookupReader.read(typed, asker, now)) {
            case LookupReader.Refused refused -> {
                asker.refuse(LookupMessages.refusal(refused.reason()));
                return false;
            }
            case LookupReader.Understood understood -> request = understood.request();
        }
        String denial = ExtendedLookup.revalidateLookupState(asker.id(), request, asker::mayAsTyped);
        if (denial != null) {
            asker.refuse(LookupMessages.refusal(denial));
            return false;
        }

        BlockPos middle = request.scope() == ExtendedLookup.Scope.RADIUS ? asker.standsIn() : null;
        AdvancedQuery query = ExtendedLookup.createAdvancedQuery(request, middle);
        RequestTransition turn = InvestigationSessions.REGISTRY.planInitialLookup(asker.id());
        var handedIn = EventTrailQueryDispatcher.submitPlayerAndDispatch(
                asker.id(),
                () -> search.apply(query),
                () -> taken(asker, turn),
                serverThread,
                () -> samePerson(asker) == null ? null : asker,
                asker,
                (same, result) -> answered(samePerson(asker), turn, request, result, show),
                (same, error) -> failed(samePerson(asker), turn, query, error)
        );
        handedIn.future().whenComplete((result, error) -> ended(asker, error));
        // Only a search that was taken ends what he has on screen.
        if (!handedIn.accepted()) asker.refuse(LookupMessages.refusal(EventTrailQueryDispatcher.busyMessage()));
        return handedIn.accepted();
    }

    /** A lookup that a newer search of the same player stopped never answers. So he hears that, on the server thread. */
    private static void ended(Asker asker, Throwable error) {
        if (!(error instanceof CancellationException)) return;
        // Without a newer search he left, or the server stops.
        if (EventTrailQueryDispatcher.playerOutstandingCount(asker.id()) == 0) return;
        Asker now = samePerson(asker);
        if (now != null) now.tell(LookupMessages.earlierStopped());
    }

    /** Whom the answer goes to, or null for nobody. Never to somebody with another ID. */
    private static Asker samePerson(Asker asker) {
        Asker now = asker.now();
        return now != null && now.id().equals(asker.id()) ? now : null;
    }

    private static ServerPlayer online(CommandSourceStack source, UUID id) {
        return source.getServer().getPlayerList().getPlayer(id);
    }

    private static void failed(Asker asker, RequestTransition turn, AdvancedQuery query, Throwable error) {
        ExtendedLookup.handleLookupFailure(turn, error, query, "lookup",
                () -> asker.mayNow(EventTrailPermissions.STATUS_PERMISSION), asker::tell);
    }

    private static void taken(Asker asker, RequestTransition turn) {
        if (!InvestigationSessions.REGISTRY.admit(turn)) return;
        ExtendedLookup.clearTeleportLinks(asker.id());
        asker.tell(LookupMessages.searching());
    }

    private static void answered(
            Asker asker, RequestTransition turn, LookupRequest request, ExtendedLookup.QueryResult result,
            BiConsumer<RememberedLookup, ExtendedLookup.QueryResult> show) {
        // First of all: the permission check below clears what he has, and that must not be a newer result.
        if (!InvestigationSessions.REGISTRY.isPending(turn)) return;
        // The query of the result says up to which entry was searched, so later pages show the same set.
        RememberedLookup remembered = RememberedLookup.of(request, result.query());
        String denial = ExtendedLookup.revalidateLookupState(asker.id(), remembered, asker::mayNow);
        if (denial != null) {
            asker.tell(LookupMessages.refusal(denial));
            return;
        }
        if (InvestigationSessions.REGISTRY.publishLookup(turn, remembered)) show.accept(remembered, result);
    }

    /** The storage to search, or null when EventTrail isn't ready, has none, or has one that can't be searched. */
    private static AdvancedLogStorage usableStorage() {
        RecordingGate gate = RecordingGate.get();
        return gate.isReady() && gate.storage() instanceof AdvancedLogStorage storage
                ? storage : null;
    }

    private record AskerOf(CommandSourceStack source, ServerPlayer player) implements Asker {
        @Override
        public String currentDimension() {
            return ExtendedLookup.currentWorld(player);
        }

        @Override
        public String findDimension(String typed) {
            return ExtendedLookup.resolveWorld(typed, source);
        }

        @Override
        public List<String> dimensionsNamed(String typed) {
            return ExtendedLookup.dimensionsNamed(typed, ExtendedLookup.loadedWorldIds(source));
        }

        @Override
        public int largestRadius() {
            return EventTrailConfig.LOOKUP_MAX_RADIUS.get();
        }

        @Override
        public UUID id() {
            return player.getUUID();
        }

        @Override
        public Asker now() {
            ServerPlayer now = online(source, id());
            return now == null ? null : new AskerOf(source, now);
        }

        @Override
        public boolean mayAsTyped(String permission) {
            return EventTrailPermissions.hasExactPermission(source, permission);
        }

        @Override
        public boolean mayNow(String permission) {
            // The command's own source keeps the operator level he had when he typed.
            return EventTrailPermissions.hasExactPermission(player.createCommandSourceStack(), permission);
        }

        @Override
        public BlockPos standsIn() {
            return player.blockPosition();
        }

        @Override
        public void tell(Component line) {
            player.sendSystemMessage(line);
        }

        @Override
        public void refuse(Component line) {
            source.sendFailure(line);
        }
    }
}
