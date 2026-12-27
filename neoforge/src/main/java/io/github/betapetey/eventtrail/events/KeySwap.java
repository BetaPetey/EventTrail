package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * A number key or the off-hand key pressed over a cell that holds the same item as the key's own cell. The game lets the
 * two stacks change places. What the store and the player hold in total then shows only the difference, or nothing at
 * all for stacks of one size, so the two cells themselves are read before and after the click.
 */
final class KeySwap {
    private final Inventory inventory;
    private final int key;
    private final Slot slot;
    /** The stacks themselves, not copies: a trade puts other ones in their place, and a refused click leaves them. */
    private final ItemStack own;
    private final ItemStack stored;
    private final ItemStack ownBefore;
    private final ItemStack storedBefore;
    private final int put;

    private KeySwap(Inventory inventory, int key, Slot slot, ItemStack own, ItemStack stored) {
        this.inventory = inventory;
        this.key = key;
        this.slot = slot;
        this.own = own;
        // A cell that hands out a new copy at each look can't show that its stack was replaced.
        this.stored = slot.getItem() == stored ? stored : null;
        ownBefore = own.copy();
        storedBefore = stored.copy();
        // A cell with a lower limit takes only that many, and the rest stays under the key.
        put = Math.min(own.getCount(), slot.getMaxStackSize(own));
    }

    /** Null unless the key and the cell hold the same item. The caller knows that the cell is a real one of the store. */
    static KeySwap of(Player player, AbstractContainerMenu menu, int slotIndex, int key) {
        try {
            Slot slot = menu.getSlot(slotIndex);
            ItemStack own = player.getInventory().getItem(key);
            ItemStack stored = slot.getItem();
            return own.isEmpty() || !ItemStack.isSameItemSameComponents(own, stored) ? null
                    : new KeySwap(player.getInventory(), key, slot, own, stored);
        } catch (RuntimeException | LinkageError unreadable) {
            return null; // a cell or key that doesn't exist, or a mod's failure: the totals decide, as for any other click
        }
    }

    /**
     * Whether the stacks changed places: the cell now holds what the key gave, and the key's cell holds the other stack.
     * Where the cell took only a part, the game stows the old stack anywhere in the inventory; the caller compares totals.
     */
    boolean traded() {
        ItemStack now = slot.getItem();
        if (put <= 0 || !ItemStack.matches(ownBefore.copyWithCount(put), now)) return false;
        if (put < ownBefore.getCount()) return stored != null && now != stored;
        ItemStack held = inventory.getItem(key);
        return held != own && ItemStack.matches(storedBefore, held);
    }

    /** Whether this is the very stack that lay in the pressed cell. */
    boolean isOver(ItemStack stack) {
        return stored != null && stored == stack;
    }

    Slot slot() { return slot; }

    InventoryItemIdentity item() { return InventoryItemIdentity.of(storedBefore); }

    int put() { return put; }

    int took() { return storedBefore.getCount(); }
}
