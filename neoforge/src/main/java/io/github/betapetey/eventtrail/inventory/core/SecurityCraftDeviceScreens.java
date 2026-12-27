package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * SecurityCraft's screens of the Projector, the Block Change Detector and the Block Pocket Manager. The first two keep
 * one real block in a field and answer for it at the mod's own slot number, through a wrapper that is made for each
 * screen. The manager keeps its building blocks in a list, and each screen makes a new store over that list.
 */
public final class SecurityCraftDeviceScreens {
    private static final String MOD = "net.geforcemods.securitycraft.";
    private static final String SCREEN = MOD + "inventory.";
    private static final Set<String> MENUS = Set.of(SCREEN + "ProjectorMenu", SCREEN + "BlockChangeDetectorMenu",
            SCREEN + "BlockPocketManagerMenu");
    private static final String WRAPPER = SCREEN + "BlockEntityInventoryWrapper";
    private static final String POCKET_MANAGER = MOD + "blockentities.BlockPocketManagerBlockEntity";
    private static final String POCKET_STORE = POCKET_MANAGER + "$ValidityCheckItemStackHandler";
    /** Where the mod's one-block devices answer for their block. */
    private static final int BLOCK_SLOT = 36;

    private SecurityCraftDeviceScreens() {}

    public static boolean isMenu(AbstractContainerMenu menu) {
        return menu != null && MENUS.contains(menu.getClass().getName());
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory playerInventory, BlockEntity owner) throws ReflectiveOperationException {
        boolean pocket = owner.getClass().getName().equals(POCKET_MANAGER);
        var leaf = pocket ? pocketLeaf(owner) : new OwnedBackingProof.Leaf(owner, OwnedBackingProof.Kind.CONTAINER, 1,
                owner, owner, cell -> ((Container) owner).getItem(BLOCK_SLOT));
        String deviceSlot = menu.getClass().getName() + "$1";
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var cells = new ArrayList<OwnedBackingProof.Cell>(leaf.size());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot.container == playerInventory) {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            int cell = cells.size();
            if (!slot.getClass().getName().equals(deviceSlot)
                    || slot.getSlotIndex() != (pocket ? cell : BLOCK_SLOT)
                    || !(pocket ? showsList(slot, leaf.identity()) : showsDevice(slot, owner))) return Optional.empty();
            cells.add(new OwnedBackingProof.Cell(leaf, cell));
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
        }
        // A player who may look but not store is shown no slot of the device.
        if (cells.size() != leaf.size()) return Optional.empty();
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read);
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(
                new MenuPhysicalBacking.Description(owner, List.of(backing), declared, true), cells));
    }

    private static OwnedBackingProof.Leaf pocketLeaf(BlockEntity owner) throws ReflectiveOperationException {
        var list = (NonNullList<?>) OwnedBackingProof.readMachineMenuField(owner.getClass(), "storage", owner);
        return new OwnedBackingProof.Leaf(list, OwnedBackingProof.Kind.HANDLER, list.size(), owner, list,
                cell -> (ItemStack) list.get(cell));
    }

    private static boolean showsList(Slot slot, Object list) throws ReflectiveOperationException {
        var store = ((SlotItemHandler) slot).getItemHandler();
        return store.getClass().getName().equals(POCKET_STORE)
                && OwnedBackingProof.readMachineMenuField(ItemStackHandler.class, "stacks", store) == list;
    }

    private static boolean showsDevice(Slot slot, BlockEntity owner) throws ReflectiveOperationException {
        return slot.container.getClass().getName().equals(WRAPPER)
                && OwnedBackingProof.readMachineMenuField(slot.container.getClass(), "wrapped", slot.container) == owner;
    }
}
