package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.BlockFluids;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A bucket, or another fluid container, used by hand on a block that holds fluid. No item stays in the block, but the
 * container goes in as it was and comes back as it is now, the same two rows a pour in a screen writes.
 *
 * <p>The proof is the block's own fluid: it must have changed by exactly what that one container lost or gained.</p>
 */
final class HandPour {
    private final Level level;
    private final BlockPos position;
    private final BlockEntity block;
    private final InventoryItemIdentity used;
    private final Map<BlockFluids.Kind, Long> usedHeld;
    private final Map<BlockFluids.Kind, Long> before;

    private HandPour(Level level, BlockPos position, BlockEntity block, InventoryItemIdentity used,
                     Map<BlockFluids.Kind, Long> usedHeld, Map<BlockFluids.Kind, Long> before) {
        this.level = level;
        this.position = position;
        this.block = block;
        this.used = used;
        this.usedHeld = usedHeld;
        this.before = before;
    }

    /** Null when the hand holds no fluid container, or the block shows no fluid store or cannot be read. */
    static HandPour begin(Level level, BlockPos position, BlockEntity block, ItemStack held) {
        if (held.isEmpty() || block == null) return null;
        try {
            var usedHeld = BlockFluids.in(held);
            var before = usedHeld == null ? null : BlockFluids.of(level, position, block);
            return before == null ? null
                    : new HandPour(level, position, block, InventoryItemIdentity.of(held), usedHeld, before);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return null; // a mod's own code failed: the click is watched as it was without this reading
        }
    }

    /** What the block gained of each fluid since the click began, below zero for what it lost; empty when unread. */
    private Map<BlockFluids.Kind, Long> gained() {
        try {
            var now = BlockFluids.of(level, position, block);
            return now == null ? Map.of() : difference(before, now);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return Map.of();
        }
    }

    boolean moved() {
        return !gained().isEmpty();
    }

    /**
     * The used container's put and the returned one's take, or null when they do not explain the block's fluid exactly.
     * In creative some mods leave the used container in the hand and still give the other one: then only that take.
     */
    List<Transfer> transfers(Map<InventoryItemIdentity, Long> playerBefore, Map<InventoryItemIdentity, Long> playerAfter,
                             boolean creative) {
        Map<InventoryItemIdentity, Long> changed = difference(playerBefore, playerAfter);
        Long gone = changed.remove(used);
        if (gone == null ? !creative : gone != -1L) return null;
        if (changed.size() != 1) return null;
        var back = changed.entrySet().iterator().next();
        if (back.getValue() != 1L) return null;
        Map<BlockFluids.Kind, Long> backHeld;
        try {
            backHeld = BlockFluids.in(back.getKey().stackWithCount(1));
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
        if (backHeld == null) return null;
        var gained = gained();
        if (gained.isEmpty() || !gained.equals(difference(backHeld, usedHeld))) return null;
        var take = new Transfer(TransactionDirection.WITHDRAWAL, back.getKey(), 1L);
        return gone == null ? List.of(take) : List.of(new Transfer(TransactionDirection.DEPOSIT, used, 1L), take);
    }

    private static <T> Map<T, Long> difference(Map<T, Long> before, Map<T, Long> after) {
        Map<T, Long> changed = new HashMap<>(after);
        before.forEach((kind, amount) -> changed.merge(kind, -amount, Long::sum));
        changed.values().removeIf(amount -> amount == 0L);
        return changed;
    }
}
