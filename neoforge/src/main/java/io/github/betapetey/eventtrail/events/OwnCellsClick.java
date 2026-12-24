package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.UnverifiedMoves;
import io.github.betapetey.eventtrail.inventory.action.AuthoritativeTransactionCollector.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter.OwnCells;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One action in a screen that keeps real cells beside its item list, as a storage terminal keeps its crafting cells. The
 * cells and everything the player holds are read before the action. A row is written only for what the player's own items
 * gained or lost. Items that go from the cells into the storage behind them, or back, write no row: nothing reaches or
 * leaves the player, and the put or take at the cells has its own row.
 */
final class OwnCellsClick {
    private final OwnCells cells;
    private final List<ItemStack> stored = new ArrayList<>();
    /** The carried item that the cells are part of, as it was; null for a block's cells. */
    private final ItemStack keeper;
    private final List<ItemStack> bag = new ArrayList<>();
    private final ItemStack cursor;
    /** What the crafting result showed when a click took from its slot, else empty. */
    private final ItemStack result;
    /** Null for the screen's own button, where the storage may fill or empty the cells without a report. */
    private final ClickType click;
    private final int slotIndex;
    /** Set while a key is pressed over one of the cells that holds the same item as the key's own cell. */
    private KeySwap swap;
    /** Items whose settled count can include what a script gave or took in the same action. */
    private final Set<InventoryItemIdentity> unsure = new HashSet<>();
    private final boolean inCommand = CommandPresence.inCommand();

    OwnCellsClick(ServerPlayer player, AbstractContainerMenu menu, OwnCells cells, ItemStack result, int slotIndex,
                  ClickType click) {
        this.cells = cells;
        this.slotIndex = slotIndex;
        cells.cells().forEach(cell -> stored.add(cell.read().copy()));
        keeper = cells.keeper() == null ? null : cells.keeper().copy();
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            // Kept as itself, the item that carries the cells is no change of the bag when only its own data changes.
            bag.add(!stack.isEmpty() && stack == cells.keeper() ? stack : stack.copy());
        }
        cursor = menu.getCarried().copy();
        this.result = result.copy();
        this.click = click;
    }

    /** Tells which hotbar cell, or the off hand, a key press trades with. */
    void pressed(ServerPlayer player, AbstractContainerMenu menu, int key) {
        if (click != ClickType.SWAP) return;
        KeySwap press = KeySwap.of(player, menu, slotIndex, key);
        if (press != null && cells.cells().stream().anyMatch(cell -> press.isOver(cell.read()))) swap = press;
    }

    /**
     * The rows of this action: {@code reported} itself when it touched no cell of its own, else the player's own gains
     * and losses. Empty when those are not proven to come from the cells or from what the storage reported.
     */
    Optional<List<Transfer>> settle(ServerPlayer player, AbstractContainerMenu menu, List<Transfer> reported,
                                    List<ItemStack> tossed, Optional<OwnCells> now, boolean commandRan) {
        Map<InventoryItemIdentity, Long> inCells = new LinkedHashMap<>();
        boolean touched = false;
        for (int cell = 0; cell < stored.size(); cell++) {
            ItemStack there = cells.cells().get(cell).read();
            touched |= !ItemStack.matches(stored.get(cell), there);
            add(inCells, stored.get(cell), -1);
            add(inCells, there, 1);
        }
        inCells.values().removeIf(count -> count == 0L);
        if (swap == null && !touched && result.isEmpty()) return Optional.of(reported);
        Map<InventoryItemIdentity, Long> held = heldChange(player, menu, tossed);
        if (reported.isEmpty() && !commandRan && !inCommand && now.filter(cells::sameAs).isPresent()
                && traded(inCells, held)) {
            return Optional.of(List.of(new Transfer(TransactionDirection.DEPOSIT, swap.item(), swap.put()),
                    take(swap.item(), swap.took())));
        }
        if (!touched && (held.isEmpty() || result.isEmpty())) return Optional.of(reported);

        if (commandRan || inCommand || now.filter(cells::sameAs).isEmpty()) return Optional.empty();
        // Carried cells live in their item's own data. If that did not change, the screen writes to an item that is gone.
        if (keeper != null && touched
                && (keeper.isEmpty() || ItemStack.isSameItemSameComponents(keeper, cells.keeper()))) {
            return Optional.empty();
        }
        return result.isEmpty() ? moved(reported, inCells, held) : crafted(reported, inCells, held);
    }

    /** The provider of a row: the screen's own, or the "not verified" one when the count is not certain. */
    static String provider(OwnCellsClick action, Transfer row, String adapterId) {
        return action != null && action.unsure.contains(row.item()) ? UnverifiedMoves.PROVIDER_ID : adapterId;
    }

    /**
     * Whether a key's stack and the pressed cell's stack of the same item changed places, and nothing else moved. The cells
     * and the player's items then show only the difference, or no change for stacks of one size.
     */
    private boolean traded(Map<InventoryItemIdentity, Long> inCells, Map<InventoryItemIdentity, Long> held) {
        if (swap == null || !swap.traded()) return false;
        long more = swap.put() - swap.took();
        // Carried cells: their item must still be there, and must have changed with them.
        if (keeper != null && (cells.keeper().isEmpty()
                || more != 0L && ItemStack.isSameItemSameComponents(keeper, cells.keeper()))) return false;
        return inCells.equals(more == 0L ? Map.of() : Map.of(swap.item(), more))
                && held.equals(more == 0L ? Map.of() : Map.of(swap.item(), -more));
    }

    private Optional<List<Transfer>> moved(List<Transfer> reported, Map<InventoryItemIdentity, Long> inCells,
                                           Map<InventoryItemIdentity, Long> held) {
        Map<InventoryItemIdentity, Long> unexplained = new LinkedHashMap<>(held);
        inCells.forEach((item, count) -> unexplained.merge(item, count, Long::sum));
        for (Transfer transfer : reported) {
            boolean stowed = transfer.direction() == TransactionDirection.DEPOSIT;
            unexplained.merge(transfer.item(), stowed ? transfer.quantity() : -transfer.quantity(), Long::sum);
        }
        for (var item : unexplained.entrySet()) {
            if (item.getValue() == 0L) continue;
            if (!storageMadeUp(held.getOrDefault(item.getKey(), 0L), inCells.getOrDefault(item.getKey(), 0L))) {
                return Optional.empty();
            }
            unsure.add(item.getKey());
        }
        // What such a storage gives and a script takes can cancel out unseen, so no count of its buttons is certain.
        if (click == null && cells.silent()) unsure.addAll(held.keySet());
        List<Transfer> rows = new ArrayList<>();
        held.forEach((item, count) -> { if (count > 0L) rows.add(take(item, count)); });
        held.forEach((item, count) -> {
            if (count < 0L) rows.add(new Transfer(TransactionDirection.DEPOSIT, item, -count));
        });
        return Optional.of(rows);
    }

    /** Whether the cells took or gave at least what the player lost or gained; the storage did the rest by itself. */
    private boolean storageMadeUp(long held, long inCells) {
        if (click != null) return false;
        return held == 0L || (held < 0L ? inCells >= -held : inCells <= -held);
    }

    /** A take of the shown result is one take of what reached the player; what it used up, and what is left of that, is none. */
    private Optional<List<Transfer>> crafted(List<Transfer> reported, Map<InventoryItemIdentity, Long> inCells,
                                             Map<InventoryItemIdentity, Long> held) {
        InventoryItemIdentity made = InventoryItemIdentity.of(result);
        if (!reported.isEmpty()) return Optional.empty();
        for (var change : held.entrySet()) {
            InventoryItemIdentity item = change.getKey();
            if (item.equals(made)) continue;
            if (change.getValue() < 0L || item.registryId().equals(made.registryId())
                    || inCells.entrySet().stream().anyMatch(cell -> cell.getValue() < 0L
                            && cell.getKey().registryId().equals(item.registryId()))) return Optional.empty();
        }
        long taken = held.getOrDefault(made, 0L);
        if (taken < 0L || click != ClickType.QUICK_MOVE && taken > result.getCount()) return Optional.empty();
        // One craft gives exactly the shown count. A craft that repeats, or another count, can hold a script's gift or fee.
        if (click == ClickType.QUICK_MOVE || taken != result.getCount()) unsure.add(made);
        return Optional.of(taken == 0L ? List.of() : List.of(take(made, taken)));
    }

    private Map<InventoryItemIdentity, Long> heldChange(ServerPlayer player, AbstractContainerMenu menu,
                                                        List<ItemStack> tossed) {
        Map<InventoryItemIdentity, Long> held = new LinkedHashMap<>();
        for (int slot = 0; slot < bag.size(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            add(held, bag.get(slot), -1);
            add(held, stack, 1);
        }
        add(held, cursor, -1);
        add(held, menu.getCarried(), 1);
        tossed.forEach(stack -> add(held, stack, 1));
        held.values().removeIf(count -> count == 0L);
        return held;
    }

    private static Transfer take(InventoryItemIdentity item, long count) {
        return new Transfer(TransactionDirection.WITHDRAWAL, item, count);
    }

    private static void add(Map<InventoryItemIdentity, Long> counts, ItemStack stack, int sign) {
        if (!stack.isEmpty()) counts.merge(InventoryItemIdentity.of(stack), (long) sign * stack.getCount(), Long::sum);
    }
}
