package io.github.betapetey.eventtrail.inventory.adapters;

import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.NamedMachineStores;
import io.github.betapetey.eventtrail.inventory.core.OpeningPlayerSlots;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.SlotItemHandler;

/** Final bounded fallback for ordinary physical menu actions. */
public final class StandardPhysicalMenuAdapter implements MenuTransactionAdapter {
    public static final String MOB_GRINDING_SPAWNER_MENU = "mob_grinding_utils.inventory.server.ContainerMGUSpawner";
    public static final String CREATE_SCHEMATICANNON_MENU =
            "com.simibubi.create.content.schematics.cannon.SchematicannonMenu";
    public static final String CREATE_SCHEMATIC_TABLE_MENU =
            "com.simibubi.create.content.schematics.table.SchematicTableMenu";

    public static final String MCJTY_GENERIC_CONTAINER = "mcjty.lib.container.GenericContainer";
    private static final String MCJTY_SPECIFIC_ITEM_SLOT = "mcjty.lib.container.GenericContainer$3";

    @Override
    public String adapterId() {
        return "standard-bounded-physical";
    }

    @Override
    public boolean exact() {
        return false;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        return context != null && context.boundedPhysicalCandidate()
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
        if (slot.container == context.player().getInventory()
                || slot.container instanceof Inventory
                || OpeningPlayerSlots.isOpeningPlayerSlot(slot, context.player().getInventory())) {
            return InventorySlotRole.PLAYER;
        }
        if (!context.boundedPhysicalCandidate()) return InventorySlotRole.UNKNOWN;
        if (context.menu() instanceof AbstractFurnaceMenu) {
            return switch (slot.getSlotIndex()) {
                case 0 -> InventorySlotRole.MACHINE_INPUT;
                case 1 -> InventorySlotRole.MACHINE_FUEL;
                case 2 -> InventorySlotRole.MACHINE_OUTPUT;
                default -> InventorySlotRole.UNKNOWN;
            };
        }
        if (context.menu() instanceof BrewingStandMenu) {
            return switch (slot.getSlotIndex()) {
                case 0, 1, 2 -> InventorySlotRole.MACHINE_BUFFER;
                case 3 -> InventorySlotRole.MACHINE_CATALYST;
                case 4 -> InventorySlotRole.MACHINE_FUEL;
                default -> InventorySlotRole.UNKNOWN;
            };
        }
        return InventorySlotRole.STORAGE;
    }

    /** Only a named result cell counts; its ingredients stay in the block when the screen closes. */
    @Override
    public boolean isWorldGridCraftOutput(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return context != null && slot != null && NamedMachineStores.isCraftOutput(slot);
    }

    /** The spawner's separate one-cell handler is the fuel store at menu row 1. */
    public static boolean isMobGrindingSpawnerFuel(String menuName, int menuSlot, int nativeSlot, int handlerCells) {
        return isMobGrindingSpawnerMenu(menuName) && menuSlot == 1 && nativeSlot == 0 && handlerCells == 1;
    }

    private static boolean isMobGrindingSpawnerMenu(String menuName) {
        return MOB_GRINDING_SPAWNER_MENU.equals(menuName);
    }

    public static boolean isCreateSchematicMenu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        String name = menu.getClass().getName();
        return CREATE_SCHEMATICANNON_MENU.equals(name) || CREATE_SCHEMATIC_TABLE_MENU.equals(name);
    }

    public static boolean isMcJtySpecificItemSlot(AbstractContainerMenu menu, Slot slot) {
        return menu != null && menu.getClass().getName().equals(MCJTY_GENERIC_CONTAINER)
                && slot != null && slot.getClass().getName().equals(MCJTY_SPECIFIC_ITEM_SLOT)
                && slot.getClass().getSuperclass() == SlotItemHandler.class;
    }

    public static InventorySlotRole classifyOwnedSlot(AbstractContainerMenu menu, Slot slot, boolean proven) {
        if (slot == null) return InventorySlotRole.UNKNOWN;
        if (proven && isMcJtySpecificItemSlot(menu, slot)) {
            return InventorySlotRole.MACHINE_INPUT;
        }
        // Create's real inputs do not accept the fallback's Stone probe.
        if (proven && isCreateSchematicMenu(menu) && slot instanceof SlotItemHandler
                && slot.index >= 0 && slot.index < menu.slots.size() && menu.getSlot(slot.index) == slot) {
            int cell = slot.getSlotIndex();
            boolean cannon = CREATE_SCHEMATICANNON_MENU.equals(menu.getClass().getName());
            if (cell == slot.index && (cannon ? cell == 0 || cell == 2 || cell == 4 : cell == 0)) {
                return InventorySlotRole.MACHINE_INPUT;
            }
        }
        // The exact menu name is tested before any slot lookup, so no other menu's slot methods run here.
        if (proven && menu != null && isMobGrindingSpawnerMenu(menu.getClass().getName())
                && slot instanceof SlotItemHandler handlerSlot
                && slot.index >= 0 && slot.index < menu.slots.size() && menu.getSlot(slot.index) == slot
                && isMobGrindingSpawnerFuel(MOB_GRINDING_SPAWNER_MENU, slot.index, slot.getSlotIndex(),
                        handlerSlot.getItemHandler().getSlots())) {
            return InventorySlotRole.MACHINE_FUEL;
        }
        return classifyOwnedSlot(slot, proven);
    }

    /** Roles for the owner-proven path; the legacy furnace and brewing rules are unchanged. */
    public static InventorySlotRole classifyOwnedSlot(Slot slot, boolean proven) {
        if (proven) {
            return slot.mayPlace(new ItemStack(Items.STONE))
                    ? InventorySlotRole.STORAGE : InventorySlotRole.MACHINE_OUTPUT;
        }
        // A plain slot with a zero-cell backing cannot hold custody. An unknown
        // slot or nonempty foreign storage provides no such proof.
        if (slot.getClass() == Slot.class && slot.container.getClass() == SimpleContainer.class
                && slot.container.getContainerSize() == 0) return InventorySlotRole.GHOST_FILTER;
        return InventorySlotRole.UNKNOWN;
    }
}
