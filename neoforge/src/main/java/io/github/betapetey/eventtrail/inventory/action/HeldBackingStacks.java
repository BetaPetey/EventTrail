package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * FU-139: the player side of one physical action when the open menu's storage is an item the actor holds, an
 * item-bound backing whose producer names that exact stack among its ownership members (Quark's held shulker box).
 * Such a mod may rewrite the held stack's own components (its CONTAINER contents) on every move, so a component-exact
 * whole-inventory capture reads the held stack before and after as two identities, one gone and one new, and a real
 * move is refused as non-conserving.
 *
 * <p>The held stack is keyed by place instead of by its components: the exact object, the one inventory slot it is
 * in, and its count. Only when every pin is the same before and after one action is each pin's own count taken out of
 * its own capture's player side, so the stack's contents are counted once, as the backing's cells. Anything else (the
 * stack moved, replaced, emptied, recounted, missing, or in two slots) leaves both snapshots whole, exactly as before.
 * Item identity stays component-exact for every other stack, including another stack of the same item, and the
 * correlator itself is unchanged.</p>
 */
public final class HeldBackingStacks {
    private HeldBackingStacks() {
    }

    /** The held stacks of a backing: its {@link ItemStack} ownership members when it is item-bound; otherwise none. */
    public static List<ItemStack> of(BackingContextKind kind, List<?> ownershipMembers) {
        if (kind != BackingContextKind.ITEM_BOUND || ownershipMembers == null) return List.of();
        List<ItemStack> held = new ArrayList<>(1);
        for (Object member : ownershipMembers) {
            if (member instanceof ItemStack stack && held.stream().noneMatch(known -> known == stack)) held.add(stack);
        }
        return List.copyOf(held);
    }

    /**
     * The pins of one capture, in {@code held} order: each held stack found, by object identity (never equality), in
     * exactly one non-empty slot of {@code slots}. A held stack in no slot or in more than one has no pin.
     */
    public static List<Pin> pin(int size, IntFunction<ItemStack> slots, List<ItemStack> held) {
        Objects.requireNonNull(slots, "slots");
        Objects.requireNonNull(held, "held");
        if (held.isEmpty()) return List.of();
        List<Pin> pins = new ArrayList<>(held.size());
        for (ItemStack stack : held) {
            int found = -1;
            boolean twice = false;
            for (int slot = 0; slot < size; slot++) {
                if (slots.apply(slot) != stack) continue;
                if (found >= 0) twice = true;
                else found = slot;
            }
            if (found >= 0 && !twice && !stack.isEmpty()) {
                pins.add(new Pin(found, stack, stack.getCount(), InventoryItemIdentity.of(stack)));
            }
        }
        return List.copyOf(pins);
    }

    /**
     * The before and after custody the correlator compares. When both captures hold the same pins (at least one; the
     * same slot, the same object and the same count, in order), each pin's count is taken out of its own capture's
     * player side under the identity it had then. Otherwise, or when a player side does not hold a pinned count, both
     * snapshots are returned unchanged (the same objects).
     */
    public static Keyed key(
            PhysicalInventoryActionCorrelator.Snapshot before,
            List<Pin> beforePins,
            PhysicalInventoryActionCorrelator.Snapshot after,
            List<Pin> afterPins) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        Keyed whole = new Keyed(before, after, false);
        if (beforePins == null || afterPins == null || beforePins.isEmpty() || beforePins.size() != afterPins.size()) {
            return whole;
        }
        for (int i = 0; i < beforePins.size(); i++) {
            if (!beforePins.get(i).samePlace(afterPins.get(i))) return whole;
        }
        Optional<Map<InventoryItemIdentity, Long>> beforePlayer = without(before.player(), beforePins);
        Optional<Map<InventoryItemIdentity, Long>> afterPlayer = without(after.player(), afterPins);
        if (beforePlayer.isEmpty() || afterPlayer.isEmpty()) return whole;
        return new Keyed(
                new PhysicalInventoryActionCorrelator.Snapshot(before.device(), beforePlayer.orElseThrow(), before.cursor()),
                new PhysicalInventoryActionCorrelator.Snapshot(after.device(), afterPlayer.orElseThrow(), after.cursor()),
                true);
    }

    private static Optional<Map<InventoryItemIdentity, Long>> without(Map<InventoryItemIdentity, Long> player,
            List<Pin> pins) {
        Map<InventoryItemIdentity, Long> keyed = new HashMap<>(player);
        for (Pin pin : pins) {
            long left = keyed.getOrDefault(pin.item(), 0L) - pin.count();
            if (left < 0L) return Optional.empty();
            if (left == 0L) keyed.remove(pin.item());
            else keyed.put(pin.item(), left);
        }
        return Optional.of(keyed);
    }

    /**
     * One held stack at one capture: its inventory slot, the exact object, its count and its component-exact identity
     * at that instant (the object itself may be rewritten later).
     */
    public record Pin(int slot, ItemStack stack, int count, InventoryItemIdentity item) {
        public Pin {
            Objects.requireNonNull(stack, "stack");
            Objects.requireNonNull(item, "item");
            if (slot < 0) throw new IllegalArgumentException("slot must not be negative");
            if (count <= 0) throw new IllegalArgumentException("count must be positive");
        }

        /** The same place: the same slot, the same object (identity, never equality) and the same count. */
        public boolean samePlace(Pin other) {
            return other != null && slot == other.slot && stack == other.stack && count == other.count;
        }
    }

    /** The snapshots to correlate, and whether the held stacks were keyed apart from both player sides. */
    public record Keyed(
            PhysicalInventoryActionCorrelator.Snapshot before,
            PhysicalInventoryActionCorrelator.Snapshot after,
            boolean heldKeyedApart) {
        public Keyed {
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }
}
