package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.CursorEscrow;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryRoleResolver.RoleTransfer;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.RefinedStorageAutocrafterManager;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView.CapturedSlot;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Names the Autocrafter of every pattern moved at an Autocrafter Manager. The screen is one session at the manager,
 * but each cell belongs to an Autocrafter, so a pattern moved from one to another is a take and a put.
 *
 * <p>The tracker has already proved the click. This only divides its totals over the cells that changed, and
 * remembers which Autocrafters the patterns on the cursor came from until they are put down.</p>
 */
final class AutocrafterPatternMoves {
    record Move(TransactionDirection direction, InventoryItemIdentity item, long quantity, ContainerTarget block) {}

    /** The rows of one click, and whether some patterns left or entered an Autocrafter that is gone or unloaded. */
    record Settled(List<Move> moves, boolean unnamed) {}

    /** {@code block} is null when the Autocrafter was gone or unloaded, so that no row can name it. */
    private record Held(ContainerTarget block, long quantity) {}

    private final List<BlockEntity> cellOwners;
    private final Function<BlockEntity, Optional<ContainerTarget>> locate;
    private Map<InventoryItemIdentity, List<Held>> cursor = Map.of();

    /** {@code cellOwners} holds the Autocrafter of each captured cell, in capture order. */
    AutocrafterPatternMoves(List<BlockEntity> cellOwners) {
        this(cellOwners, RefinedStorageAutocrafterManager::locate);
    }

    AutocrafterPatternMoves(List<BlockEntity> cellOwners,
            Function<BlockEntity, Optional<ContainerTarget>> locate) {
        this.cellOwners = List.copyOf(cellOwners);
        this.locate = locate;
    }

    /**
     * The moves of one proved click. Every changed cell counts towards the balance, also one whose Autocrafter is gone
     * or unloaded; only that part gets no row. Empty when the cells do not account for the click's totals, or when no
     * live Autocrafter has a part in it; then nothing is remembered and the caller records a gap. A pattern of a lost
     * Autocrafter that only stays on the cursor has no part in the click.
     */
    Optional<Settled> settle(List<CapturedSlot> before, List<CapturedSlot> after, List<RoleTransfer> transfers,
            Optional<CursorEscrow> heldBefore, Optional<CursorEscrow> heldAfter) {
        if (before.size() != cellOwners.size() || after.size() != cellOwners.size()) return Optional.empty();
        if (heldBefore.isEmpty()) cursor = Map.of();
        var changes = new LinkedHashMap<InventoryItemIdentity, Map<BlockEntity, Long>>();
        for (int cell = 0; cell < cellOwners.size(); cell++) {
            count(changes, before.get(cell), cellOwners.get(cell), -1L);
            count(changes, after.get(cell), cellOwners.get(cell), 1L);
        }
        var items = new LinkedHashSet<>(changes.keySet());
        items.addAll(cursor.keySet());
        transfers.forEach(transfer -> items.add(transfer.item()));

        var moves = new ArrayList<Move>();
        boolean unnamed = false;
        boolean tookLost = false;
        var nextCursor = new HashMap<InventoryItemIdentity, List<Held>>();
        for (var item : items) {
            var pool = new ArrayList<>(cursor.getOrDefault(item, List.of()));
            var gains = new ArrayList<Held>();
            for (var change : changes.getOrDefault(item, Map.of()).entrySet()) {
                long delta = change.getValue();
                if (delta == 0L) continue;
                var part = new Held(locate.apply(change.getKey()).orElse(null), Math.abs(delta));
                (delta < 0L ? pool : gains).add(part);
                tookLost |= delta < 0L && part.block() == null;
            }
            long taken = total(transfers, item, TransactionDirection.WITHDRAWAL);
            long put = total(transfers, item, TransactionDirection.DEPOSIT);
            long kept = heldAfter.filter(held -> held.item().equals(item)).map(CursorEscrow::quantity).orElse(0L);
            // Patterns that left one cell and lie in another again, without becoming the player's.
            long returned = sum(gains) - put;
            if (returned < 0L || sum(pool) != taken + kept + returned) return Optional.empty();

            // The oldest patterns leave the cursor first, whichever Autocrafter takes them.
            var leaving = draw(pool, returned + taken);
            for (int i = 0; i < gains.size(); i++) {
                for (int j = 0; j < leaving.size() && returned > 0L; j++) {
                    var gain = gains.get(i);
                    var left = leaving.get(j);
                    if (gain.block() == null || !gain.block().equals(left.block())) continue;
                    // Back in the Autocrafter they came from: nothing moved.
                    long same = Math.min(returned, Math.min(gain.quantity(), left.quantity()));
                    gains.set(i, new Held(gain.block(), gain.quantity() - same));
                    leaving.set(j, new Held(left.block(), left.quantity() - same));
                    returned -= same;
                }
            }
            unnamed |= addMoves(moves, TransactionDirection.WITHDRAWAL, item, leaving);
            unnamed |= addMoves(moves, TransactionDirection.DEPOSIT, item, gains);
            if (!pool.isEmpty()) nextCursor.put(item, pool);
        }
        var held = nextCursor.values().stream().flatMap(List::stream).toList();
        if (moves.isEmpty() && (unnamed || tookLost)
                && held.stream().allMatch(part -> part.block() == null)) return Optional.empty();
        cursor = nextCursor;
        return Optional.of(new Settled(List.copyOf(moves), unnamed));
    }

    /**
     * The same click when a key's patterns and this cell's equal ones changed places: a put and a take in full at the
     * cell's Autocrafter, instead of their difference.
     */
    Settled traded(Settled settled, int cell, KeySwap swap) {
        var block = locate.apply(cellOwners.get(cell)).orElse(null);
        if (block == null) return new Settled(settled.moves(), true);
        var moves = new ArrayList<>(settled.moves());
        moves.removeIf(move -> move.item().equals(swap.item()));
        moves.add(new Move(TransactionDirection.DEPOSIT, swap.item(), swap.put(), block));
        moves.add(new Move(TransactionDirection.WITHDRAWAL, swap.item(), swap.took(), block));
        return new Settled(List.copyOf(moves), settled.unnamed());
    }

    /**
     * The takes of the patterns still on the cursor when they become the player's without another cell click. Empty
     * when they do not account for {@code quantity} or none of them came from an Autocrafter that can be named.
     */
    Optional<Settled> release(InventoryItemIdentity item, long quantity) {
        var pool = new ArrayList<>(cursor.getOrDefault(item, List.of()));
        cursor = Map.of();
        if (sum(pool) != quantity) return Optional.empty();
        var moves = new ArrayList<Move>();
        boolean unnamed = addMoves(moves, TransactionDirection.WITHDRAWAL, item, draw(pool, quantity));
        return moves.isEmpty() ? Optional.empty() : Optional.of(new Settled(List.copyOf(moves), unnamed));
    }

    /**
     * The takes of held patterns that a click put into a box in the player's inventory, the oldest first. The other
     * held patterns stay remembered. Empty when fewer are held.
     */
    Optional<Settled> stash(InventoryItemIdentity item, long quantity) {
        var pool = new ArrayList<>(cursor.getOrDefault(item, List.of()));
        if (sum(pool) < quantity) return Optional.empty();
        var moves = new ArrayList<Move>();
        boolean unnamed = addMoves(moves, TransactionDirection.WITHDRAWAL, item, draw(pool, quantity));
        cursor = pool.isEmpty() ? Map.of() : Map.of(item, pool);
        return Optional.of(new Settled(List.copyOf(moves), unnamed));
    }

    /** One move for each part that has a block; true when a part has none. */
    private static boolean addMoves(List<Move> moves, TransactionDirection way, InventoryItemIdentity item,
            List<Held> parts) {
        boolean unnamed = false;
        for (var part : parts) {
            if (part.quantity() == 0L) continue;
            if (part.block() == null) unnamed = true;
            else moves.add(new Move(way, item, part.quantity(), part.block()));
        }
        return unnamed;
    }

    private static void count(Map<InventoryItemIdentity, Map<BlockEntity, Long>> changes, CapturedSlot cell,
            BlockEntity owner, long sign) {
        cell.item().ifPresent(item -> changes.computeIfAbsent(item, ignored -> new LinkedHashMap<>())
                .merge(owner, sign * cell.count(), Long::sum));
    }

    private static long total(List<RoleTransfer> transfers, InventoryItemIdentity item, TransactionDirection way) {
        return transfers.stream().filter(transfer -> transfer.direction() == way && transfer.item().equals(item))
                .mapToLong(RoleTransfer::quantity).sum();
    }

    private static long sum(List<Held> held) {
        return held.stream().mapToLong(Held::quantity).sum();
    }

    /** Removes {@code quantity} from the pool, oldest first, as one entry per block. */
    private static List<Held> draw(List<Held> pool, long quantity) {
        var drawn = new LinkedHashMap<ContainerTarget, Long>();
        while (quantity > 0L) {
            var oldest = pool.getFirst();
            long part = Math.min(quantity, oldest.quantity());
            drawn.merge(oldest.block(), part, Long::sum);
            quantity -= part;
            if (part == oldest.quantity()) pool.removeFirst();
            else pool.set(0, new Held(oldest.block(), oldest.quantity() - part));
        }
        var parts = new ArrayList<Held>();
        drawn.forEach((block, count) -> parts.add(new Held(block, count)));
        return parts;
    }
}
