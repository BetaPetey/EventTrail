package io.github.betapetey.eventtrail.inventory.adapters;

import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;

/** Exact player-bound ownership for the vanilla Ender Chest menu. */
public final class VanillaEnderChestMenuAdapter implements MenuTransactionAdapter {
    @Override
    public String adapterId() {
        return "minecraft-1.21.1-ender-chest";
    }

    @Override
    public boolean exact() {
        return true;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null || context.player() == null) {
            return AdapterMatch.NO_MATCH;
        }
        ServerPlayer player = context.player();
        PlayerEnderChestContainer store = player.getEnderChestInventory();
        Inventory viewer = player.getInventory();
        return viewer != null && hasActiveChest(store) && ownsWholePlayerBoundMenu(context.menu(), store, viewer)
                ? AdapterMatch.SUPPORTED
                : AdapterMatch.NO_MATCH;
    }

    @Override
    public ObservationStrategy observationStrategy() {
        return ObservationStrategy.ACTION_SCOPED_PHYSICAL;
    }

    @Override
    public InventorySlotRole classifySlot(
            MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (context == null || context.player() == null || slot == null) {
            return InventorySlotRole.UNKNOWN;
        }
        if (slot.container == context.player().getInventory()) return InventorySlotRole.PLAYER;
        return slot.container == context.player().getEnderChestInventory()
                ? InventorySlotRole.STORAGE
                : InventorySlotRole.UNKNOWN;
    }

    /**
     * GF-PLAYERBOUND: one whole view of this store plus the viewer's own slots.
     * Multi-tab menus, partial views and duplicate store cells do not prove ownership.
     * A null viewer proves nothing.
     */
    static boolean ownsWholePlayerBoundMenu(AbstractContainerMenu menu, Container store, Inventory viewer) {
        if (menu == null || store == null || viewer == null) return false;
        int size = store.getContainerSize();
        if (size <= 0 || size > MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS) return false;

        boolean[] seen = new boolean[size];
        int cells = 0;
        for (Slot slot : menu.slots) {
            if (slot == null) return false;
            if (slot.container == store) {
                int cell = slot.getContainerSlot();
                if (cell < 0 || cell >= size || seen[cell]) return false;
                seen[cell] = true;
                cells++;
            } else if (slot.container != viewer) {
                return false;
            }
        }
        return cells == size;
    }

    static boolean hasActiveChest(PlayerEnderChestContainer store) {
        return store != null && !store.isActiveChest(null);
    }

    public static boolean isActiveChestAt(ServerPlayer player, Level level, BlockPos pos) {
        if (player == null || level == null || pos == null) return false;
        try {
            if (!level.hasChunkAt(pos) || !(level.getBlockEntity(pos) instanceof EnderChestBlockEntity chest)) {
                return false;
            }
            PlayerEnderChestContainer store = player.getEnderChestInventory();
            return store != null && store.isActiveChest(chest);
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }
}
