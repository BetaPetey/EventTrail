package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;

/** Tells a player's own slots on a screen from those of a block. */
public final class PlayerOwnedSlots {
    private PlayerOwnedSlots() {}

    /**
     * Whether this slot shows a player's inventory. Whose it is doesn't matter: another player's isn't a block either,
     * and nothing that moves there may be logged at one.
     *
     * @param openingInventory the inventory of the player who opened the screen
     */
    public static boolean contains(Slot slot, Container openingInventory) {
        Container shown = slot.container;
        if (shown == null) return false;
        return shown == openingInventory || shown instanceof Inventory
                || OpeningPlayerSlots.isOpeningPlayerSlot(slot, openingInventory);
    }
}
