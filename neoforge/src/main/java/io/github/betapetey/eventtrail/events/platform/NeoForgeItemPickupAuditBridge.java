package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceVerifier;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * NeoForge 1.21.1 boundary around the one player-inventory insertion in
 * {@link ItemEntity#playerTouch}. Direct backpack, block, and network inserts
 * never cross this boundary and therefore cannot acquire player attribution.
 */
public final class NeoForgeItemPickupAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURE_DIAGNOSTICS =
            new RateLimitedDiagnosticGate(60_000L);
    private static final Boundary INACTIVE = new Boundary(null);
    /**
     * FU-417: item entities a command tossed through a player's own drop (vanilla /give's overflow). Weak, so a mark
     * never keeps an item alive; each value refers back to its exact key, because Entity.equals compares entity
     * numbers only and a mark must hold for the one instance the command tossed.
     */
    private static final Map<ItemEntity, WeakReference<ItemEntity>> COMMAND_TOSSED =
            Collections.synchronizedMap(new WeakHashMap<>());

    private NeoForgeItemPickupAuditBridge() {
    }

    /**
     * FU-417 (the Owner, 12-04, item C; 12:12 AM 12-06): /give puts what fits into the player's inventory and tosses
     * the rest at the player through the player's own drop, then lets only that player pick it up at once. That
     * pickup is the command delivering its own items, so it writes no pickup row, the same as a /give into an
     * inventory with room. Called for every toss CommonHooks returns; it marks the item only while a command is known
     * to run ({@link CommandPresence#knownInCommand}), so a toss whose command state cannot be read stays unmarked and
     * its pickup keeps its row. Summoned items and spilled loot never pass a player's toss, so their pickups keep
     * their rows. Known limit: the mark lives in memory on this item entity only, so a pickup after a restart, after
     * the item's chunk unloads and loads again, or after the item goes through a portal (a new entity) writes the row
     * it wrote before FU-417; and when vanilla merges it on the ground with an unmarked item named for the same player
     * ({@code ItemEntity.tryToMerge}), the surviving entity's mark decides for the whole pile, so the summoned item's
     * count can lose its row or the overflow's count can gain one. Never throws.
     */
    public static void observeCommandToss(ItemEntity entity) {
        try {
            if (entity == null || !CommandPresence.knownInCommand()) return;
            COMMAND_TOSSED.put(entity, new WeakReference<>(entity));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("mark a command's item toss", failure);
        }
    }

    /** True only for the exact instance {@link #observeCommandToss} marked. */
    static boolean commandTossed(ItemEntity entity) {
        if (entity == null) return false;
        WeakReference<ItemEntity> mark = COMMAND_TOSSED.get(entity);
        return mark != null && mark.get() == entity;
    }

    /**
     * FU-417: a pickup is the command's own delivery only when a command tossed the item and set the picking player as
     * the one player who may take it (/give's overflow). A command toss nobody was named for, or a pickup by anyone
     * else, keeps its row.
     */
    static boolean isCommandDelivery(boolean tossedByCommand, UUID target, UUID picker) {
        return tossedByCommand && target != null && target.equals(picker);
    }

    /** Captures immutable post-Pre input and exact accountable possession count. */
    public static Boundary begin(
            ItemEntity itemEntity,
            Inventory inventory,
            ItemStack sourceStack) {
        try {
            if (inventory == null
                    || !(inventory.player instanceof ServerPlayer player)
                    || itemEntity == null
                    || sourceStack == null
                    || sourceStack.isEmpty()
                    || itemEntity.getItem() != sourceStack
                    || player.getInventory() != inventory
                    || !(itemEntity.level() instanceof ServerLevel level)
                    || player.level() != level
                    || !level.getServer().isSameThread()
                    || !itemEntity.isAddedToLevel()
                    || itemEntity.isRemoved()
                    || level.getEntity(itemEntity.getUUID()) != itemEntity) {
                return INACTIVE;
            }

            ItemStack original = sourceStack.copy();
            return new Boundary(new PendingInsertion(
                    System.currentTimeMillis(),
                    itemEntity,
                    inventory,
                    player,
                    sourceStack,
                    level,
                    resolveAuditActor(player),
                    itemEntity.getUUID(),
                    itemEntity.blockPosition(),
                    original,
                    exactPossessionCount(inventory, original),
                    isCommandDelivery(
                            commandTossed(itemEntity), itemEntity.getTarget(), player.getUUID())));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture item-pickup input", failure);
            return INACTIVE;
        }
    }

    /**
     * Verifies the exact original-minus-remainder delta against the player's
     * component-aware inventory gain immediately after Inventory.add returns.
     */
    public static void finish(
            Boundary boundary,
            ItemEntity itemEntity,
            Inventory inventory,
            ItemStack remainder) {
        PendingInsertion pending = boundary == null ? null : boundary.claim();
        if (pending == null) return;

        try {
            if (itemEntity != pending.itemEntity
                    || inventory != pending.inventory
                    || inventory.player != pending.player
                    || remainder != pending.sourceStack
                    || itemEntity.getItem() != pending.sourceStack
                    || itemEntity.level() != pending.level
                    || pending.player.level() != pending.level
                    || !pending.level.getServer().isSameThread()
                    || !itemEntity.isAddedToLevel()
                    || itemEntity.isRemoved()
                    || pending.level.getEntity(pending.itemEntityId) != itemEntity) {
                return;
            }

            long after = exactPossessionCount(inventory, pending.originalStack);
            ItemStack remainderSnapshot = remainder == null ? null : remainder.copy();
            ItemStack accepted = ItemPickupEvidenceVerifier.acceptedStack(
                    pending.originalStack, remainderSnapshot);
            if (accepted.isEmpty()
                    || after < pending.possessionBefore
                    || after - pending.possessionBefore != accepted.getCount()) {
                return;
            }

            try {
                UniversalContainerTracker.onCommittedPlayerInventoryMutation(pending.player);
            } catch (RuntimeException | LinkageError failure) {
                logFailure("resynchronize container possession", failure);
            }
            // FU-417: the command's own delivery (/give's overflow) writes no row; the resync above still ran.
            if (pending.commandDelivery) return;
            if (pending.actor == null
                    || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()
                    || pending.actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                    || !EventTrailManager.getInstance().admitCapture()) {
                return;
            }

            ItemPickupEvidenceVerifier.verifyPlayerInventoryGain(
                            pending.timestamp,
                            pending.itemEntityId,
                            pending.actor,
                            pending.level.dimension().location(),
                            pending.position,
                            pending.originalStack,
                            remainderSnapshot,
                            pending.possessionBefore,
                            after)
                    .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                            evidence,
                            EventTrailManager.getInstance().canAcceptAuditWrite()))
                    .ifPresent(entry -> EventTrailManager.getInstance().log(entry));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("verify item-pickup possession", failure);
        }
    }

    static long exactPossessionCount(Inventory inventory, ItemStack identity) {
        if (inventory == null || identity == null || identity.isEmpty()) return 0L;
        long total = 0L;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, identity)) {
                total = Math.addExact(total, stack.getCount());
            }
        }
        return total;
    }

    private static ActorProvenance resolveAuditActor(ServerPlayer player) {
        try {
            return NeoForgePlayerProvenance.capture(
                            player,
                            ActorProvenance.Causality.DIRECT,
                            null)
                    .orElse(null);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("resolve item-pickup actor", failure);
            return null;
        }
    }

    private static void logFailure(String phase, Throwable failure) {
        FAILURE_DIAGNOSTICS.acquire().ifPresent(emission -> {
            long suppressed = emission.suppressedSinceLastEmission();
            if (suppressed == 0L) {
                LOGGER.error("Could not {} ({})",
                        phase, EventTrailDiagnostics.safeFailureSummary(failure));
            } else {
                LOGGER.error("Could not {} ({}); suppressed {} similar pickup failure(s)",
                        phase, EventTrailDiagnostics.safeFailureSummary(failure), suppressed);
            }
        });
    }

    /** Opaque token valid only around one synchronous Inventory.add invocation. */
    public static final class Boundary {
        private PendingInsertion pending;

        private Boundary(PendingInsertion pending) {
            this.pending = pending;
        }

        private synchronized PendingInsertion claim() {
            PendingInsertion claimed = pending;
            pending = null;
            return claimed;
        }
    }

    private record PendingInsertion(
            long timestamp,
            ItemEntity itemEntity,
            Inventory inventory,
            ServerPlayer player,
            ItemStack sourceStack,
            ServerLevel level,
            ActorProvenance actor,
            java.util.UUID itemEntityId,
            net.minecraft.core.BlockPos position,
            ItemStack originalStack,
            long possessionBefore,
            boolean commandDelivery) {
        private PendingInsertion {
            position = position.immutable();
            originalStack = originalStack.copy();
        }

        @Override
        public ItemStack originalStack() {
            return originalStack.copy();
        }
    }
}
