package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * The item stores of a machine built on Titanium, the library of Industrial Foregoing and Replication.
 *
 * <p>Titanium's machine base class keeps one list of the item stores a machine has, its bucket cells and upgrade cells
 * among them, and builds the machine's screen from that list. A store counts only when it is in the list of this very
 * machine, names no other machine as its owner, and is exactly one of Titanium's two store classes. A store that comes
 * in with Titanium's lock names an owner only when the mod sets one, which the Potion Brewer does not; the list then
 * says whose it is. Their overrides repeat NeoForge's insert and extract on the store's own cells. Any other class or
 * override is refused as before.</p>
 *
 * <p>Functional Storage's drawers are Titanium machines too. The cells for their storage upgrades are a class of the mod's
 * own, one for item drawers and one for fluid drawers. Each adds one thing to Titanium's take: it refuses to give out an
 * upgrade that is locked or that the drawer needs for what it holds. These two are let in by name.</p>
 */
final class TitaniumMachineStores {
    private static final String TITANIUM = "com.hrznstudio.titanium.";
    private static final String MACHINE = TITANIUM + "block.tile.ActiveTile";
    private static final String STORE_LIST = TITANIUM + "component.inventory.MultiInventoryComponent";
    private static final String STORE = TITANIUM + "component.inventory.InventoryComponent";
    private static final String SIDED_STORE = TITANIUM + "component.inventory.SidedInventoryComponent";
    private static final String DRAWER = "com.buuz135.functionalstorage.block.tile.";
    private static final String ITEM_DRAWER_UPGRADES = DRAWER + "ItemControllableDrawerTile$1";
    private static final String FLUID_DRAWER_UPGRADES = DRAWER + "FluidDrawerTile$2";
    private static final Set<String> WRITES = Set.of("insertItem", "extractItem");

    private TitaniumMachineStores() {}

    /** The stores of this machine that count, in its own order; none for any other block. */
    static List<ItemStackHandler> of(BlockEntity machine) throws ReflectiveOperationException {
        Class<?> base = machine.getClass();
        while (base != BlockEntity.class && !base.getName().equals(MACHINE)) base = base.getSuperclass();
        if (base == BlockEntity.class) return List.of();
        Object list = OwnedBackingProof.readMachineMenuField(base, "multiInventoryComponent", machine);
        if (list == null || !list.getClass().getName().equals(STORE_LIST)
                || !(OwnedBackingProof.readMachineMenuField(list.getClass(), "inventoryHandlers", list)
                        instanceof Collection<?> listed)) return List.of();
        var stores = new ArrayList<ItemStackHandler>();
        for (Object store : listed) {
            if (store instanceof ItemStackHandler handler && isStoreOf(handler, machine)) stores.add(handler);
        }
        return stores;
    }

    /** Whether this machine lists the store and the store passes every rule. */
    static boolean lists(BlockEntity machine, ItemStackHandler store) throws ReflectiveOperationException {
        for (ItemStackHandler listed : of(machine)) {
            if (listed == store) return true;
        }
        return false;
    }

    /** Whether the slot shows a cell of a store class that counts. */
    static boolean shows(Slot slot) {
        IItemHandler store = slot instanceof SlotItemHandler itemSlot ? itemSlot.getItemHandler() : null;
        return store != null && isStoreClass(store.getClass());
    }

    private static boolean isStoreOf(ItemStackHandler store, BlockEntity machine) throws ReflectiveOperationException {
        Class<?> type = store.getClass();
        if (!isStoreClass(type) || !NamedMachineStores.overridesOnly(type, WRITES)) return false;
        Class<?> base = type.getName().equals(STORE) ? type : type.getSuperclass();
        Object named = OwnedBackingProof.readMachineMenuField(base, "componentHarness", store);
        return named == null || named == machine;
    }

    private static boolean isStoreClass(Class<?> type) {
        return NamedMachineStores.matches(type, ItemStackHandler.class, List.of(STORE))
                || NamedMachineStores.matches(type, ItemStackHandler.class, List.of(SIDED_STORE, STORE))
                || NamedMachineStores.matches(type, ItemStackHandler.class, List.of(ITEM_DRAWER_UPGRADES, STORE))
                || NamedMachineStores.matches(type, ItemStackHandler.class, List.of(FLUID_DRAWER_UPGRADES, STORE));
    }
}
