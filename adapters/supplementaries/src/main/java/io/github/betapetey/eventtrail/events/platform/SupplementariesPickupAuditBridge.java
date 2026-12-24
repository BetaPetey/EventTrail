package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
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
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Observes only the four native Supplementaries pickup sites. */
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
            if (offersToQuiver(entity, offered)) {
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
            if (success && touch != null) settle(touch);
            return success;
        } finally {
            if (previous == null) QUIVER_TOUCH.remove();
            else QUIVER_TOUCH.set(previous);
        }
    }

    /** A ground item offers its own stack. A shot arrow has none in the world: it offers a new copy at each touch. */
    private static boolean offersToQuiver(Entity entity, ItemStack offered) {
        return entity instanceof ItemEntity item ? item.getItem() == offered : entity instanceof AbstractArrow;
    }

    /**
     * Writes the row of a take the mod says it made. When the take isn't clear there is none: a shot arrow's is a gap
     * then, and a ground item's is left to the general rule ({@link GroundTakes}), which watches the same loss.
     */
    private static void settle(QuiverTouch touch) {
        Pickup pickup = touch.pickup;
        try {
            if (isClear(touch) && finish(pickup, touch.remainder, touch.gain.before, touch.gain.after)) return;
            resynchronize(pickup.picker);
        } catch (RuntimeException | LinkageError failure) {
            logFailure(failure);
        }
        if (pickup.entity instanceof AbstractArrow && recordable(pickup)) {
            RecordingGaps.drop(AdapterKey.SUPPLEMENTARIES, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                    "arrow into a Quiver");
        }
    }

    private static boolean isClear(QuiverTouch touch) {
        Entity entity = touch.pickup.entity;
        ItemStack offered = touch.offered;
        Gain gain = touch.gain;
        return touch.remainder != null && gain != null
                && offersToQuiver(entity, offered) && ItemStack.matches(touch.remainder, offered)
                // The native full-absorption branch discards at the commit site.
                && entity.isRemoved() == offered.isEmpty()
                && (entity.isRemoved() || isLive(entity, touch.pickup.level))
                // A command that ran in between, one already over included, may have made part of what is seen here.
                && touch.commands == commandsSoFar()
                // The Quiver still holds the arrows, and still lies where the player carried it.
                && gain.now.getAsLong() == gain.after
                && (!isOneOf(touch.carried, gain.quiver) || isOneOf(carried(touch.pickup.picker), gain.quiver));
    }

    private static long commandsSoFar() {
        return CommandEntryCount.count() + CommandEntryCount.modCommands();
    }

    /** The very stacks in the player's own slots. A Quiver worn in another mod's slot is not among them. */
    private static List<ItemStack> carried(ServerPlayer player) {
        Inventory inventory = player.getInventory();
        List<ItemStack> stacks = new ArrayList<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) stacks.add(inventory.getItem(slot));
        return stacks;
    }

    private static boolean isOneOf(List<ItemStack> stacks, ItemStack wanted) {
        for (ItemStack stack : stacks) {
            if (stack == wanted) return true;
        }
        return false;
    }

    public static void quiverSetCount(Entity entity, Player picker, ItemStack source, Runnable original) {
        QuiverTouch touch = currentQuiverTouch(entity, picker, source);
        // Gone before the mod takes it: a touch inside this one had it, and one arrow is one pickup.
        boolean there = touch != null && isLive(entity, touch.pickup.level);
        original.run();
        if (there) touch.remainder = source.copy();
    }

    public static <T> T quiverSetComponent(Entity entity, Player picker, ItemStack source,
            ItemStack quiver, DataComponentType<T> component, T value, Supplier<T> original) {
        T previous = original.get();
        QuiverTouch touch = currentQuiverTouch(entity, picker, source);
        if (touch != null && touch.remainder != null) {
            try {
                if (previous != null && value != null && quiver.get(component) == value) {
                    touch.gain = new Gain(quiver, exactQuiverCount(touch.pickup, component, previous),
                            exactQuiverCount(touch.pickup, component, value), () -> {
                                T now = quiver.get(component);
                                return now == null ? 0L : exactQuiverCount(touch.pickup, component, now);
                            });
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

    /** Whether the gain is the loss, so the row, if there is to be one, was written. */
    private static boolean finish(Pickup pickup, ItemStack remainder, long before, long after) {
        if (pickup.picker.level() != pickup.level || pickup.entity.level() != pickup.level
                || !pickup.level.getServer().isSameThread()) return false;

        var accepted = ItemPickupEvidenceVerifier.acceptedStack(pickup.offered, remainder);
        if (accepted.isEmpty() || after - before != accepted.getCount()) return false;
        // The mod offers a ground item from the pickup event, where the general rule watches the same loss: count it once.
        if (pickup.entity instanceof ItemEntity item) GroundTakes.taken(item, accepted.getCount());

        resynchronize(pickup.picker);

        if (!recordable(pickup) || !EventTrailManager.getInstance().admitCapture()) return true;

        ItemPickupEvidenceVerifier.verifyPlayerInventoryGain(pickup.timestamp, pickup.entity.getUUID(),
                        pickup.actor, pickup.level.dimension().location(), pickup.position,
                        pickup.offered, remainder, before, after)
                .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                        evidence, EventTrailManager.getInstance().canAcceptAuditWrite()))
                .ifPresent(record -> EventTrailManager.getInstance().log(record));
        return true;
    }

    private static void resynchronize(ServerPlayer picker) {
        try {
            UniversalContainerTracker.onCommittedPlayerInventoryMutation(picker);
        } catch (RuntimeException | LinkageError failure) {
            logFailure(failure);
        }
    }

    /** A real player's own pickup, outside every command, with pickups switched on. */
    private static boolean recordable(Pickup pickup) {
        return !pickup.command && !CommandPresence.inCommand() && pickup.actor != null
                && pickup.actor.actorKind() != ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                && EventTrailConfig.TRACK_ITEM_PICKUPS.get();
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
        final List<ItemStack> carried;
        final long commands = commandsSoFar();
        ItemStack remainder;
        Gain gain;

        QuiverTouch(Pickup pickup, ItemStack offered) {
            this.pickup = pickup;
            this.offered = offered;
            carried = carried(pickup.picker);
        }
    }

    private record Gain(ItemStack quiver, long before, long after, LongSupplier now) {
    }
}
