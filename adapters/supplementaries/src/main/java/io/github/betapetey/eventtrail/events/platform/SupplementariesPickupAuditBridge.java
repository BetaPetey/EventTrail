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
import net.minecraft.core.component.DataComponentType;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Observes only the three native Supplementaries pickup sites. */
public final class SupplementariesPickupAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    private static final ThreadLocal<QuiverTouch> QUIVER_TOUCH = new ThreadLocal<>();

    private SupplementariesPickupAuditBridge() {
    }

    public static boolean quiverPickup(Entity entity, Player picker, ItemStack offered, BooleanSupplier original) {
        QuiverTouch previous = QUIVER_TOUCH.get();
        QuiverTouch touch = null;
        try {
            if (entity instanceof ItemEntity item && item.getItem() == offered) {
                Pickup pickup = begin(entity, picker, offered);
                if (pickup != null) touch = new QuiverTouch(pickup, offered);
            }
        } catch (RuntimeException | LinkageError failure) {
            logFailure(failure);
        }

        // Mask an outer scope even if a nested attempt is ineligible.
        QUIVER_TOUCH.set(touch);
        try {
            boolean success = original.getAsBoolean();
            if (success && touch != null && touch.remainder != null && touch.gain != null) {
                try {
                    ItemEntity item = (ItemEntity) entity;
                    // The native full-absorption branch discards at the commit site.
                    if (item.getItem() == offered && ItemStack.matches(touch.remainder, offered)
                            && item.isRemoved() == offered.isEmpty()
                            && (item.isRemoved() || isLive(item, touch.pickup.level))) {
                        finish(touch.pickup, touch.remainder, touch.gain.before, touch.gain.after);
                    }
                } catch (RuntimeException | LinkageError failure) {
                    logFailure(failure);
                }
            }
            return success;
        } finally {
            if (previous == null) QUIVER_TOUCH.remove();
            else QUIVER_TOUCH.set(previous);
        }
    }

    public static void quiverSetCount(Entity entity, Player picker, ItemStack source, Runnable original) {
        original.run();
        QuiverTouch touch = currentQuiverTouch(entity, picker, source);
        if (touch != null) touch.remainder = source.copy();
    }

    public static <T> T quiverSetComponent(Entity entity, Player picker, ItemStack source,
            ItemStack quiver, DataComponentType<T> component, T value, Supplier<T> original) {
        T previous = original.get();
        QuiverTouch touch = currentQuiverTouch(entity, picker, source);
        if (touch != null && touch.remainder != null) {
            try {
                if (previous != null && value != null && quiver.get(component) == value) {
                    touch.gain = new Gain(exactQuiverCount(touch.pickup, component, previous),
                            exactQuiverCount(touch.pickup, component, value));
                }
            } catch (RuntimeException | LinkageError failure) {
                logFailure(failure);
            }
        }
        return previous;
    }

    public static boolean projectileInsert(Entity entity, Player picker, Inventory inventory,
            ItemStack offered, BooleanSupplier original) {
        Pickup pickup = null;
        long before = 0;
        try {
            if (entity instanceof Projectile && inventory.player == picker && picker.getInventory() == inventory) {
                Pickup candidate = begin(entity, picker, offered);
                if (candidate != null) {
                    before = NeoForgeItemPickupAuditBridge.exactPossessionCount(inventory, candidate.offered);
                    pickup = candidate;
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            logFailure(failure);
        }

        boolean success = original.getAsBoolean();
        if (pickup != null) {
            try {
                if (picker.getInventory() == inventory && isLive(entity, pickup.level)) {
                    finish(pickup, offered.copy(), before,
                            NeoForgeItemPickupAuditBridge.exactPossessionCount(inventory, pickup.offered));
                }
            } catch (RuntimeException | LinkageError failure) {
                logFailure(failure);
            }
        }
        return success;
    }

    private static QuiverTouch currentQuiverTouch(Entity entity, Player picker, ItemStack source) {
        QuiverTouch touch = QUIVER_TOUCH.get();
        return touch != null && touch.pickup.entity == entity && touch.pickup.picker == picker
                && touch.offered == source ? touch : null;
    }

    private static <T> long exactQuiverCount(Pickup pickup, DataComponentType<T> component, T value) {
        // The pinned QuiverContent codec exposes its native stacks as ItemStack.OPTIONAL_CODEC values.
        var ops = pickup.level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var encoded = component.codecOrThrow().encodeStart(ops, value).getOrThrow();
        var items = ItemStack.OPTIONAL_CODEC.listOf().fieldOf("items")
                .decoder().parse(ops, encoded).getOrThrow();
        long count = 0;
        for (ItemStack item : items) {
            if (!item.isEmpty() && ItemStack.isSameItemSameComponents(pickup.offered, item)) {
                count += item.getCount();
            }
        }
        return count;
    }

    private static Pickup begin(Entity entity, Player picker, ItemStack offered) {
        if (!(picker instanceof ServerPlayer player) || !(entity.level() instanceof ServerLevel level)
                || player.level() != level || !level.getServer().isSameThread()
                || !isLive(entity, level) || offered.isEmpty()) {
            return null;
        }

        ActorProvenance actor = NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null)
                .orElse(null);
        boolean command = CommandPresence.inCommand() || (entity instanceof ItemEntity item
                && NeoForgeItemPickupAuditBridge.isCommandDelivery(
                        NeoForgeItemPickupAuditBridge.commandTossed(item), item.getTarget(), player.getUUID()));
        return new Pickup(entity, player, level, entity.blockPosition().immutable(), System.currentTimeMillis(),
                offered.copy(), actor, command);
    }

    private static boolean isLive(Entity entity, ServerLevel level) {
        return entity.level() == level && entity.isAddedToLevel() && !entity.isRemoved()
                && level.getEntity(entity.getUUID()) == entity;
    }

    private static void finish(Pickup pickup, ItemStack remainder, long before, long after) {
        if (pickup.picker.level() != pickup.level || pickup.entity.level() != pickup.level
                || !pickup.level.getServer().isSameThread()) return;

        var accepted = ItemPickupEvidenceVerifier.acceptedStack(pickup.offered, remainder);
        if (accepted.isEmpty() || after - before != accepted.getCount()) return;

        try {
            UniversalContainerTracker.onCommittedPlayerInventoryMutation(pickup.picker);
        } catch (RuntimeException | LinkageError failure) {
            logFailure(failure);
        }

        if (pickup.command || CommandPresence.inCommand() || pickup.actor == null
                || pickup.actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()
                || !EventTrailManager.getInstance().admitCapture()) return;

        ItemPickupEvidenceVerifier.verifyPlayerInventoryGain(pickup.timestamp, pickup.entity.getUUID(),
                        pickup.actor, pickup.level.dimension().location(), pickup.position,
                        pickup.offered, remainder, before, after)
                .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                        evidence, EventTrailManager.getInstance().canAcceptAuditWrite()))
                .ifPresent(record -> EventTrailManager.getInstance().log(record));
    }

    private static void logFailure(Throwable failure) {
        FAILURES.acquire().ifPresent(emission -> LOGGER.error(
                "Could not observe Supplementaries pickup ({}); {} similar pickup failures suppressed",
                EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
    }

    private record Pickup(Entity entity, ServerPlayer picker, ServerLevel level, BlockPos position, long timestamp,
            ItemStack offered, ActorProvenance actor, boolean command) {
    }

    private static final class QuiverTouch {
        final Pickup pickup;
        final ItemStack offered;
        ItemStack remainder;
        Gain gain;

        QuiverTouch(Pickup pickup, ItemStack offered) {
            this.pickup = pickup;
            this.offered = offered;
        }
    }

    private record Gain(long before, long after) {
    }
}
