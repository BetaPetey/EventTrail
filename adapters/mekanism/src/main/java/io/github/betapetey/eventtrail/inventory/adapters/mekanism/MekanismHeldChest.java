package io.github.betapetey.eventtrail.inventory.adapters.mekanism;

import mekanism.api.inventory.IInventorySlot;
import mekanism.common.inventory.container.item.PersonalStorageItemContainer;
import mekanism.common.inventory.container.slot.InventoryContainerSlot;
import mekanism.common.lib.inventory.personalstorage.PersonalStorageManager;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.Arrays;
import java.util.List;

/**
 * The screen of a Mekanism Personal Chest or Personal Barrel that a player opened from the hand. Mekanism keeps the items
 * in the world's saved data, under the owner and an id on the item, and the screen shows those very cells.
 */
public final class MekanismHeldChest {
    /** Matched by name first, so that a Mekanism build without this screen only leaves this screen unlogged. */
    public static final String MENU = "mekanism.common.inventory.container.item.PersonalStorageItemContainer";
    public static final int PLAYER_SLOT = -1;

    private MekanismHeldChest() { }

    /**
     * The opened item, its store, the store's cells, and for each slot of the screen the number of its cell or
     * {@link #PLAYER_SLOT}.
     */
    public record Store(ItemStack item, boolean offhand, Object inventory, List<IInventorySlot> cells, int[] cellsBySlot) {
        public ItemStack stack(int cell) { return cells.get(cell).getStack(); }
    }

    /** Null unless the item now in the opening hand owns exactly the cells that {@code menu} shows, one slot for each. */
    public static Store read(Player player, AbstractContainerMenu menu) {
        if (player == null || !(menu instanceof PersonalStorageItemContainer screen)) return null;
        ItemStack item = player.getItemInHand(screen.getHand());
        // The screen asked for this item's store when it was made, so this finds that store and never makes one.
        var store = PersonalStorageManager.getInventoryIfPresent(item).orElse(null);
        if (store == null) return null;
        List<IInventorySlot> cells = store.getInventorySlots(null);
        int[] cellsBySlot = new int[menu.slots.size()];
        Arrays.fill(cellsBySlot, PLAYER_SLOT);
        boolean[] shown = new boolean[cells.size()];
        int count = 0;
        for (int index = 0; index < cellsBySlot.length; index++) {
            Slot slot = menu.slots.get(index);
            if (slot.container == player.getInventory()) continue;
            if (!(slot instanceof InventoryContainerSlot cellSlot)) return null;
            int cell = indexOf(cells, cellSlot.getInventorySlot());
            if (cell < 0 || shown[cell]) return null;
            shown[cell] = true;
            cellsBySlot[index] = cell;
            count++;
        }
        return count == shown.length
                ? new Store(item, screen.getHand() == InteractionHand.OFF_HAND, store, cells, cellsBySlot) : null;
    }

    private static int indexOf(List<IInventorySlot> cells, IInventorySlot cell) {
        for (int index = 0; index < cells.size(); index++) {
            if (cells.get(index) == cell) return index;
        }
        return -1;
    }
}
