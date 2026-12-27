package io.github.betapetey.eventtrail.inventory.adapters.sophisticated;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.MenuObservedSlot;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.p3pp3rf1y.sophisticatedcore.api.ISlotChangeResponseUpgrade;
import net.p3pp3rf1y.sophisticatedcore.common.gui.IFilterSlot;
import net.p3pp3rf1y.sophisticatedcore.common.gui.StorageContainerMenuBase;
import net.p3pp3rf1y.sophisticatedcore.common.gui.StorageInventorySlot;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IInsertResponseUpgrade;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IExtractResponseUpgrade;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IOverflowResponseUpgrade;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Exact Core slot contract shared by independently admitted Storage and Backpack hosts. */
public final class SophisticatedMenuSlots {
    /** The reason of an open screen whose upgrades are fine and whose cells are not understood. */
    static final String CELLS_REASON = "cells-not-recorded";
    /** Open screens already counted as place only. Weak: a closed screen leaves by itself. */
    private static final Map<Object, Boolean> PLACE_ONLY = new WeakHashMap<>();

    private SophisticatedMenuSlots() {}

    public static Optional<MenuPhysicalBacking.Description> describe(StorageContainerMenuBase<?> menu,
            Inventory playerInventory, Object owner, List<Object> members, boolean durable) {
        return describe(menu, playerInventory, owner, members, durable, false);
    }

    /**
     * With {@code ownCells} the screen may also have cells that belong to an upgrade alone. They are no part of the store
     * and are never read as it; the caller must refuse a click that changed one ({@link #cellsHold}).
     */
    static Optional<MenuPhysicalBacking.Description> describe(StorageContainerMenuBase<?> menu,
            Inventory playerInventory, Object owner, List<Object> members, boolean durable, boolean ownCells) {
        if (menu == null || playerInventory == null || menu.getStorageWrapper() == null) return Optional.empty();
        var inventory = menu.getStorageWrapper().getInventoryHandler();
        var upgrades = menu.getStorageWrapper().getUpgradeHandler();
        int custodyLimit = MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS;
        int descriptorLimit = MenuInventoryLimits.MAX_MENU_DESCRIPTORS;
        if (inventory == null || upgrades == null || inventory.getSlots() < 1
                || upgrades.getSlots() < 0 || inventory.getSlots() > custodyLimit
                || upgrades.getSlots() > custodyLimit - inventory.getSlots()
                || menu.slots.size() > descriptorLimit || menu.upgradeSlots.size() > descriptorLimit) return Optional.empty();
        // Same enabled/main-storage accessor as actual Core synchronous dispatch.
        if (!upgrades.getWrappersThatImplementFromMainStorage(ISlotChangeResponseUpgrade.class).isEmpty()
                || !upgrades.getWrappersThatImplementFromMainStorage(IInsertResponseUpgrade.class).isEmpty()
                || !upgrades.getWrappersThatImplementFromMainStorage(IExtractResponseUpgrade.class).isEmpty()
                || !upgrades.getWrappersThatImplementFromMainStorage(IOverflowResponseUpgrade.class).isEmpty()) return Optional.empty();
        List<MenuPhysicalBacking.Backing> backings = new ArrayList<>();
        backings.add(new MenuPhysicalBacking.Backing(inventory, inventory.getSlots(), inventory::getStackInSlot));
        if (upgrades.getSlots() > 0) backings.add(new MenuPhysicalBacking.Backing(upgrades, upgrades.getSlots(), upgrades::getStackInSlot));
        List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>();
        IdentityHashMap<Slot, Boolean> seen = new IdentityHashMap<>();
        List<MenuObservedSlot> slots = new ArrayList<>();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || seen.put(slot, true) != null) return Optional.empty();
            slots.add(new MenuObservedSlot(i, slot));
        }
        for (Slot slot : menu.upgradeSlots) {
            if (slot == null) return Optional.empty();
            if (seen.put(slot, true) == null) {
                if (slots.size() == descriptorLimit) return Optional.empty();
                slots.add(new MenuObservedSlot(slot.index, slot));
            }
        }
        for (MenuObservedSlot observed : slots) {
            Slot slot = observed.slot();
            InventorySlotRole role = classify(menu, playerInventory, slot);
            if (role == InventorySlotRole.UNKNOWN && ownCells && menu.upgradeSlots.contains(slot)
                    && !(slot.container instanceof Inventory) && !(slot instanceof SlotItemHandler backed
                            && (backed.getItemHandler() == inventory || backed.getItemHandler() == upgrades))) {
                role = InventorySlotRole.CRAFTING_INPUT;
            }
            if (role == InventorySlotRole.UNKNOWN) return Optional.empty();
            IItemHandler backing = null;
            if (role == InventorySlotRole.STORAGE) {
                var storageSlot = (StorageInventorySlot) slot;
                if (storageSlot.getItemHandler() != inventory || storageSlot.isInfinite()) return Optional.empty();
                backing = inventory;
            } else if (role == InventorySlotRole.REAL_UPGRADE) {
                var upgradeSlot = (StorageContainerMenuBase<?>.StorageUpgradeSlot) slot;
                if (upgradeSlot.getItemHandler() != upgrades) return Optional.empty();
                backing = upgrades;
            }
            Optional<MenuSlotAccess> access = Optional.empty();
            if (backing != null) {
                int cell = slot.getContainerSlot();
                if (cell < 0 || cell >= backing.getSlots()) return Optional.empty();
                IItemHandler exact = backing;
                access = Optional.of(new MenuSlotAccess(exact, cell, () -> exact.getStackInSlot(cell)));
            }
            declared.add(new MenuPhysicalBacking.DeclaredSlot(observed.menuSlotIndex(), slot, role, access));
        }
        return Optional.of(new MenuPhysicalBacking.Description(owner, backings, declared, durable, members));
    }

    /**
     * The place of an open storage or backpack, with its cells when they can be trusted. A refused, unknown or unreadable
     * upgrade and a cell that isn't understood leave the place alone: opened and closed are recorded, no item is. Counted
     * once for each open screen.
     */
    static MenuPhysicalBacking.Description placeAndCells(AdapterKey key, String site, StorageContainerMenuBase<?> menu,
            Object owner, List<Object> members, Supplier<SophisticatedUpgradePolicy.Verdict> upgrades,
            Supplier<Optional<MenuPhysicalBacking.Description>> cells) {
        SophisticatedUpgradePolicy.Verdict verdict;
        Optional<MenuPhysicalBacking.Description> whole;
        try {
            verdict = upgrades.get();
            whole = verdict == SophisticatedUpgradePolicy.Verdict.ADMITTED ? cells.get() : Optional.empty();
        } catch (RuntimeException unreadable) {
            verdict = SophisticatedUpgradePolicy.Verdict.STATE_UNREADABLE;
            whole = Optional.empty();
        }
        if (whole.isPresent()) return whole.orElseThrow().withPlaceApart();
        synchronized (PLACE_ONLY) {
            if (PLACE_ONLY.put(menu, true) == null) {
                AdapterFailSafe.itemsRefusedOnce(key, site, switch (verdict) {
                    case ADMITTED -> CELLS_REASON;
                    case REFUSED -> SophisticatedUpgradePolicy.REASON;
                    case STATE_UNREADABLE -> SophisticatedUpgradePolicy.STATE_REASON;
                });
            }
        }
        return MenuPhysicalBacking.Description.placeOnly(owner, members);
    }

    /**
     * For one click: false while only the place is proven, or once the click changed which slots with items the screen has
     * or what is in an upgrade's own cells. The tracker then counts one gap, writes no item and keeps the screen. Settings
     * slots hold no item, so they may come and go with their upgrade: the storage and the upgrade cells are read whole on
     * both sides of the click. A place that is gone is not judged here.
     */
    static BooleanSupplier cellsHold(StorageContainerMenuBase<?> menu,
            Supplier<Optional<MenuPhysicalBacking.Description>> description) {
        List<Slot> before = slotsWithItems(menu);
        List<ItemStack> ownBefore = ownCells(menu);
        return () -> {
            List<Slot> now = slotsWithItems(menu);
            if (now.size() != before.size()) return false;
            for (int i = 0; i < now.size(); i++) if (now.get(i) != before.get(i)) return false;
            List<ItemStack> own = ownCells(menu);
            for (int i = 0; i < own.size(); i++) if (!ItemStack.matches(own.get(i), ownBefore.get(i))) return false;
            return description.get().map(next -> next.proof() != MenuPhysicalBacking.Proof.PLACE).orElse(true);
        };
    }

    /** What the upgrades' own cells hold: neither the upgrades themselves nor settings, which hold no item. */
    private static List<ItemStack> ownCells(StorageContainerMenuBase<?> menu) {
        return menu.upgradeSlots.stream().filter(slot -> !(slot instanceof IFilterSlot)
                && !(slot instanceof StorageContainerMenuBase<?>.StorageUpgradeSlot)).map(slot -> slot.getItem().copy()).toList();
    }

    private static List<Slot> slotsWithItems(StorageContainerMenuBase<?> menu) {
        List<Slot> slots = new ArrayList<>(menu.slots);
        slots.addAll(menu.upgradeSlots);
        slots.removeIf(slot -> slot instanceof IFilterSlot);
        return slots;
    }

    public static InventorySlotRole classify(StorageContainerMenuBase<?> menu, Inventory playerInventory, Slot slot) {
        if (menu == null || slot == null || playerInventory == null) return InventorySlotRole.UNKNOWN;
        if (slot.container == playerInventory) return InventorySlotRole.PLAYER;
        if (slot.container instanceof Inventory) return InventorySlotRole.UNKNOWN;
        if (slot instanceof IFilterSlot) return InventorySlotRole.GHOST_FILTER;
        if (slot instanceof StorageInventorySlot) return InventorySlotRole.STORAGE;
        if (slot instanceof StorageContainerMenuBase<?>.StorageUpgradeSlot && menu.upgradeSlots.contains(slot)) return InventorySlotRole.REAL_UPGRADE;
        return InventorySlotRole.UNKNOWN;
    }

    public static List<MenuObservedSlot> additional(StorageContainerMenuBase<?> menu) {
        return menu.upgradeSlots.stream().filter(slot -> slot instanceof StorageContainerMenuBase<?>.StorageUpgradeSlot)
                .map(slot -> new MenuObservedSlot(slot.index, slot)).toList();
    }
}
