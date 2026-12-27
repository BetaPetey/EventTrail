package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

final class Ae2MachineMenuProof {
    enum Semantic {
        STORAGE, STORAGE_CELL, UPGRADE, MACHINE_INPUT, MACHINE_OUTPUT, INSCRIBER_PLATE_TOP,
        INSCRIBER_PLATE_BOTTOM, MACHINE_CRAFTING_GRID, ENCODED_PATTERN, TOOLBOX, OTHER
    }

    /** BESIDE: a proven cell of the screen that is no cell of the block, so nothing is read from it. */
    enum Kind { PLAYER, FILTER, TOOLBOX, BESIDE, BACKED, OTHER }

    record Owned(Object identity, int size, IntFunction<ItemStack> reader) {}

    record View(Slot slot, Kind kind, Object inventory, int index, Semantic semantic) {}

    private Ae2MachineMenuProof() {}

    static boolean isOwnOpenMenu(MenuAdapterContext context) {
        return context != null && context.menu() != null && context.player() != null
                && context.player().containerMenu == context.menu();
    }

    static InventorySlotRole role(Semantic semantic) {
        if (semantic == null) return InventorySlotRole.UNKNOWN;
        return switch (semantic) {
            case STORAGE, STORAGE_CELL -> InventorySlotRole.STORAGE;
            case UPGRADE -> InventorySlotRole.REAL_UPGRADE;
            case MACHINE_INPUT, INSCRIBER_PLATE_TOP, INSCRIBER_PLATE_BOTTOM, MACHINE_CRAFTING_GRID ->
                    InventorySlotRole.MACHINE_INPUT;
            case MACHINE_OUTPUT -> InventorySlotRole.MACHINE_OUTPUT;
            case ENCODED_PATTERN -> InventorySlotRole.MACHINE_CATALYST;
            case TOOLBOX, OTHER -> InventorySlotRole.UNKNOWN;
        };
    }

    static Optional<MenuPhysicalBacking.Description> describe(Object owner, List<Owned> owned, List<View> views) {
        if (owner == null || owned == null || owned.isEmpty() || owned.size() > MenuInventoryLimits.MAX_BACKING_OBJECTS
                || views == null || views.size() > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) return Optional.empty();

        IdentityHashMap<Object, Owned> byIdentity = new IdentityHashMap<>();
        for (Owned entry : owned) {
            if (entry == null || entry.identity() == null || entry.size() < 1 || entry.reader() == null
                    || byIdentity.put(entry.identity(), entry) != null) return Optional.empty();
        }

        IdentityHashMap<Object, Boolean> used = new IdentityHashMap<>();
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(views.size());
        for (int menuIndex = 0; menuIndex < views.size(); menuIndex++) {
            View view = views.get(menuIndex);
            if (view == null || view.slot() == null || view.kind() == null) return Optional.empty();
            InventorySlotRole slotRole = switch (view.kind()) {
                case PLAYER -> InventorySlotRole.PLAYER;
                case FILTER -> InventorySlotRole.GHOST_FILTER;
                case TOOLBOX, BESIDE -> InventorySlotRole.DISPLAY_ONLY;
                case BACKED -> role(view.semantic());
                case OTHER -> InventorySlotRole.UNKNOWN;
            };
            if (slotRole == InventorySlotRole.UNKNOWN) return Optional.empty();

            Optional<MenuSlotAccess> access = Optional.empty();
            if (view.kind() == Kind.BACKED) {
                Owned entry = byIdentity.get(view.inventory());
                int index = view.index();
                if (entry == null || index < 0 || index >= entry.size()) return Optional.empty();
                used.put(entry.identity(), true);
                access = Optional.of(new MenuSlotAccess(entry.identity(), index, () -> entry.reader().apply(index)));
            }
            slots.add(new MenuPhysicalBacking.DeclaredSlot(menuIndex, view.slot(), slotRole, access));
        }
        if (used.isEmpty()) return Optional.empty();

        List<MenuPhysicalBacking.Backing> backings = new ArrayList<>(used.size());
        for (Owned entry : owned) {
            if (used.containsKey(entry.identity())) {
                backings.add(new MenuPhysicalBacking.Backing(entry.identity(), entry.size(), entry.reader()));
            }
        }
        return Optional.of(new MenuPhysicalBacking.Description(owner, backings, slots, true));
    }
}
