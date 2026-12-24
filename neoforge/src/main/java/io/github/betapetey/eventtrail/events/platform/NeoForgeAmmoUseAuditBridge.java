package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemUseEvidence;
import io.github.betapetey.eventtrail.events.evidence.ItemUseEvidenceNormalizer;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * Measures what one ammunition take of a bow, a crossbow or any weapon on the same vanilla method cost the player:
 * {@code ProjectileWeaponItem#draw}, called by a bow's release after its cancel and power checks and by a crossbow
 * when it finishes loading. One take is one row however many projectiles it makes (Multishot), and a take that cost
 * nothing (creative, Infinity) is a row with a count of zero. A count is only ever a loss that was seen, in the
 * player's slots or in a holder; a take whose cost nothing shows is no row. Shooting a loaded crossbow takes nothing
 * and never comes here, so whoever shoots it gets no second row.
 *
 * <p>Only a real player's own input counts: that player's packet, or their item's use tick or mod payload when no
 * packet is open ({@link NeoForgeLaunchEvidence#scopeActor}). A mob, a fake player and a take inside a command or a
 * hit-back write nothing.</p>
 */
public final class NeoForgeAmmoUseAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURE_DIAGNOSTICS =
            new RateLimitedDiagnosticGate(60_000L);
    private static final Boundary INACTIVE = new Boundary(null);

    private NeoForgeAmmoUseAuditBridge() {
    }

    public static Boundary begin(ItemStack ammo, LivingEntity shooter) {
        try {
            if (!(shooter instanceof ServerPlayer player)
                    || ammo == null
                    || ammo.isEmpty()
                    || !(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()
                    || !ownInput(player, level)) {
                return INACTIVE;
            }
            ItemStack kind = ammo.copyWithCount(1);
            boolean carried = carries(player.getInventory(), ammo);
            return new Boundary(new PendingTake(
                    System.currentTimeMillis(), player, level,
                    NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null).orElse(null),
                    player.blockPosition(), kind, carried, carried ? possessed(player, kind) : 0L,
                    carried ? null : holders(player, level)));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture ammunition-use input", failure);
            return INACTIVE;
        }
    }

    public static void finish(Boundary boundary, List<ItemStack> drawn) {
        PendingTake pending = boundary == null ? null : boundary.claim();
        if (pending == null || drawn == null || drawn.isEmpty()) return;

        try {
            if (!pending.level.getServer().isSameThread()) return;
            CarriedContents.Loss loss = pending.carried
                    // A mod that hands the item back inside the same take leaves the player no worse off: none taken.
                    ? new CarriedContents.Loss(pending.kind,
                            Math.max(0L, pending.before - possessed(pending.player, pending.kind)))
                    : outsideLoss(pending, drawn);
            if (loss == null) return;
            long taken = loss.count();

            if (taken > 0L) {
                try {
                    UniversalContainerTracker.onCommittedPlayerInventoryMutation(pending.player);
                } catch (RuntimeException | LinkageError failure) {
                    logFailure("resynchronize container possession", failure);
                }
            }

            // No proven real player (a fake player among them): no row, and no missed action to count.
            if (pending.actor == null
                    || !EventTrailConfig.TRACK_ITEM_USES.get()
                    || !EventTrailManager.getInstance().admitCapture()) {
                return;
            }

            CommittedItemUseEvidence evidence = new CommittedItemUseEvidence(
                    pending.timestamp, pending.actor, pending.level.dimension().location(), pending.position,
                    loss.kind(), Math.toIntExact(taken));
            EventTrailManager.getInstance().log(ItemUseEvidenceNormalizer.toAuditRecord(
                    evidence, EventTrailManager.getInstance().canAcceptAuditWrite()));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("record ammunition use", failure);
        }
    }

    private static boolean ownInput(ServerPlayer player, ServerLevel level) {
        if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()) return false;
        // An invalidated packet context proves nobody, and never falls back to the use-tick scope.
        ServerPlayer acting = NeoForgeProjectileActionAuditBridge.actionContextPresent()
                ? NeoForgeProjectileActionAuditBridge.actingPlayer()
                : NeoForgeLaunchEvidence.scopeActor(level);
        return acting == player;
    }

    /** Whether the weapon draws from this very stack in the player's own slots, both hands included. */
    private static boolean carries(Inventory inventory, ItemStack ammo) {
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot) == ammo) return true;
        }
        return false;
    }

    /**
     * The loss when the stack is in none of the player's slots: made for a creative player, or handed over by a mod. It
     * is what a quiver the player carries or wears lost from its own contents. When none shows a loss, the take cost
     * nothing if the game gave every projectile away: it marks those (creative, Infinity) as intangible. Otherwise
     * nothing shows what the player lost, and the answer is null.
     *
     * <p>The handed-over stack itself proves nothing, though the game splits one off it. It can be a copy whose
     * original lost another number, or an arrow made for this shot that nobody lost (Genetics Resequenced's Infinity
     * gene).</p>
     */
    private static CarriedContents.Loss outsideLoss(PendingTake pending, List<ItemStack> drawn) {
        CarriedContents.Loss held = heldLoss(pending);
        if (held != null) return held;
        return drawn.stream().allMatch(stack -> stack.isEmpty() || stack.has(DataComponents.INTANGIBLE_PROJECTILE))
                ? new CarriedContents.Loss(pending.kind, 0L)
                : null;
    }

    private static CarriedContents holders(ServerPlayer player, ServerLevel level) {
        try {
            return CarriedContents.of(player, level.registryAccess());
        } catch (RuntimeException | LinkageError failure) {
            logFailure("read carried holders", failure);
            return null;
        }
    }

    private static CarriedContents.Loss heldLoss(PendingTake pending) {
        try {
            if (pending.holders != null) return pending.holders.lost(pending.kind);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("measure a carried holder", failure);
        }
        return null;
    }

    /** Everything of this kind in the player's slots. */
    private static long possessed(ServerPlayer player, ItemStack kind) {
        return NeoForgeItemPickupAuditBridge.exactPossessionCount(player.getInventory(), kind);
    }

    static void logFailure(String phase, Throwable failure) {
        FAILURE_DIAGNOSTICS.acquire().ifPresent(emission -> {
            long suppressed = emission.suppressedSinceLastEmission();
            if (suppressed == 0L) {
                LOGGER.error("Could not {} ({})", phase, EventTrailDiagnostics.safeFailureSummary(failure));
            } else {
                LOGGER.error("Could not {} ({}); suppressed {} similar ammunition-use failure(s)",
                        phase, EventTrailDiagnostics.safeFailureSummary(failure), suppressed);
            }
        });
    }

    /** Opaque token for one synchronous take. */
    public static final class Boundary {
        private PendingTake pending;

        private Boundary(PendingTake pending) {
            this.pending = pending;
        }

        private synchronized PendingTake claim() {
            PendingTake claimed = pending;
            pending = null;
            return claimed;
        }
    }

    private record PendingTake(
            long timestamp, ServerPlayer player, ServerLevel level, ActorProvenance actor, BlockPos position,
            ItemStack kind, boolean carried, long before, CarriedContents holders) {
        private PendingTake {
            position = position.immutable();
        }
    }
}
