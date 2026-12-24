package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemPickupEvidence;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.EventTrailText;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Ground items a mod takes while a player touches them, before the game's own pickup runs: a bag that absorbs the stack
 * in {@code ItemEntityPickupEvent.Pre}. The game then has nothing left to pick up and posts no further event, so the
 * ordinary pickup boundary never sees these items.
 *
 * <p>That a stack vanished at a touch is not enough: a script may delete it or give it to somebody else. A row needs a
 * proof that the toucher's own bag got the items, from a named hook at the bag's insert or from what a carried bag holds
 * more than before ({@link CarriedStores}). What the ground lost without one is no row and one gap. A ground item the
 * mod discards counts as wholly lost, whatever count its stack still shows.</p>
 *
 * <p>Nothing counts twice: an ordinary insertion, a proved Sack share and another touch of the same item inside the
 * dispatch are taken off first, whoever they belong to.</p>
 */
public final class GroundTakes {
    static final String PLACE_NOT_KNOWN = " (where it went isn't known)";
    private static final int MAX_NAME_CHARS = 120;
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    private static final ThreadLocal<Take> OPEN = new ThreadLocal<>();

    private GroundTakes() {
    }

    /** Opens the window of one touch. The result must be handed to {@link #close} on the same thread; it may be null. */
    static Take open(ItemEntity entity, Player player, BooleanSupplier duringCommand) {
        Take outer = OPEN.get();
        Take take = null;
        try {
            if ((outer != null || EventTrailConfig.TRACK_ITEM_PICKUPS.get())
                    && player instanceof ServerPlayer toucher && entity.level() instanceof ServerLevel level
                    && player.level() == level && level.getServer().isSameThread() && live(entity, level)
                    && !entity.getItem().isEmpty()) {
                boolean credited = !duringCommand.getAsBoolean() && !NeoForgeItemPickupAuditBridge.isCommandDelivery(
                        NeoForgeItemPickupAuditBridge.commandTossed(entity), entity.getTarget(), player.getUUID())
                        && !NeoForgeItemPickupAuditBridge.isBossGift(entity, player);
                take = new Take(outer, entity, toucher, level, duringCommand, credited);
            }
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture a touched ground item", failure);
        }
        if (take != null) OPEN.set(take);
        return take;
    }

    /** Ends the window and writes its rows; a dispatch that threw writes none. */
    static void close(Take take, boolean returned) {
        if (take == null) return;
        if (take.outer == null) OPEN.remove();
        else OPEN.set(take.outer);
        try {
            int rest = take.lost() - take.accounted;
            if (rest <= 0) return;
            taken(take.outer, take.entity, rest);
            for (Take outer = take.outer; outer != null; outer = outer.outer) outer.shared |= outer.player == take.player;
            if (returned && take.credited) take.publish(rest);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("record a taken ground item", failure);
        }
    }

    /** These items of the ground stack are accounted for elsewhere: they never count for any open touch of it. */
    static void taken(ItemEntity entity, int count) {
        taken(OPEN.get(), entity, count);
    }

    private static void taken(Take from, ItemEntity entity, int count) {
        if (count <= 0) return;
        for (Take take = from; take != null; take = take.outer) {
            if (take.entity == entity) take.accounted += count;
        }
    }

    /** Whether the toucher's own bags got exactly what this ground stack lost beside {@code share}, and that is something. */
    static boolean restIsProved(ItemEntity entity, int share) {
        Take take = OPEN.get();
        if (take == null || take.entity != entity || !take.credited || take.player.level() != take.level) return false;
        int rest = take.lost() - take.accounted - share;
        return rest > 0 && sum(take.proved()) == rest;
    }

    /** A named hook saw this many of the touched items go into a bag of the toucher; {@code means} is the shown detail. */
    static void name(ItemStack offered, String means, int count) {
        name(offered, means, count, player -> true);
    }

    /** The same, when {@code own} finds the bag among what the toucher carries. */
    public static void name(ItemStack offered, String means, int count, Predicate<ServerPlayer> own) {
        Take take = OPEN.get();
        if (take == null || count <= 0 || !ItemStack.isSameItemSameComponents(take.original, offered)
                || !own.test(take.player)) return;
        take.named.merge(means, count, Integer::sum);
    }

    /** A bag or an upgrade as a row's detail shows it. */
    static String named(ItemStack stack) {
        return EventTrailText.boundWithEllipsis(DisplayNameResolver.stackDisplayName(stack), MAX_NAME_CHARS)
                + " (" + BuiltInRegistries.ITEM.getKey(stack.getItem()) + ")";
    }

    private static int sum(Map<String, Integer> shares) {
        return shares.values().stream().mapToInt(Integer::intValue).sum();
    }

    /**
     * Runs one mod call that takes a ground item for a player outside a touch (a carried magnet's pull). Everything it
     * took went where {@code means} says. A placed machine passes no player, and then nothing is watched.
     */
    public static boolean pull(ItemEntity entity, Player player, java.util.function.Supplier<String> means,
            BooleanSupplier original) {
        Take take = open(entity, player, CommandPresence::inCommand);
        boolean returned = false;
        try {
            boolean moved = original.getAsBoolean();
            if (moved && take != null) name(take.original, means.get(), take.lost() - take.accounted);
            returned = true;
            return moved;
        } finally {
            close(take, returned);
        }
    }

    private static boolean live(ItemEntity entity, ServerLevel level) {
        return entity.isAddedToLevel() && !entity.isRemoved() && level.getEntity(entity.getUUID()) == entity;
    }

    private static void logFailure(String phase, Throwable failure) {
        FAILURES.acquire().ifPresent(emission -> LOGGER.error("Could not {} ({}); suppressed {} similar failure(s)",
                phase, EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
    }

    /** One player's touch of one ground item, as it was before any mod saw the touch. */
    static final class Take {
        private final Take outer;
        private final ItemEntity entity;
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BooleanSupplier duringCommand;
        private final ItemStack original;
        private final BlockPos position;
        private final long timestamp = System.currentTimeMillis();
        private final long commands = CommandEntryCount.count();
        private final Map<String, Integer> named = new LinkedHashMap<>(0);
        private final CarriedStores stores;
        private final boolean credited;
        /** A touch inside this one took something for the same player, so a carried bag's gain may be that touch's. */
        private boolean shared;
        private int accounted;

        private Take(Take outer, ItemEntity entity, ServerPlayer player, ServerLevel level,
                BooleanSupplier duringCommand, boolean credited) {
            this.outer = outer;
            this.entity = entity;
            this.player = player;
            this.level = level;
            this.duringCommand = duringCommand;
            this.credited = credited;
            original = entity.getItem().copy();
            position = entity.blockPosition().immutable();
            stores = credited ? new CarriedStores(player, original) : null;
        }

        /** What the toucher's own bags demonstrably got, by the shown detail. */
        private Map<String, Integer> proved() {
            Map<String, Integer> shares = new LinkedHashMap<>(named);
            if (stores != null && !shared) stores.gains().forEach((means, gain) -> shares.merge(means, gain, Integer::sum));
            return shares;
        }

        /** What the ground lost since the touch began; 0 when the item left the world alive or became another item. */
        private int lost() {
            Entity.RemovalReason removal = entity.getRemovalReason();
            if (removal != null) return removal.shouldDestroy() ? original.getCount() : 0;
            ItemStack now = entity.getItem();
            if (entity.level() != level || !now.isEmpty() && !ItemStack.isSameItemSameComponents(original, now)) return 0;
            return Math.max(0, original.getCount() - now.getCount());
        }

        private void publish(int count) {
            if (player.isRemoved() || duringCommand.getAsBoolean() || CommandEntryCount.count() != commands
                    || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()) return;
            ActorProvenance actor = NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null)
                    .orElse(null);
            if (actor == null || actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                    || !EventTrailManager.getInstance().admitCapture()) return;

            // Bags that claim more than the ground lost prove nothing.
            Map<String, Integer> shares = proved();
            int proved = sum(shares);
            if (proved > count) proved = 0;
            else shares.forEach((means, share) -> write(actor, share, means));
            if (count > proved) {
                RecordingGaps.drop(null, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "ground item gone at a touch");
            }
        }

        private void write(ActorProvenance actor, int count, String means) {
            EventTrailManager.getInstance().log(ItemPickupEvidenceNormalizer.toAuditRecord(
                    new CommittedItemPickupEvidence(timestamp, entity.getUUID(), actor, level.dimension().location(),
                            position, original.copyWithCount(count), CommittedItemPickupEvidence.ProofKind.GROUND_LOSS),
                    EventTrailManager.getInstance().canAcceptAuditWrite(), means));
        }
    }
}
