package io.github.betapetey.eventtrail.inventory.adapters.custommachinery;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.InaccessibleObjectException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Exact action-scoped custody for the machine's item component slots and its live block entity. */
public final class CustomMachineryMenuAdapter implements MenuTransactionAdapter {
    private static final AdapterKey KEY = AdapterKey.CUSTOM_MACHINERY;
    private static final String COMMON = "fr.frinn.custommachinery.common.";
    private static final String MENU_CLASS = COMMON + "init.CustomMachineContainer";
    private static final String TILE_CLASS = COMMON + "init.CustomMachineTile";
    private static final String ITEM_SLOT_CLASS = COMMON + "util.slot.SlotItemComponent";
    private static final String RESULT_SLOT_CLASS = COMMON + "util.slot.ResultSlotItemComponent";
    private static final String FILTER_SLOT_CLASS = COMMON + "util.slot.FilterSlotItemComponent";
    private static final String ITEM_COMPONENT = COMMON + "component.item.ItemMachineComponent";
    private static final String RESULT_COMPONENT = COMMON + "component.item.ResultItemMachineComponent";
    private static final String FUEL_COMPONENT = COMMON + "component.item.FuelItemMachineComponent";
    private static final String UPGRADE_COMPONENT = COMMON + "component.item.UpgradeItemMachineComponent";
    private static final String FILTER_COMPONENT = COMMON + "component.item.FilterItemMachineComponent";
    private static final String MODE_CLASS = "fr.frinn.custommachinery.api.component.ComponentIOMode";
    private static final int PLAYER_SLOTS = 36;
    private static final int NO_CELL = -1;

    public CustomMachineryMenuAdapter() {
    }

    @Override public String adapterId() { return "custommachinery-machine-0.10.74"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        try {
            Class<?> menuClass = context.menu().getClass();
            for (Class<?> type = menuClass; type != null; type = type.getSuperclass()) {
                if (type.getName().equals(MENU_CLASS)) {
                    return type == menuClass && chain(context) != null
                            ? AdapterMatch.SUPPORTED : AdapterMatch.AMBIGUOUS;
                }
            }
            return AdapterMatch.NO_MATCH;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:CustomMachineryMenuAdapter.match", failure);
            return AdapterMatch.AMBIGUOUS;
        }
    }

    @Override
    public Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            return chain == null ? Optional.empty() : liveTarget(chain.tile(), context.player().level());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:CustomMachineryMenuAdapter.resolvePhysicalBlockTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null || liveTarget(chain.tile(), context.player().level()).isEmpty()) {
                return Optional.empty();
            }
            List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(chain.slots().size());
            for (int index = 0; index < chain.slots().size(); index++) {
                SlotRole declared = chain.slots().get(index);
                Optional<MenuSlotAccess> access = declared.cell() == NO_CELL
                        ? Optional.empty()
                        : Optional.of(new MenuSlotAccess(chain.tile(), declared.cell(), declared.slot()::getItem));
                slots.add(new MenuPhysicalBacking.DeclaredSlot(index, declared.slot(), declared.role(), access));
            }
            MenuPhysicalBacking.Backing backing = new MenuPhysicalBacking.Backing(
                    chain.tile(), chain.cells().size(), cell -> chain.cells().get(cell).getItem());
            return Optional.of(new MenuPhysicalBacking.Description(chain.tile(), List.of(backing), slots, true));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:CustomMachineryMenuAdapter.describePhysicalBacking", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        try {
            Chain chain = chain(context);
            if (chain == null || menuSlotIndex < 0 || menuSlotIndex >= chain.slots().size()) {
                return InventorySlotRole.UNKNOWN;
            }
            SlotRole declared = chain.slots().get(menuSlotIndex);
            return declared.slot() == slot ? declared.role() : InventorySlotRole.UNKNOWN;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:CustomMachineryMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    /** Proves the active menu and all its slot identities afresh for each call. */
    private static Chain chain(MenuAdapterContext context) throws ReflectiveOperationException {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !menu.getClass().getName().equals(MENU_CLASS)) return null;

        Object owner = invoke(menu, "getTile", "()Lfr/frinn/custommachinery/common/init/CustomMachineTile;");
        if (!(owner instanceof BlockEntity tile) || !tile.getClass().getName().equals(TILE_CLASS)
                || liveTarget(tile, player.level()).isEmpty() || !menu.stillValid(player)) return null;

        Inventory inventory = player.getInventory();
        boolean[] playerCells = new boolean[PLAYER_SLOTS];
        List<SlotRole> slots = new ArrayList<>(menu.slots.size());
        List<Slot> cells = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (slot == null) return null;
            String slotClass = slot.getClass().getName();
            switch (slotClass) {
                case ITEM_SLOT_CLASS, RESULT_SLOT_CLASS, FILTER_SLOT_CLASS -> {
                    InventorySlotRole role = machineRole(slot, slotClass);
                    if (role == InventorySlotRole.UNKNOWN) return null;
                    int cell = NO_CELL;
                    if (role != InventorySlotRole.GHOST_FILTER) {
                        if (cells.size() >= MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS) return null;
                        cell = cells.size();
                        cells.add(slot);
                    }
                    slots.add(new SlotRole(slot, role, cell));
                }
                default -> {
                    if (slot.getClass() != Slot.class || inventory == null || inventory.getClass() != Inventory.class
                            || slot.container != inventory) return null;
                    int playerCell = slot.getContainerSlot();
                    if (playerCell < 0 || playerCell >= playerCells.length || playerCells[playerCell]) return null;
                    playerCells[playerCell] = true;
                    slots.add(new SlotRole(slot, InventorySlotRole.PLAYER, NO_CELL));
                }
            }
        }
        return cells.isEmpty() ? null : new Chain(tile, slots, cells);
    }

    private static Optional<MenuPhysicalBlockTarget> liveTarget(BlockEntity tile, Level level) {
        if (level == null || tile.isRemoved() || tile.getLevel() != level || !level.hasChunkAt(tile.getBlockPos())) {
            return Optional.empty();
        }
        return MenuPhysicalBlockTarget.fromBlockEntity(tile, level, level.dimension());
    }

    private static InventorySlotRole machineRole(Slot slot, String slotClass) throws ReflectiveOperationException {
        // Machine slots expose their component and stack through the slot, independent of the shared EMPTY container.
        Object component = invoke(slot, "getComponent",
                "()Lfr/frinn/custommachinery/common/component/item/ItemMachineComponent;");
        if (component == null) return InventorySlotRole.UNKNOWN;
        String componentClass = component.getClass().getName();
        return switch (slotClass) {
            case FILTER_SLOT_CLASS -> componentClass.equals(FILTER_COMPONENT)
                    ? InventorySlotRole.GHOST_FILTER : InventorySlotRole.UNKNOWN;
            case RESULT_SLOT_CLASS -> componentClass.equals(RESULT_COMPONENT)
                    ? InventorySlotRole.MACHINE_OUTPUT : InventorySlotRole.UNKNOWN;
            case ITEM_SLOT_CLASS -> switch (componentClass) {
                case FUEL_COMPONENT -> InventorySlotRole.MACHINE_FUEL;
                case UPGRADE_COMPONENT -> InventorySlotRole.REAL_UPGRADE;
                case ITEM_COMPONENT -> modeRole(component);
                default -> InventorySlotRole.UNKNOWN;
            };
            default -> InventorySlotRole.UNKNOWN;
        };
    }

    private static InventorySlotRole modeRole(Object component) throws ReflectiveOperationException {
        Object value = invoke(component, "getMode", "()Lfr/frinn/custommachinery/api/component/ComponentIOMode;");
        if (!(value instanceof Enum<?> mode) || !mode.getDeclaringClass().getName().equals(MODE_CLASS)) {
            return InventorySlotRole.UNKNOWN;
        }
        return switch (mode.name()) {
            case "INPUT" -> InventorySlotRole.MACHINE_INPUT;
            case "OUTPUT" -> InventorySlotRole.MACHINE_OUTPUT;
            case "BOTH" -> InventorySlotRole.MACHINE_BUFFER;
            case "NONE" -> InventorySlotRole.STORAGE;
            default -> InventorySlotRole.UNKNOWN;
        };
    }

    private static Object invoke(Object owner, String member, String descriptor) throws ReflectiveOperationException {
        Class<?> ownerClass = owner.getClass();
        try {
            return ownerClass.getMethod(member).invoke(owner);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(ownerClass.getName(), member, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(ownerClass.getName(), member, descriptor, failure);
        }
    }

    private record Chain(BlockEntity tile, List<SlotRole> slots, List<Slot> cells) {
    }

    private record SlotRole(Slot slot, InventorySlotRole role, int cell) {
    }
}
