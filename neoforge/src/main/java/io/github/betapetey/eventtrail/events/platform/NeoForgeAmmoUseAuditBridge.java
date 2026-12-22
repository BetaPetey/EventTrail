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
import java.util.OptionalLong;

/**
 * Measures what one ammunition take of a bow, a crossbow or any weapon on the same vanilla method cost the player:
 * {@code ProjectileWeaponItem#draw}, called by a bow's release after its cancel and power checks and by a crossbow
 * when it finishes loading. One take is one row however many projectiles it makes (Multishot), and a take that cost
 * nothing (creative, Infinity) is a row with a count of zero. Shooting a loaded crossbow takes nothing and never
 * comes here, so whoever shoots it gets no second row.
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
                    player.blockPosition(), ammo, kind, carried, count(player, ammo, kind, carried),
                    carried ? null : holders(player)));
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
            // A mod that hands the item back inside the same take leaves the player no worse off: none taken.
            long taken = Math.max(0L, pending.carried
                    ? pending.before - count(pending.player, pending.ammo, pending.kind, true)
                    : outsideLoss(pending, drawn));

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
                    pending.kind, Math.toIntExact(taken));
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
     * The loss when the stack is in none of the player's slots: made for a creative player, or handed over by a mod.
     * First what a quiver the player carries or wears lost from its own contents (Supplementaries hands over a copy
     * and never shrinks it), then what the stack itself lost. That stack may be a copy, and the game splits one off
     * whatever stack it is given, so its shrinking shows the game's charge and not the player's loss. Only when
     * neither can show a loss is the count inferred: one per drawn projectile the game charged for. It marks each
     * one it gives away (creative, Infinity, Multishot's extra copies) as intangible, so those stay at none.
     *
     * <p>The first of these that can answer decides alone; they are never added up or compared. A holder whose
     * readable contents changed answers even when it lost none of this item, so the row then says none taken although
     * the handed-over stack itself shrank. The other way round, a source nothing can read gives a positive inferred
     * count although no loss was seen. The row does not say which measure its count came from.</p>
     */
    private static long outsideLoss(PendingTake pending, List<ItemStack> drawn) {
        OptionalLong held = heldLoss(pending);
        if (held.isPresent()) return held.getAsLong();
        long shrunk = pending.before - count(pending.player, pending.ammo, pending.kind, false);
        if (shrunk > 0L) return shrunk;
        return drawn.stream()
                .filter(stack -> !stack.isEmpty() && !stack.has(DataComponents.INTANGIBLE_PROJECTILE))
                .count();
    }

    /** A holder that cannot be read costs only this measure, never the row. */
    private static CarriedContents holders(ServerPlayer player) {
        try {
            return CarriedContents.of(player);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("read carried holders", failure);
            return null;
        }
    }

    private static OptionalLong heldLoss(PendingTake pending) {
        try {
            if (pending.holders != null) return pending.holders.lost(pending.kind, pending.level.registryAccess());
        } catch (RuntimeException | LinkageError failure) {
            logFailure("measure a carried holder", failure);
        }
        return OptionalLong.empty();
    }

    /** A carried stack is measured by everything of its kind in the player's slots, any other by itself. */
    private static long count(ServerPlayer player, ItemStack ammo, ItemStack kind, boolean carried) {
        return carried
                ? NeoForgeItemPickupAuditBridge.exactPossessionCount(player.getInventory(), kind)
                : ammo.getCount();
    }

    private static void logFailure(String phase, Throwable failure) {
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
            ItemStack ammo, ItemStack kind, boolean carried, long before, CarriedContents holders) {
        private PendingTake {
            position = position.immutable();
        }
    }
}
