package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.github.betapetey.eventtrail.inventory.core.InventorySlotRole.*;
import static io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof.readMachineMenuField;

/** Exact constructor and cell layout of the five Draconic Evolution 3.1.4.633 machine menus. */
public final class DraconicOwnedMachines {
    private static final String DRACONIC = "com.brandon3055.draconicevolution.";
    private static final String MENU = DRACONIC + "inventory.";
    private static final String TILE = DRACONIC + "blocks.tileentity.";
    private static final String MODULAR = "codechicken.lib.inventory.container.modular.";
    private static final String MODULAR_SLOT = MODULAR + "ModularSlot";
    private static final int MAIN_AND_BAR = 36;
    private static final ClassValue<Boolean> NATIVE_SLOT_READS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (type.getSuperclass() != SlotItemHandler.class) return false;
            for (Method method : type.getDeclaredMethods()) {
                switch (method.getName()) {
                    case "getItem", "getItemHandler", "getSlotIndex" -> { return false; }
                    default -> {}
                }
            }
            return true;
        }
    };

    private record Store(String field, List<InventorySlotRole> roles) {}

    private record Layout(String tile, int playerSlots, List<Store> stores) {
        Layout(String tile, int playerSlots, InventorySlotRole... roles) {
            this(TILE + tile, playerSlots, List.of(new Store("itemHandler", List.of(roles))));
        }

        int slots() {
            return playerSlots + stores.stream().mapToInt(store -> store.roles().size()).sum();
        }
    }

    private static final Map<String, Layout> LAYOUTS = Map.of(
            MENU + "GrinderMenu", new Layout("TileGrinder", 36, REAL_TOOL, MACHINE_INPUT),
            MENU + "DisenchanterMenu", new Layout("TileDisenchanter", 40,
                    MACHINE_INPUT, MACHINE_INPUT, MACHINE_OUTPUT),
            MENU + "GeneratorMenu", new Layout("TileGenerator", 36,
                    MACHINE_FUEL, MACHINE_FUEL, MACHINE_FUEL, REAL_TOOL),
            MENU + "TransfuserMenu", new Layout(TILE + "TileEnergyTransfuser", 41, List.of(
                    new Store("itemNorth", List.of(REAL_TOOL)), new Store("itemEast", List.of(REAL_TOOL)),
                    new Store("itemSouth", List.of(REAL_TOOL)), new Store("itemWest", List.of(REAL_TOOL)))),
            MENU + "FusionCraftingCoreMenu", new Layout("TileFusionCraftingCore", 41,
                    MACHINE_CATALYST, MACHINE_OUTPUT));

    private DraconicOwnedMachines() {}

    public static boolean isListedMenu(AbstractContainerMenu menu) {
        return layout(menu) != null;
    }

    private static Layout layout(AbstractContainerMenu menu) {
        return menu == null ? null : LAYOUTS.get(menu.getClass().getName());
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory inventory, BlockEntity owner) throws ReflectiveOperationException {
        Layout layout = layout(menu);
        if (layout == null || !owner.getClass().getName().equals(layout.tile())
                || menu.slots.size() != layout.slots() || !boundTo(menu, inventory, owner)) {
            return Optional.empty();
        }
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(layout.slots());
        for (int index = 0; index < layout.playerSlots(); index++) {
            Slot slot = menu.slots.get(index);
            if (!isOpeningPlayerSlot(layout, slot, inventory, index)) return Optional.empty();
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, PLAYER, Optional.empty()));
        }
        var backings = new ArrayList<MenuPhysicalBacking.Backing>(layout.stores().size());
        var cells = new ArrayList<OwnedBackingProof.Cell>();
        var storeIdentities = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        var listIdentities = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        int index = layout.playerSlots();
        for (Store store : layout.stores()) {
            Object handler = readMachineMenuField(owner.getClass(), store.field(), owner);
            var leaf = OwnedBackingProof.draconicMachineLeaf(owner, handler, store.roles().size());
            if (leaf == null || !storeIdentities.add(leaf.identity()) || !listIdentities.add(leaf.contentsIdentity())) {
                return Optional.empty();
            }
            backings.add(new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read));
            for (int cell = 0; cell < leaf.size(); cell++, index++) {
                Slot slot = menu.slots.get(index);
                if (!isModularSlot(slot, index) || slot.getSlotIndex() != cell
                        || ((SlotItemHandler) slot).getItemHandler() != handler) return Optional.empty();
                int nativeCell = cell;
                cells.add(new OwnedBackingProof.Cell(leaf, nativeCell));
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, store.roles().get(cell), Optional.of(
                        new MenuSlotAccess(leaf.identity(), nativeCell, () -> leaf.read(nativeCell)))));
            }
        }
        var description = new MenuPhysicalBacking.Description(owner, backings, declared, true);
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(description, cells));
    }

    private static boolean boundTo(AbstractContainerMenu menu, Inventory inventory, BlockEntity owner)
            throws ReflectiveOperationException {
        Class<?> tileMenu = menu.getClass().getSuperclass();
        Class<?> core = tileMenu.getSuperclass();
        Class<?> modular = core.getSuperclass();
        return tileMenu.getName().equals(MENU + "DETileMenu")
                && core.getName().equals("com.brandon3055.brandonscore.inventory.ContainerBCTile")
                && modular.getName().equals(MODULAR + "ModularGuiContainerMenu")
                && readMachineMenuField(core, "tile", menu) == owner
                && readMachineMenuField(core, "player", menu) == inventory.player
                && readMachineMenuField(modular, "inventory", menu) == inventory
                && inventory.player.containerMenu == menu;
    }

    public static boolean isOpeningPlayerSlot(AbstractContainerMenu menu, Slot slot, Container player, int index) {
        Layout layout = layout(menu);
        return layout != null && player instanceof Inventory inventory
                && isOpeningPlayerSlot(layout, slot, inventory, index);
    }

    private static boolean isOpeningPlayerSlot(Layout layout, Slot slot, Inventory inventory, int index) {
        if (index < 0 || index >= layout.playerSlots() || !isModularSlot(slot, index)) return false;
        var handler = ((SlotItemHandler) slot).getItemHandler();
        if (handler == null || handler.getClass() != InvWrapper.class
                || ((InvWrapper) handler).getInv() != inventory) return false;
        int cell;
        if (index < MAIN_AND_BAR) {
            cell = (index + 9) % MAIN_AND_BAR;
        } else {
            // Add armor in head-to-feet order, then the offhand where present.
            cell = index == 40 ? 40 : 39 - (index - MAIN_AND_BAR);
        }
        return slot.getSlotIndex() == cell;
    }

    private static boolean isModularSlot(Slot slot, int index) {
        return slot != null && slot.index == index && slot.getClass().getName().equals(MODULAR_SLOT)
                && NATIVE_SLOT_READS.get(slot.getClass());
    }
}
