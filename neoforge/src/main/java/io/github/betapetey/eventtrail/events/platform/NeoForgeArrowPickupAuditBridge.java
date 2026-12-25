package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceVerifier;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * GF-DROPPICK part (c): measures the touching player's own inventory gain
 * across the one tryPickup call inside {@link AbstractArrow#playerTouch}.
 * Direct backpack, block and network inserts never cross this boundary.
 */
public final class NeoForgeArrowPickupAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURE_DIAGNOSTICS =
            new RateLimitedDiagnosticGate(60_000L);
    private static final Boundary INACTIVE = new Boundary(null);

    private NeoForgeArrowPickupAuditBridge() {
    }

    public static Boundary begin(AbstractArrow arrow, Player player) {
        try {
            if (!(player instanceof ServerPlayer serverPlayer)
                    || arrow == null
                    || !(arrow.level() instanceof ServerLevel level)
                    || serverPlayer.level() != level
                    || !level.getServer().isSameThread()
                    || !arrow.isAddedToLevel()
                    || arrow.isRemoved()
                    || level.getEntity(arrow.getUUID()) != arrow) {
                return INACTIVE;
            }

            ActorProvenance actor = resolveAuditActor(serverPlayer);
            List<ItemStack> before = snapshot(serverPlayer.getInventory());
            return new Boundary(new PendingTouch(
                    System.currentTimeMillis(), arrow, arrow.getUUID(), serverPlayer,
                    level, actor, arrow.blockPosition(), before));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture arrow-pickup input", failure);
            return INACTIVE;
        }
    }

    public static void finish(Boundary boundary, AbstractArrow arrow, Player player) {
        PendingTouch pending = boundary == null ? null : boundary.claim();
        if (pending == null) return;

        try {
            if (arrow != pending.arrow
                    || player != pending.player
                    || arrow.level() != pending.level
                    || pending.player.level() != pending.level
                    || !pending.level.getServer().isSameThread()) {
                return;
            }

            List<StackCount> before = countByKind(pending.before);
            List<StackCount> after = countByKind(snapshot(pending.player.getInventory()));
            if (sameCounts(before, after)) return;

            try {
                UniversalContainerTracker.onCommittedPlayerInventoryMutation(pending.player);
            } catch (RuntimeException | LinkageError failure) {
                logFailure("resynchronize container possession", failure);
            }

            for (StackCount stack : before) {
                if (countOf(after, stack.kind) < stack.count) return;
            }

            if (pending.actor == null
                    || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()
                    || pending.actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                    || !EventTrailManager.getInstance().admitCapture()) {
                return;
            }

            for (StackCount stack : after) {
                long countBefore = countOf(before, stack.kind);
                long countAfter = stack.count;
                if (countAfter <= countBefore) continue;

                ItemStack gained = stack.kind.copyWithCount(Math.toIntExact(countAfter - countBefore));
                ItemPickupEvidenceVerifier.verifyPlayerInventoryGain(
                                pending.timestamp,
                                pending.arrowId,
                                pending.actor,
                                pending.level.dimension().location(),
                                pending.position,
                                gained,
                                ItemStack.EMPTY,
                                countBefore,
                                countAfter)
                        .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                                evidence,
                                EventTrailManager.getInstance().canAcceptAuditWrite()))
                        .ifPresent(entry -> EventTrailManager.getInstance().log(entry));
            }
        } catch (RuntimeException | LinkageError failure) {
            logFailure("verify arrow-pickup possession", failure);
        }
    }

    private static List<ItemStack> snapshot(Inventory inventory) {
        List<ItemStack> stacks = new ArrayList<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty()) stacks.add(stack.copy());
        }
        return stacks;
    }

    private static List<StackCount> countByKind(List<ItemStack> stacks) {
        List<StackCount> counts = new ArrayList<>();
        for (ItemStack stack : stacks) {
            int index = indexOfKind(counts, stack);
            if (index < 0) {
                counts.add(new StackCount(stack, stack.getCount()));
            } else {
                StackCount old = counts.get(index);
                counts.set(index, new StackCount(old.kind, old.count + stack.getCount()));
            }
        }
        return counts;
    }

    private static boolean sameCounts(List<StackCount> before, List<StackCount> after) {
        if (before.size() != after.size()) return false;
        for (StackCount stack : before) {
            if (countOf(after, stack.kind) != stack.count) return false;
        }
        return true;
    }

    private static long countOf(List<StackCount> counts, ItemStack kind) {
        int index = indexOfKind(counts, kind);
        return index < 0 ? 0L : counts.get(index).count;
    }

    private static int indexOfKind(List<StackCount> counts, ItemStack kind) {
        for (int index = 0; index < counts.size(); index++) {
            if (ItemStack.isSameItemSameComponents(counts.get(index).kind, kind)) return index;
        }
        return -1;
    }

    private static ActorProvenance resolveAuditActor(ServerPlayer player) {
        try {
            return NeoForgePlayerProvenance.captureTaker(player, ActorProvenance.Causality.DIRECT, null)
                    .orElse(null);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("resolve arrow-pickup actor", failure);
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

    /** Opaque token for one synchronous tryPickup call. */
    public static final class Boundary {
        private PendingTouch pending;

        private Boundary(PendingTouch pending) {
            this.pending = pending;
        }

        private synchronized PendingTouch claim() {
            PendingTouch claimed = pending;
            pending = null;
            return claimed;
        }
    }

    private record PendingTouch(
            long timestamp, AbstractArrow arrow, UUID arrowId, ServerPlayer player,
            ServerLevel level, ActorProvenance actor, BlockPos position, List<ItemStack> before) {
        private PendingTouch {
            position = position.immutable();
            before = List.copyOf(before);
        }
    }

    private record StackCount(ItemStack kind, long count) {
    }
}
