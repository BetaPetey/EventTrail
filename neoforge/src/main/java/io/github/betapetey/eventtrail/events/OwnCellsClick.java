package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.action.AuthoritativeTransactionCollector.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter.OwnCells;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
    private final boolean inCommand = CommandPresence.inCommand();

    OwnCellsClick(ServerPlayer player, AbstractContainerMenu menu, OwnCells cells, ItemStack result, ClickType click) {
        this.cells = cells;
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

    /**
     * The rows of this action: {@code reported} itself when it touched no cell of its own, else the player's own gains
     * and losses. Empty when those are not proven to come from the cells or from what the storage reported.
     */
    Optional<List<Transfer>> settle(ServerPlayer player, AbstractContainerMenu menu, List<Transfer> reported,
                                    List<ItemStack> tossed, Optional<OwnCells> now, boolean commandRan) {
        Map<InventoryItemIdentity, Long> inCells = new LinkedHashMap<>();
        for (int cell = 0; cell < stored.size(); cell++) {
            add(inCells, stored.get(cell), -1);
            add(inCells, cells.cells().get(cell).read(), 1);
        }
        inCells.values().removeIf(count -> count == 0L);
        if (inCells.isEmpty() && result.isEmpty()) return Optional.of(reported);
        Map<InventoryItemIdentity, Long> held = heldChange(player, menu, tossed);
        if (inCells.isEmpty() && held.isEmpty()) return Optional.of(reported);

        if (commandRan || inCommand || now.filter(cells::sameAs).isEmpty()) return Optional.empty();
        // Carried cells live in their item's own data. If that did not change, the screen writes to an item that is gone.
        if (keeper != null && !inCells.isEmpty()
                && (keeper.isEmpty() || ItemStack.isSameItemSameComponents(keeper, cells.keeper()))) {
            return Optional.empty();
        }
        return result.isEmpty() ? moved(reported, inCells, held) : crafted(reported, inCells, held);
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
            if (item.getValue() != 0L && !storageMadeUp(held.getOrDefault(item.getKey(), 0L),
                    inCells.getOrDefault(item.getKey(), 0L))) return Optional.empty();
        }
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
