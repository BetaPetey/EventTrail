package io.github.betapetey.eventtrail.inventory.adapters.mekanism;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import mekanism.api.inventory.IInventorySlot;
import mekanism.common.attachments.qio.DriveContents;
import mekanism.common.attachments.qio.DriveMetadata;
import mekanism.common.content.qio.IQIODriveItem;
import mekanism.common.content.qio.QIOGlobalItemLookup;
import mekanism.common.inventory.container.MekanismContainer;
import mekanism.common.inventory.container.slot.ContainerSlotType;
import mekanism.common.inventory.container.slot.InventoryContainerSlot;
import mekanism.common.inventory.container.slot.IVirtualSlot;
import mekanism.common.block.BlockBounding;
import mekanism.common.inventory.container.tile.DigitalMinerConfigContainer;
import mekanism.common.inventory.container.tile.FactoryContainer;
import mekanism.common.inventory.container.tile.MekanismTileContainer;
import mekanism.common.inventory.slot.BasicInventorySlot;
import mekanism.common.inventory.slot.EnergyInventorySlot;
import mekanism.common.inventory.slot.FactoryInputInventorySlot;
import mekanism.common.inventory.slot.FluidInventorySlot;
import mekanism.common.inventory.slot.FormulaicCraftingSlot;
import mekanism.common.inventory.slot.FuelInventorySlot;
import mekanism.common.inventory.slot.InputInventorySlot;
import mekanism.common.inventory.slot.InternalInventorySlot;
import mekanism.common.inventory.slot.OutputInventorySlot;
import mekanism.common.inventory.slot.QIODriveSlot;
import mekanism.common.inventory.slot.SecurityInventorySlot;
import mekanism.common.inventory.slot.UpgradeInventorySlot;
import mekanism.common.inventory.slot.chemical.ChemicalInventorySlot;
import mekanism.common.lib.inventory.HashedItem;
import mekanism.common.lib.multiblock.MultiblockData;
import mekanism.common.registries.MekanismDataComponents;
import mekanism.common.tile.TileEntityBoundingBlock;
import mekanism.common.tile.machine.TileEntityDigitalMiner;
import mekanism.common.tile.machine.TileEntityEnrichmentChamber;
import mekanism.common.tile.machine.TileEntityEnergizedSmelter;
import mekanism.common.tile.machine.TileEntityCrusher;
import mekanism.common.tile.prefab.TileEntityMultiblock;
import mekanism.common.tile.prefab.TileEntityStructuralMultiblock;
import mekanism.common.tile.qio.TileEntityQIODriveArray;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import mekanism.api.security.IEntitySecurityUtils;
import mekanism.common.entity.EntityRobit;
import mekanism.common.inventory.container.entity.IEntityContainer;
import mekanism.common.inventory.container.entity.robit.CraftingRobitContainer;
import mekanism.common.inventory.container.entity.robit.MainRobitContainer;
import mekanism.common.inventory.container.entity.robit.RepairRobitContainer;
import mekanism.common.inventory.container.entity.robit.RobitContainer;
import mekanism.common.inventory.container.slot.HotBarSlot;
import mekanism.common.inventory.container.slot.MainInventorySlot;
import mekanism.common.network.to_server.button.PacketEntityButtonPress;
import mekanism.common.registries.MekanismContainerTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.ItemCombinerMenu;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;

import java.util.Optional;
import java.util.List;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Exact backing/role producer for Mekanism 10.7.19 factories, Digital Miner,
 * the QIO Drive Array, and the bounded enrichment/smelting/crushing electric-machine family.
 * It also covers builder main menus for the Personal Chest, Personal Barrel, Dynamic Tank,
 * Dynamic Valve, Induction Casing, Induction Port and Thermal Evaporation Controller, with
 * STORAGE for the two personal stores' plain NORMAL cells. The six standalone Mekanism Generators
 * main screens use their owned energy, fuel and upgrade cells, and the Fusion Reactor's its one fuel cell.
 * Mekanism's other machines of one block, from the Precision Sawmill to the Energy Cube, share one rule
 * ({@link #isMachineByItsCells}): every cell in the screen is the machine's own and of a known kind.
 *
 * <p>This class deliberately lives behind EventTrail's optional-adapter loader.
 * No neutral EventTrail class has a static reference to Mekanism. Other
 * {@link MekanismTileContainer} families, the Boiler's, the SPS's and the Turbine's among them, remain
 * unsupported until their slot construction has been proven independently.</p>
 *
 * <p>Built on any installed Mekanism build (R1c); 10.7.19 is the tested build, and
 * the provider id keeps its label. Known limitations on a changed build: a menu
 * whose slots no longer pass {@code describeSlots} gets no description, so
 * Mekanism records nothing for that menu family for the whole run while
 * {@code match} answers SUPPORTED (Advisor M-3; Mekanism has no OFF route of its
 * own). GF-WARNINGS (B48): each such menu is counted, with one warning per site
 * after each server start, and the key stays ON. What a same-shape changed build can miswrite is the slot
 * role only (accepted under design D4 / R1d; Advisor M-4).</p>
 */
public final class MekanismMenuAdapter implements MenuTransactionAdapter {
    public static final String ADAPTER_ID = "mekanism-10.7.19-machine";

    /*
     * The builder menu's enclosing class and the seven builder-menu tiles are matched by their Mekanism 10.7.19
     * binary names, never by class literal (fold 9840, Advisor MINOR-1). A name links no Mekanism class, so a
     * Mekanism build that lacks or renames one of them leaves only those menus unrecognised (AMBIGUOUS). It cannot
     * fail this class's initialisation, or a call made for another Mekanism menu, either of which would switch the
     * whole Mekanism key off (machines, factories and the Digital Miner too). On 10.7.19 each name selects exactly
     * the class the earlier class-literal check selected.
     */
    private static final String BUILDER_MENU_ENCLOSING_CLASS =
            "mekanism.common.registration.impl.ContainerTypeDeferredRegister$ContainerBuilder";
    private static final String BUILDER_MAIN_MENU = BUILDER_MENU_ENCLOSING_CLASS + "$1";
    private static final String PERSONAL_CHEST_TILE = "mekanism.common.tile.TileEntityPersonalChest";
    private static final String PERSONAL_BARREL_TILE = "mekanism.common.tile.TileEntityPersonalBarrel";
    private static final String QIO_DRIVE_ARRAY_TILE = "mekanism.common.tile.qio.TileEntityQIODriveArray";
    private static final String INDUCTION_CASING_TILE = "mekanism.common.tile.multiblock.TileEntityInductionCasing";
    private static final String INDUCTION_PORT_TILE = "mekanism.common.tile.multiblock.TileEntityInductionPort";
    private static final String DYNAMIC_TANK_TILE = "mekanism.common.tile.multiblock.TileEntityDynamicTank";
    private static final String DYNAMIC_VALVE_TILE = "mekanism.common.tile.multiblock.TileEntityDynamicValve";
    private static final String STRUCTURAL_GLASS_TILE = "mekanism.common.tile.multiblock.TileEntityStructuralGlass";
    private static final int DRIVE_CELLS = 12;
    private static final String MACHINE_TILES = "mekanism.common.tile.";
    private static final String ASSEMBLICATOR_TILE = MACHINE_TILES + "machine.TileEntityFormulaicAssemblicator";
    private static final String SECURITY_DESK_TILE = MACHINE_TILES + "TileEntitySecurityDesk";
    private static final String ENTANGLOPORTER_CELL = "mekanism.common.inventory.slot.EntangloporterInventorySlot";
    private static final String ASSEMBLICATOR_MENU =
            "mekanism.common.inventory.container.tile.FormulaicAssemblicatorContainer";
    private static final String FUSION_CONTROLLER_TILE =
            "mekanism.generators.common.tile.fusion.TileEntityFusionReactorController";
    private static final String FUSION_FUEL_CELL = "mekanism.generators.common.slot.ReactorInventorySlot";

    private static final String ROBIT_MENU_PACKAGE = "mekanism.common.inventory.container.entity.robit.";
    private static final String OPEN_MENU_DESCRIPTOR =
            "(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;";
    private static final StackWalker OPEN_CALLER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    /** Matched by name, as the tiles above: a build without it only leaves the way back between screens unlogged. */
    private static final String TILE_BUTTON_PACKET = "mekanism.common.network.to_server.button.PacketTileButtonPress";
    /** The Fusion Reactor's heat, fuel and stats tabs; the way back from them is Mekanism's own back button. */
    private static final String GENERATORS_TILE_BUTTON_PACKET =
            "mekanism.generators.common.network.to_server.PacketGeneratorsTileButtonPress";

    private enum RobitScreen {
        MAIN, INVENTORY, SMELTING, CRAFTING, REPAIR
    }

    private static boolean isRobitMenuFamily(Class<?> type) {
        return switch (type.getName()) {
            case ROBIT_MENU_PACKAGE + "MainRobitContainer", ROBIT_MENU_PACKAGE + "RobitContainer",
                    ROBIT_MENU_PACKAGE + "CraftingRobitContainer", ROBIT_MENU_PACKAGE + "RepairRobitContainer" -> true;
            default -> false;
        };
    }

    private static RobitScreen robitScreen(AbstractContainerMenu menu) {
        Class<?> type = menu.getClass();
        if (!isRobitMenuFamily(type)) return null;
        var nativeType = menu.getType();
        if (type == MainRobitContainer.class && nativeType == MekanismContainerTypes.MAIN_ROBIT.get()) {
            return RobitScreen.MAIN;
        }
        if (type == RobitContainer.class) {
            if (nativeType == MekanismContainerTypes.INVENTORY_ROBIT.get()) return RobitScreen.INVENTORY;
            if (nativeType == MekanismContainerTypes.SMELTING_ROBIT.get()) return RobitScreen.SMELTING;
        }
        if (type == CraftingRobitContainer.class && nativeType == MekanismContainerTypes.CRAFTING_ROBIT.get()) {
            return RobitScreen.CRAFTING;
        }
        if (type == RepairRobitContainer.class && nativeType == MekanismContainerTypes.REPAIR_ROBIT.get()) {
            return RobitScreen.REPAIR;
        }
        return null;
    }

    @Override
    public Optional<Entity> resolvePhysicalEntity(MenuAdapterContext context) {
        if (context == null || context.menu() == null || context.player() == null) return Optional.empty();
        ServerPlayer player = context.player();
        if (player.containerMenu != context.menu() || player.isSpectator()
                || robitScreen(context.menu()) == null
                || !(context.menu() instanceof IEntityContainer<?> owner)
                || !(owner.getEntity() instanceof EntityRobit robit)
                || robit.getClass() != EntityRobit.class || robit.level() != player.level()
                || !context.menu().stillValid(player)
                || IEntitySecurityUtils.INSTANCE.securityCapability(robit) != robit
                || !IEntitySecurityUtils.INSTANCE.canAccess(player, robit)) {
            return Optional.empty();
        }
        return Optional.of(robit);
    }

    @Override
    public EntityMenuOpening physicalEntityOpening(MenuAdapterContext context) {
        RobitScreen screen = robitScreen(context.menu());
        if (screen == null) return EntityMenuOpening.NONE;
        // Each pinned caller invokes this overload once. Require the direct caller of the real server open, since
        // an event handler invoked inside the Robit packet can itself try to open a completely different menu.
        return OPEN_CALLER.walk(frames -> frames.dropWhile(frame ->
                        frame.getDeclaringClass() != ServerPlayer.class
                                || !frame.getMethodName().equals("openMenu")
                                || !frame.getDescriptor().equals(OPEN_MENU_DESCRIPTOR))
                .skip(1).findFirst().map(frame -> {
                    if (screen == RobitScreen.MAIN && frame.getDeclaringClass() == EntityRobit.class
                            && frame.getMethodName().equals("interactAt")
                            && frame.getDescriptor().equals("(Lnet/minecraft/world/entity/player/Player;"
                                    + "Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/InteractionHand;)"
                                    + "Lnet/minecraft/world/InteractionResult;")) return EntityMenuOpening.INTERACTION;
                    if (frame.getDeclaringClass() == PacketEntityButtonPress.class && frame.getMethodName().equals("handle")
                            && frame.getDescriptor().equals("(Lnet/neoforged/neoforge/network/handling/"
                                    + "IPayloadContext;)V")) return EntityMenuOpening.SWITCH;
                    return EntityMenuOpening.NONE;
                }).orElse(EntityMenuOpening.NONE));
    }

    private Optional<MenuPhysicalBacking.Description> describeRobit(MenuAdapterContext context) {
        var entity = resolvePhysicalEntity(context);
        if (entity.isEmpty()) return Optional.empty();
        EntityRobit robit = (EntityRobit) entity.orElseThrow();
        AbstractContainerMenu menu = context.menu();
        var inventory = context.player().getInventory();
        RobitScreen screen = robitScreen(menu);
        return switch (screen) {
            case MAIN, INVENTORY, SMELTING -> describeRobitCells(menu, inventory, robit, screen);
            case CRAFTING, REPAIR -> describeRobitGrid(menu, inventory, robit, screen);
        };
    }

    private static Optional<MenuPhysicalBacking.Description> describeRobitCells(
            AbstractContainerMenu menu, Container inventory, EntityRobit robit, RobitScreen screen) {
        List<IInventorySlot> owned = robit.getContainerInventorySlots(menu.getType());
        int size = switch (screen) {
            case MAIN -> 1;
            case INVENTORY -> 27;
            case SMELTING -> 2;
            default -> throw new IllegalArgumentException("Not an entity inventory screen");
        };
        if (owned == null || owned.size() != size || menu.slots.size() != size + 36) return Optional.empty();
        List<MenuPhysicalBacking.Backing> backings = new ArrayList<>();
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>();
        IdentityHashMap<IInventorySlot, Boolean> seen = new IdentityHashMap<>();
        for (int i = 0; i < size; i++) {
            IInventorySlot cell = owned.get(i);
            Slot slot = menu.slots.get(i);
            if (cell == null || seen.put(cell, true) != null || slot == null
                    || slot.getClass() != InventoryContainerSlot.class
                    || ((InventoryContainerSlot) slot).getInventorySlot() != cell) return Optional.empty();
            InventorySlotRole role = switch (screen) {
                case MAIN -> cell.getClass() == EnergyInventorySlot.class
                        ? InventorySlotRole.MACHINE_FUEL : InventorySlotRole.UNKNOWN;
                case INVENTORY -> cell.getClass() == BasicInventorySlot.class
                        ? InventorySlotRole.STORAGE : InventorySlotRole.UNKNOWN;
                case SMELTING -> i == 0 && cell.getClass() == InputInventorySlot.class
                        ? InventorySlotRole.MACHINE_INPUT
                        : i == 1 && cell.getClass() == OutputInventorySlot.class
                                ? InventorySlotRole.MACHINE_OUTPUT : InventorySlotRole.UNKNOWN;
                default -> InventorySlotRole.UNKNOWN;
            };
            if (role == InventorySlotRole.UNKNOWN) return Optional.empty();
            backings.add(new MenuPhysicalBacking.Backing(cell, 1, ignored -> cell.getStack()));
            slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, role,
                    Optional.of(new MenuSlotAccess(cell, 0, cell::getStack))));
        }
        return appendRobitPlayerSlots(menu, inventory, size, slots, true)
                ? Optional.of(new MenuPhysicalBacking.Description(robit, backings, slots, true)) : Optional.empty();
    }

    private static Optional<MenuPhysicalBacking.Description> describeRobitGrid(
            AbstractContainerMenu menu, Container inventory, EntityRobit robit, RobitScreen screen) {
        boolean crafting = screen == RobitScreen.CRAFTING;
        int resultIndex = crafting ? 0 : 2;
        int inputCount = crafting ? 9 : 2;
        int nonPlayer = inputCount + 1;
        if (menu.slots.size() != nonPlayer + 36) return Optional.empty();
        Container inputs = readContainer(crafting ? RobitGridFields.CRAFT_INPUTS : RobitGridFields.REPAIR_INPUTS, menu);
        Container result = readContainer(crafting ? RobitGridFields.CRAFT_RESULT : RobitGridFields.REPAIR_RESULT, menu);
        if (inputs == null || inputs.getContainerSize() != inputCount || !(result instanceof ResultContainer)) {
            return Optional.empty();
        }
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>();
        for (int i = 0; i < nonPlayer; i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null) return Optional.empty();
            if (i == resultIndex) {
                boolean resultSlot = crafting ? slot.getClass() == ResultSlot.class
                        : slot.getClass().getName().equals("net.minecraft.world.inventory.ItemCombinerMenu$2");
                if (!resultSlot || slot.container != result || slot.getContainerSlot() != resultIndex) {
                    return Optional.empty();
                }
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.CRAFTING_OUTPUT,
                        Optional.empty()));
            } else {
                boolean inputSlot = crafting ? slot.getClass() == Slot.class
                        : slot.getClass().getName().equals("net.minecraft.world.inventory.ItemCombinerMenu$1");
                int cell = crafting ? i - 1 : i;
                if (!inputSlot || slot.container != inputs || slot.getContainerSlot() != cell) return Optional.empty();
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(inputs, cell, () -> inputs.getItem(cell)))));
            }
        }
        return appendRobitPlayerSlots(menu, inventory, nonPlayer, slots, false)
                ? Optional.of(new MenuPhysicalBacking.Description(robit,
                        List.of(new MenuPhysicalBacking.Backing(inputs, inputCount, inputs::getItem)), slots, true))
                : Optional.empty();
    }

    private static boolean appendRobitPlayerSlots(AbstractContainerMenu menu, Container inventory, int first,
            List<MenuPhysicalBacking.DeclaredSlot> slots, boolean mekanism) {
        for (int i = 0; i < 36; i++) {
            Slot slot = menu.slots.get(first + i);
            int cell = (i + 9) % 36;
            Class<?> type = !mekanism ? Slot.class : i < 27 ? MainInventorySlot.class : HotBarSlot.class;
            if (slot == null || slot.getClass() != type || slot.container != inventory || slot.getContainerSlot() != cell) {
                return false;
            }
            slots.add(new MenuPhysicalBacking.DeclaredSlot(first + i, slot, InventorySlotRole.PLAYER, Optional.empty()));
        }
        return true;
    }

    private static final class RobitGridFields {
        private static final Field CRAFT_INPUTS = containerField(CraftingMenu.class, "craftSlots");
        private static final Field CRAFT_RESULT = containerField(CraftingMenu.class, "resultSlots");
        private static final Field REPAIR_INPUTS = containerField(ItemCombinerMenu.class, "inputSlots");
        private static final Field REPAIR_RESULT = containerField(ItemCombinerMenu.class, "resultSlots");
    }

    private static Field containerField(Class<?> menuClass, String name) {
        try {
            Field field = menuClass.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Missing Robit menu container " + name, failure);
        }
    }

    private static Container readContainer(Field field, AbstractContainerMenu menu) {
        try {
            return (Container) field.get(menu);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Cannot inspect Robit menu container", failure);
        }
    }

    @Override
    public boolean isWorldGridCraftOutput(MenuAdapterContext context, int slotIndex, Slot slot) {
        return slotIndex == 0 && slot.getClass() == ResultSlot.class
                && robitScreen(context.menu()) == RobitScreen.CRAFTING;
    }

    @Override
    public Optional<BooleanSupplier> captureRepairResult(MenuAdapterContext context, int slotIndex, Slot result) {
        if (slotIndex != 2 || robitScreen(context.menu()) != RobitScreen.REPAIR
                || !(context.menu() instanceof RepairRobitContainer menu) || !result.mayPickup(context.player())) {
            return Optional.empty();
        }
        Container inputs = readContainer(RobitGridFields.REPAIR_INPUTS, menu);
        ItemStack tool = inputs.getItem(0);
        ItemStack material = inputs.getItem(1);
        int spent = menu.repairItemCountCost;
        if (tool.isEmpty() || spent < 0 || spent > material.getCount()) return Optional.empty();
        ItemStack remainder = spent == 0 ? ItemStack.EMPTY : material.copyWithCount(material.getCount() - spent);
        return Optional.of(() -> inputs.getItem(0).isEmpty() && ItemStack.matches(remainder, inputs.getItem(1))
                && result.getItem().isEmpty() && menu.getCost() == 0);
    }

    @Override
    public String adapterId() {
        return ADAPTER_ID;
    }

    @Override
    public boolean exact() {
        return true;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        if (isRobitMenuFamily(context.menu().getClass())) return AdapterMatch.SUPPORTED;
        if (hasName(context.menu().getClass(), MekanismHeldChest.MENU)) {
            // A chest opened from the hand has no block: the held items' own rule takes it, once its cells are proven.
            if (MekanismHeldChest.read(context.player(), context.menu()) != null) return AdapterMatch.NO_MATCH;
            shapeFailed();
            return AdapterMatch.AMBIGUOUS;
        }
        Class<?> tileType = null;
        if (context.menu() instanceof MekanismTileContainer<?> tileMenu
                && tileMenu.getTileEntity() != null) {
            var tile = tileMenu.getTileEntity();
            tileType = tile.getClass();
            // A Laser Amplifier or a QIO Redstone Adapter has no cell that an item could go into.
            if (isMachineByItsCells(tileMenu.getClass(), tileType) && !tile.supportsUpgrades()
                    && tile.getInventorySlots(null).isEmpty()) return AdapterMatch.AMBIGUOUS;
        }
        return classifyMenuFamily(context.menu().getClass(), tileType);
    }

    @Override
    public ObservationStrategy observationStrategy() {
        return ObservationStrategy.ACTION_SCOPED_PHYSICAL;
    }

    @Override
    public boolean usesHandlerBackedView() {
        return true;
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        if (context != null && context.menu() != null && isRobitMenuFamily(context.menu().getClass())) {
            return describeRobit(context);
        }
        if (context == null || context.player() == null
                || context.player().containerMenu != context.menu()
                || match(context) != AdapterMatch.SUPPORTED
                || resolvePhysicalBlockTarget(context).isEmpty()
                || !(context.menu() instanceof MekanismTileContainer<?> menu)) return Optional.empty();
        var tile = menu.getTileEntity();
        if (isDriveArrayMenu(context)) {
            var description = describeSlots(menu, context.player().getInventory(), tile,
                    ((TileEntityQIODriveArray) tile).getDriveSlots(), false);
            return description.isPresent() ? description : shapeFailed();
        }
        if (hasName(tile.getClass(), FUSION_CONTROLLER_TILE)
                && !controlsFormedFusionReactor((TileEntityMultiblock<?>) tile)) return shapeFailed();
        List<IInventorySlot> owned = new ArrayList<>();
        if (tile.supportsUpgrades()) {
            if (tile.getComponent() == null) return shapeFailed();
            owned.add(tile.getComponent().getUpgradeSlot());
            owned.add(tile.getComponent().getUpgradeOutputSlot());
        }
        if (tile.hasInventory()) owned.addAll(tile.getInventorySlots(null));
        boolean byItsCells = isMachineByItsCells(menu.getClass(), tile.getClass());
        // Mekanism never shows a player a Logistical Sorter's or QIO Exporter's cell for what is passing through, nor the
        // Quantum Entangloporter's, which belongs to its frequency and not to the block.
        if (byItsCells) owned.removeIf(cell -> cell instanceof InternalInventorySlot
                || hasName(cell.getClass(), ENTANGLOPORTER_CELL));
        Optional<MenuPhysicalBacking.Description> description =
                describeSlots(menu, context.player().getInventory(), tile, owned, isDigitalMinerMenu(context));
        if (byItsCells && description.isPresent() && description.orElseThrow().slots().stream()
                .anyMatch(slot -> slot.role() == InventorySlotRole.UNKNOWN)) return shapeFailed();
        return description.isPresent() ? description : shapeFailed();
    }

    /** GF-WARNINGS (B48): a SUPPORTED menu with a resolved block whose slots fail the shape check is counted and warned. */
    static Optional<MenuPhysicalBacking.Description> shapeFailed() {
        RecordingGaps.bindingShapeFailed(AdapterKey.MEKANISM, "adapter:MekanismMenuAdapter.describePhysicalBacking");
        return Optional.empty();
    }

    /**
     * Menu construction's exact owner list, not a capability discovered nearby.
     *
     * <p>What this checks is identity, not class (Advisor M-4): every non-player slot
     * must be an {@code InventoryContainerSlot} whose backing cell is one of the
     * tile's own cells, by identity, and no owned cell may repeat in the tile's list.
     * The Drive Array also requires the exact native slot classes and one wrapper for
     * each indexed cell. For the other menus, the role comes from the backing class
     * hierarchy and from {@code ContainerSlotType} for an unknown class. Item and
     * count come from the real cells and the target from the tile.</p>
     */
    static Optional<MenuPhysicalBacking.Description> describeSlots(AbstractContainerMenu menu,
            Container playerInventory, Object owner, List<? extends IInventorySlot> owned, boolean digitalMiner) {
        if (owner == null || owned == null || owned.isEmpty() || owned.size() > MenuInventoryLimits.MAX_BACKING_OBJECTS
                || menu.slots.size() > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) return Optional.empty();
        boolean driveArray = hasName(owner.getClass(), QIO_DRIVE_ARRAY_TILE);
        if (driveArray && (owned.size() != DRIVE_CELLS || !isDriveArrayFamily(menu.getClass(), owner.getClass()))) {
            return Optional.empty();
        }
        List<MenuPhysicalBacking.Backing> backings = new ArrayList<>();
        IdentityHashMap<IInventorySlot, Boolean> ownedIdentities = new IdentityHashMap<>();
        for (int index = 0; index < owned.size(); index++) {
            IInventorySlot cell = owned.get(index);
            if (driveArray && (!(cell instanceof QIODriveSlot drive) || cell.getClass() != QIODriveSlot.class
                    || drive.getKey().holder() != owner || drive.getKey().driveSlot() != index)) {
                return Optional.empty();
            }
            if (cell == null || ownedIdentities.put(cell, true) != null) return Optional.empty();
            backings.add(new MenuPhysicalBacking.Backing(cell, 1, ignored -> cell.getStack()));
        }
        boolean personalStorage = isPersonalStorageTile(owner);
        var wrappedDrives = new IdentityHashMap<IInventorySlot, Boolean>();
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null) return Optional.empty();
            if (slot.container == playerInventory) {
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.PLAYER, Optional.empty()));
            } else if (slot instanceof InventoryContainerSlot inventorySlot) {
                IInventorySlot cell = inventorySlot.getInventorySlot();
                if (!ownedIdentities.containsKey(cell)) return Optional.empty();
                if (driveArray && (!isDriveWrapper(inventorySlot) || wrappedDrives.put(cell, true) != null)) {
                    return Optional.empty();
                }
                InventorySlotRole role = driveArray ? InventorySlotRole.STORAGE
                        : classifyInventorySlot(owner, digitalMiner, personalStorage, inventorySlot);
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, role,
                        Optional.of(new MenuSlotAccess(cell, 0, cell::getStack))));
            } else {
                return Optional.empty();
            }
        }
        if (driveArray && wrappedDrives.size() != DRIVE_CELLS) return Optional.empty();
        return Optional.of(new MenuPhysicalBacking.Description(owner, backings, slots, true));
    }

    @Override
    public Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(
            MenuAdapterContext context) {
        if (context == null
                || context.player() == null
                || !(context.menu() instanceof MekanismTileContainer<?> tileMenu)) {
            return Optional.empty();
        }
        var tile = tileMenu.getTileEntity();
        return MenuPhysicalBlockTarget.fromBlockEntity(
                tile,
                context.player().level(),
                context.player().level().dimension());
    }

    @Override
    public InventorySlotRole classifySlot(
            MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (context == null || slot == null) return InventorySlotRole.UNKNOWN;
        if (context.player() != null && slot.container == context.player().getInventory()) {
            return InventorySlotRole.PLAYER;
        }
        if (!(slot instanceof InventoryContainerSlot mekanismSlot)) {
            return InventorySlotRole.UNKNOWN;
        }
        if (isDriveArrayMenu(context)) {
            var tile = (TileEntityQIODriveArray) ((MekanismTileContainer<?>) context.menu()).getTileEntity();
            return isDriveWrapper(mekanismSlot)
                    && tile.getDriveSlots().stream().anyMatch(cell -> cell == mekanismSlot.getInventorySlot())
                    ? InventorySlotRole.STORAGE : InventorySlotRole.UNKNOWN;
        }
        return classifyInventorySlot(context, mekanismSlot);
    }

    @Override
    public Optional<MenuSlotAccess> resolveSlotAccess(
            MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (!(slot instanceof InventoryContainerSlot mekanismSlot)) return Optional.empty();
        IInventorySlot inventorySlot = mekanismSlot.getInventorySlot();
        return Optional.of(new MenuSlotAccess(
                inventorySlot,
                0,
                inventorySlot::getStack));
    }

    static InventorySlotRole classifyInventorySlot(
            MenuAdapterContext context, InventoryContainerSlot slot) {
        Object tile = context != null && context.menu() instanceof MekanismTileContainer<?> menu
                ? menu.getTileEntity() : null;
        return classifyInventorySlot(tile, isDigitalMinerMenu(context), isPersonalStorageMenu(context), slot);
    }

    private static InventorySlotRole classifyInventorySlot(
            Object tile, boolean digitalMinerMenu, boolean personalStorageMenu, InventoryContainerSlot slot) {
        InventorySlotRole role = classifyInventorySlot(digitalMinerMenu, personalStorageMenu, slot);
        Class<?> tileType = tile == null ? null : tile.getClass();
        // The Assemblicator's grid takes real items by hand while it isn't crafting on its own; its one plain cell takes the
        // formula. The Security Desk's two cells take the item to lock or unlock.
        if (hasName(tileType, ASSEMBLICATOR_TILE) && (role == InventorySlotRole.CRAFTING_INPUT
                || role == InventorySlotRole.UNKNOWN && slot.getInventorySlot().getClass() == BasicInventorySlot.class)) {
            return InventorySlotRole.MACHINE_INPUT;
        }
        if (hasName(tileType, SECURITY_DESK_TILE) && role == InventorySlotRole.SECURITY) return InventorySlotRole.STORAGE;
        return role == InventorySlotRole.MACHINE_OUTPUT && isTankLowerCell(tile, slot.getInventorySlot())
                ? InventorySlotRole.REAL_FLUID_CONTAINER : role;
    }

    static InventorySlotRole classifyInventorySlot(
            boolean digitalMinerMenu, InventoryContainerSlot slot) {
        return classifyInventorySlot(digitalMinerMenu, false, slot);
    }

    static InventorySlotRole classifyInventorySlot(
            boolean digitalMinerMenu, boolean personalStorageMenu, InventoryContainerSlot slot) {
        IInventorySlot backing = slot.getInventorySlot();

        // A virtual/window marker is not itself proof that the backing is
        // display-only (real upgrade custody also uses one). Only that exact
        // validated virtual backing is accepted; all others invalidate the
        // view instead of silently omitting possible custody.
        if (slot instanceof IVirtualSlot) {
            return backing instanceof UpgradeInventorySlot
                    ? InventorySlotRole.REAL_UPGRADE
                    : InventorySlotRole.UNKNOWN;
        }
        InventorySlotRole knownRole = classifyKnownBackingType(backing.getClass());
        if (knownRole != InventorySlotRole.UNKNOWN) return knownRole;

        ContainerSlotType slotType = slot.getSlotType();
        if (slotType == ContainerSlotType.INPUT) return InventorySlotRole.MACHINE_INPUT;
        if (slotType == ContainerSlotType.OUTPUT) return InventorySlotRole.MACHINE_OUTPUT;
        if (slotType == ContainerSlotType.POWER) return InventorySlotRole.MACHINE_FUEL;
        if (slotType == ContainerSlotType.VALIDITY) return InventorySlotRole.CONFIGURATION;
        if (slotType == ContainerSlotType.IGNORED) return InventorySlotRole.UNKNOWN;

        // Digital Miner uses ordinary BasicInventorySlot cells for its bounded
        // mined-item/replacement buffer. NORMAL/EXTRA remain ambiguous for
        // factories and all other machine families.
        if (digitalMinerMenu
                && backing instanceof BasicInventorySlot
                && slotType == ContainerSlotType.NORMAL) {
            return InventorySlotRole.MACHINE_BUFFER;
        }
        if (personalStorageMenu
                && backing.getClass() == BasicInventorySlot.class
                && slotType == ContainerSlotType.NORMAL) {
            return InventorySlotRole.STORAGE;
        }
        return InventorySlotRole.UNKNOWN;
    }

    static InventorySlotRole classifyKnownBackingType(Class<?> backingType) {
        if (backingType == null) return InventorySlotRole.UNKNOWN;
        if (UpgradeInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.REAL_UPGRADE;
        }
        if (SecurityInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.SECURITY;
        }
        if (FormulaicCraftingSlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.CRAFTING_INPUT;
        }
        if (InternalInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.CONFIGURATION;
        }
        if (EnergyInventorySlot.class.isAssignableFrom(backingType)
                || FuelInventorySlot.class.isAssignableFrom(backingType)
                || hasName(backingType, FUSION_FUEL_CELL)) {
            return InventorySlotRole.MACHINE_FUEL;
        }
        if (FluidInventorySlot.class.isAssignableFrom(backingType)
                || ChemicalInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.REAL_FLUID_CONTAINER;
        }
        if (OutputInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.MACHINE_OUTPUT;
        }
        if (FactoryInputInventorySlot.class.isAssignableFrom(backingType)
                || InputInventorySlot.class.isAssignableFrom(backingType)) {
            return InventorySlotRole.MACHINE_INPUT;
        }
        return InventorySlotRole.UNKNOWN;
    }

    static boolean isSupportedMenuFamily(Class<?> menuType, Class<?> tileType) {
        if (menuType == null) return false;
        if (FactoryContainer.class.isAssignableFrom(menuType)) return true;
        if (menuType == MekanismTileContainer.class && isElectricMachine(tileType)) return true;
        if (isDriveArrayFamily(menuType, tileType)) return true;
        if (menuType.getSuperclass() == MekanismTileContainer.class
                && hasName(menuType.getEnclosingClass(), BUILDER_MENU_ENCLOSING_CLASS)
                && isBuilderMenuTile(tileType)) return true;
        if (menuType.getSuperclass() == MekanismTileContainer.class
                && hasName(menuType, BUILDER_MAIN_MENU)
                && (isStandaloneGenerator(tileType) || hasName(tileType, FUSION_CONTROLLER_TILE))) return true;
        if (isMachineByItsCells(menuType, tileType)) return true;
        return MekanismTileContainer.class.isAssignableFrom(menuType)
                && !DigitalMinerConfigContainer.class.isAssignableFrom(menuType)
                && tileType != null
                && TileEntityDigitalMiner.class.isAssignableFrom(tileType);
    }

    /**
     * Whether {@code menuType} is the main screen of a Mekanism machine of one block that no other line here names. Such a
     * screen shows the machine's own cells, one slot each, and {@code describePhysicalBacking} checks that at every open and
     * click; a cell of a kind that isn't known there refuses the whole screen. The Boiler, the SPS and other structures of
     * many blocks aren't among them, nor are the screens without cells, the QIO Dashboard's and those of other mods' blocks.
     */
    public static boolean isMachineByItsCells(Class<?> menuType, Class<?> tileType) {
        return (menuType == MekanismTileContainer.class || hasName(menuType, BUILDER_MAIN_MENU)
                        || hasName(menuType, ASSEMBLICATOR_MENU))
                && isMachineOfOneBlock(tileType);
    }

    private static boolean isMachineOfOneBlock(Class<?> tileType) {
        return tileType != null && tileType.getName().startsWith(MACHINE_TILES)
                && !TileEntityMultiblock.class.isAssignableFrom(tileType)
                && !TileEntityDigitalMiner.class.isAssignableFrom(tileType)
                && !isElectricMachine(tileType) && !isBuilderMenuTile(tileType) && !hasName(tileType, QIO_DRIVE_ARRAY_TILE);
    }

    private static boolean isElectricMachine(Class<?> tileType) {
        return tileType == TileEntityEnrichmentChamber.class || tileType == TileEntityEnergizedSmelter.class
                || tileType == TileEntityCrusher.class;
    }

    static AdapterMatch classifyMenuFamily(Class<?> menuType, Class<?> tileType) {
        if (menuType == null || !MekanismContainer.class.isAssignableFrom(menuType)) {
            return AdapterMatch.NO_MATCH;
        }
        return isSupportedMenuFamily(menuType, tileType)
                ? AdapterMatch.SUPPORTED
                : AdapterMatch.AMBIGUOUS;
    }

    private static boolean isDriveArrayFamily(Class<?> menuType, Class<?> tileType) {
        return hasName(tileType, QIO_DRIVE_ARRAY_TILE)
                && menuType.getSuperclass() == MekanismTileContainer.class
                && hasName(menuType, BUILDER_MENU_ENCLOSING_CLASS + "$1")
                && hasName(menuType.getEnclosingClass(), BUILDER_MENU_ENCLOSING_CLASS);
    }

    private static boolean isDriveArrayMenu(MenuAdapterContext context) {
        return context != null && context.menu() instanceof MekanismTileContainer<?> menu
                && menu.getTileEntity() != null
                && isDriveArrayFamily(menu.getClass(), menu.getTileEntity().getClass());
    }

    private static boolean isDriveWrapper(InventoryContainerSlot slot) {
        return slot.getClass() == InventoryContainerSlot.class && slot.getSlotType() == ContainerSlotType.NORMAL;
    }

    @Override
    public Optional<BooleanSupplier> captureActionGuard(MenuAdapterContext context) {
        if (!isDriveArrayMenu(context)) return Optional.empty();
        long commandMark = CommandEntryCount.count();
        boolean startedOutsideCommand = !CommandPresence.inCommand();
        return Optional.of(() -> startedOutsideCommand && !CommandPresence.inCommand()
                && CommandEntryCount.count() == commandMark);
    }

    @Override
    public Optional<Supplier<Optional<StackTransition>>> captureStackTransition(
            MenuAdapterContext context, int clickedIndex, ClickType clickType) {
        if (!isDriveArrayMenu(context) || context.player() == null || context.player().containerMenu != context.menu()
                || (clickType != ClickType.PICKUP && clickType != ClickType.QUICK_MOVE && clickType != ClickType.THROW)
                || clickedIndex < 0 || clickedIndex >= context.menu().slots.size()) return Optional.empty();
        var menu = (MekanismTileContainer<?>) context.menu();
        var tile = (TileEntityQIODriveArray) menu.getTileEntity();
        var clicked = menu.getSlot(clickedIndex);
        Inventory inventory = context.player().getInventory();
        var cells = List.copyOf(tile.getDriveSlots());
        if (cells.size() != DRIVE_CELLS) return Optional.empty();
        int clickedDrive = clicked instanceof InventoryContainerSlot wrapped && isDriveWrapper(wrapped)
                && wrapped.getInventorySlot() instanceof QIODriveSlot drive ? drive.getKey().driveSlot() : -1;
        if (clickedDrive >= 0 && (clickedDrive >= cells.size()
                || cells.get(clickedDrive) != ((InventoryContainerSlot) clicked).getInventorySlot())) {
            return Optional.empty();
        }
        int clickedPlayerSlot = clickType == ClickType.QUICK_MOVE && clicked.container == inventory
                ? clicked.getContainerSlot() : -1;
        if (clickedDrive < 0 && (clickedPlayerSlot < 0 || clickedPlayerSlot >= inventory.getContainerSize())) {
            return Optional.empty();
        }

        ItemStack liveDrive = clickedDrive < 0 ? ItemStack.EMPTY : cells.get(clickedDrive).getStack();
        var playerBefore = new ArrayList<ItemStack>(inventory.getContainerSize());
        for (int index = 0; index < inventory.getContainerSize(); index++) {
            playerBefore.add(inventory.getItem(index).copy());
        }
        var liveDrives = cells.stream().map(QIODriveSlot::getStack).toList();
        var previous = new DriveClick(liveDrives.stream().map(ItemStack::copy).toList(), liveDrives,
                playerBefore, menu.getCarried().copy());
        // BasicInventorySlot copies the saved stack and then shrinks the original to zero.
        // Keep its live component map before ItemStack starts treating that stack as empty.
        DataComponentMap originalComponents = liveDrive.getComponents();
        return Optional.of(() -> {
            if (context.player().containerMenu != menu || menu.getSlot(clickedIndex) != clicked
                    || tile.getDriveSlots().size() != cells.size()) return Optional.empty();
            for (int index = 0; index < cells.size(); index++) {
                if (cells.get(index) != tile.getDriveSlots().get(index)) return Optional.empty();
            }
            return previous.transition(cells, inventory, menu.getCarried(),
                    clickedDrive, clickedPlayerSlot, clickType, originalComponents);
        });
    }

    private record DriveClick(List<ItemStack> drives, List<ItemStack> liveDrives,
                              List<ItemStack> player, ItemStack cursor) {
        Optional<StackTransition> transition(List<QIODriveSlot> cells, Inventory inventory, ItemStack carried,
                int clickedDrive, int clickedPlayerSlot, ClickType clickType, DataComponentMap originalComponents) {
            boolean pickup = clickType == ClickType.PICKUP;
            boolean thrown = clickType == ClickType.THROW;
            int changedDrive = -1;
            for (int index = 0; index < cells.size(); index++) {
                ItemStack old = drives.get(index);
                ItemStack current = cells.get(index).getStack();
                if (ItemStack.matches(old, current) && (old.isEmpty() || liveDrives.get(index) == current)) continue;
                if (changedDrive >= 0) return Optional.empty();
                changedDrive = index;
            }
            if (changedDrive < 0 || (clickedDrive >= 0 && changedDrive != clickedDrive)) return Optional.empty();
            int changedPlayerSlot = -1;
            if (player.size() != inventory.getContainerSize()) return Optional.empty();
            for (int index = 0; index < player.size(); index++) {
                if (ItemStack.matches(player.get(index), inventory.getItem(index))) continue;
                if (pickup || thrown || changedPlayerSlot >= 0) return Optional.empty();
                changedPlayerSlot = index;
            }
            if (!pickup && (!thrown && changedPlayerSlot < 0 || !ItemStack.matches(cursor, carried))) {
                return Optional.empty();
            }

            ItemStack oldDrive = drives.get(changedDrive);
            ItemStack newDrive = cells.get(changedDrive).getStack();
            if (clickedDrive >= 0 && isSingleDrive(oldDrive) && newDrive.isEmpty()) {
                // A thrown drive is on no cell any more. The tracker compares it with the stack that its save left.
                ItemStack received = thrown ? savedDrive(oldDrive, originalComponents)
                        : pickup ? carried : inventory.getItem(changedPlayerSlot);
                boolean receiverWasEmpty = pickup || thrown ? cursor.isEmpty()
                        : player.get(changedPlayerSlot).isEmpty();
                // A save mutates the original backing stack before the manual extraction copies it.
                // The recipient must match that very stack after the save, including all component values.
                if (receiverWasEmpty && isSingleDrive(received) && originalComponents.equals(received.getComponents())
                        && sameDriveOutsideSave(oldDrive, received, true)) {
                    return proven(PreviousCustody.DEVICE, oldDrive, received);
                }
            } else if (!thrown && oldDrive.isEmpty() && isSingleDrive(newDrive)) {
                ItemStack source = pickup ? cursor : player.get(changedPlayerSlot);
                boolean sourceEmptied = pickup ? carried.isEmpty()
                        : changedPlayerSlot == clickedPlayerSlot && inventory.getItem(changedPlayerSlot).isEmpty();
                // Mounting reconstructs metadata from the unchanged saved contents of the receiving drive.
                if (sourceEmptied && isSingleDrive(source) && sameDriveOutsideSave(source, newDrive, false)
                        && hasRecomputedMetadata(newDrive)) {
                    return proven(pickup ? PreviousCustody.CURSOR : PreviousCustody.PLAYER, source, newDrive);
                }
            }
            return Optional.empty();
        }
    }

    private static boolean isSingleDrive(ItemStack stack) {
        return stack.getCount() == 1 && stack.getItem() instanceof IQIODriveItem;
    }

    /** The drive with what its save wrote; any other change of its data makes it differ from the original stack. */
    private static ItemStack savedDrive(ItemStack previous, DataComponentMap original) {
        ItemStack saved = previous.copy();
        saved.set(MekanismDataComponents.DRIVE_METADATA, original.get(MekanismDataComponents.DRIVE_METADATA.get()));
        saved.set(MekanismDataComponents.DRIVE_CONTENTS, original.get(MekanismDataComponents.DRIVE_CONTENTS.get()));
        return saved;
    }

    private static boolean sameDriveOutsideSave(ItemStack previous, ItemStack received, boolean withdrawal) {
        ItemStack expected = previous.copy();
        expected.set(MekanismDataComponents.DRIVE_METADATA, received.get(MekanismDataComponents.DRIVE_METADATA));
        if (withdrawal) {
            expected.set(MekanismDataComponents.DRIVE_CONTENTS, received.get(MekanismDataComponents.DRIVE_CONTENTS));
        }
        return ItemStack.matches(expected, received);
    }

    private static boolean hasRecomputedMetadata(ItemStack received) {
        var contents = received.getOrDefault(MekanismDataComponents.DRIVE_CONTENTS, DriveContents.EMPTY);
        var resolved = new HashMap<HashedItem, Long>();
        for (var entry : contents.namedItemMap().object2LongEntrySet()) {
            var item = QIOGlobalItemLookup.INSTANCE.getTypeByUUID(entry.getKey());
            if (item != null) resolved.put(item, entry.getLongValue());
        }
        long count = 0L;
        for (long quantity : resolved.values()) count = Math.addExact(count, quantity);
        return new DriveMetadata(count, resolved.size()).equals(received.get(MekanismDataComponents.DRIVE_METADATA));
    }

    private static Optional<StackTransition> proven(PreviousCustody source, ItemStack previous, ItemStack received) {
        if (ItemStack.matches(previous, received)) return Optional.empty();
        return Optional.of(new StackTransition(source, InventoryItemIdentity.of(previous),
                InventoryItemIdentity.of(received)));
    }

    /**
     * Whether the block at {@code glass} is Mekanism's structural glass in the wall of the Induction Matrix or Dynamic Tank
     * that the casing at {@code machine} controls now. Glass can stand in the walls of two structures at once, and it can
     * still name an older structure of the same casing; so it has to hold the very structure that the casing has now.
     */
    public static boolean isStructuralGlassOf(Level level, BlockPos glass, BlockPos machine) {
        return level.getBlockEntity(glass) instanceof TileEntityStructuralMultiblock wall
                && hasName(wall.getClass(), STRUCTURAL_GLASS_TILE)
                && level.getBlockEntity(machine) instanceof TileEntityMultiblock<?> controller
                && isMatrixOrTank(controller) && formedContents(controller) != null
                && controller.getStructure().getController() == controller
                && wall.getStructureMap().values().stream().anyMatch(held -> held == controller.getStructure());
    }

    /** An Induction Matrix or a Dynamic Tank: a casing, port or valve of it, by exact name. */
    public static boolean isMatrixOrTank(BlockEntity tile) {
        return hasName(tile.getClass(), INDUCTION_CASING_TILE) || hasName(tile.getClass(), INDUCTION_PORT_TILE)
                || isTank(tile);
    }

    private static boolean isTank(Object tile) {
        return tile != null && (hasName(tile.getClass(), DYNAMIC_TANK_TILE) || hasName(tile.getClass(), DYNAMIC_VALVE_TILE));
    }

    /** The contents of the formed structure that {@code tile} is part of now, or null: unformed, a tile has others. */
    private static MultiblockData formedContents(TileEntityMultiblock<?> tile) {
        MultiblockData contents = tile.getStructure().getMultiblockData();
        return contents == tile.getMultiblock() ? contents : null;
    }

    /**
     * Whether {@code cell} is the lower one of the two cells of the formed Dynamic Tank that {@code tile} is part of now. A
     * player takes a container out of it, as out of any output cell, and also puts one in, to be emptied into the tank.
     */
    private static boolean isTankLowerCell(Object tile, IInventorySlot cell) {
        MultiblockData tank = isTank(tile) ? formedContents((TileEntityMultiblock<?>) tile) : null;
        if (tank == null) return false;
        List<IInventorySlot> cells = tank.getInventorySlots(null);
        return cells.size() == 2 && cells.get(1) == cell;
    }

    public static boolean isLiveDigitalMinerForward(ServerLevel level, BlockPos helperPos, BlockEntity helper,
            BlockPos ownerPos, BlockEntity owner) {
        return helper instanceof TileEntityBoundingBlock part && owner instanceof TileEntityDigitalMiner
                && !helperPos.equals(ownerPos) && !part.isRemoved() && !owner.isRemoved()
                && part.getLevel() == level && owner.getLevel() == level
                && helperPos.equals(part.getBlockPos()) && ownerPos.equals(owner.getBlockPos())
                && level.getBlockEntity(helperPos) == part && level.getBlockEntity(ownerPos) == owner
                && level.getBlockState(helperPos).getBlock() instanceof BlockBounding
                && part.canRedirectFrom(helperPos) && ownerPos.equals(part.getMainPos());
    }

    public static boolean isDigitalMinerMainMenuFor(AbstractContainerMenu menu, BlockEntity owner) {
        return owner instanceof TileEntityDigitalMiner && menu instanceof MekanismTileContainer<?> tileMenu
                && BUILDER_MAIN_MENU.equals(menu.getClass().getName()) && tileMenu.getTileEntity() == owner;
    }

    /**
     * Whether {@code menu} is a screen that Mekanism's own button packet is just opening for one of the machines with such
     * screens: the settings of a Digital Miner, the frequency of a QIO Drive Array, the stats of an Induction Matrix, a
     * tab of a Fusion Reactor, or the way back. The packet's handler must be the direct caller of the server's open, as
     * for the Robit's tabs. Mekanism Generators' packet counts for the Fusion Reactor only, and a reactor's screen only when
     * {@code from}, the screen that was left, shows the very same controller.
     */
    public static boolean isOwnButtonScreen(AbstractContainerMenu from, AbstractContainerMenu menu) {
        BlockEntity machine = machineOf(menu);
        boolean reactor = machine != null && hasName(machine.getClass(), FUSION_CONTROLLER_TILE);
        if (machine == null || reactor && machineOf(from) != machine) return false;
        if (!reactor && !(machine instanceof TileEntityDigitalMiner)
                && !hasName(machine.getClass(), QIO_DRIVE_ARRAY_TILE)
                && !hasName(machine.getClass(), INDUCTION_CASING_TILE)
                && !hasName(machine.getClass(), INDUCTION_PORT_TILE)) return false;
        return OPEN_CALLER.walk(frames -> frames.dropWhile(frame -> frame.getDeclaringClass() != ServerPlayer.class
                        || !frame.getMethodName().equals("openMenu")
                        || !frame.getDescriptor().equals(OPEN_MENU_DESCRIPTOR))
                .skip(1).findFirst()
                .filter(frame -> (TILE_BUTTON_PACKET.equals(frame.getDeclaringClass().getName())
                                || reactor && GENERATORS_TILE_BUTTON_PACKET.equals(frame.getDeclaringClass().getName()))
                        && frame.getMethodName().equals("handle")
                        && frame.getDescriptor().equals("(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V"))
                .isPresent());
    }

    private static BlockEntity machineOf(AbstractContainerMenu menu) {
        return menu instanceof MekanismTileContainer<?> screen ? screen.getTileEntity() : null;
    }

    /**
     * Whether {@code controller} controls a formed Fusion Reactor now, with that reactor's fuel cell as its only cell. It is
     * asked at the open and again at every click, so a reactor that was taken apart in between counts no more.
     */
    private static boolean controlsFormedFusionReactor(TileEntityMultiblock<?> controller) {
        MultiblockData reactor = formedContents(controller);
        if (reactor == null || controller.getStructure().getController() != controller) return false;
        List<IInventorySlot> cells = reactor.getInventorySlots(null);
        return cells.size() == 1 && hasName(cells.getFirst().getClass(), FUSION_FUEL_CELL);
    }

    private static boolean isDigitalMinerMenu(MenuAdapterContext context) {
        return context != null
                && context.menu() instanceof MekanismTileContainer<?> tileMenu
                && !(context.menu() instanceof DigitalMinerConfigContainer)
                && tileMenu.getTileEntity() instanceof TileEntityDigitalMiner;
    }

    private static boolean isPersonalStorageMenu(MenuAdapterContext context) {
        return context != null
                && context.menu() instanceof MekanismTileContainer<?> tileMenu
                && isPersonalStorageTile(tileMenu.getTileEntity());
    }

    static boolean isPersonalStorageTile(Object tile) {
        if (tile == null) return false;
        String tileName = tile.getClass().getName();
        return PERSONAL_CHEST_TILE.equals(tileName) || PERSONAL_BARREL_TILE.equals(tileName);
    }

    /** Exactly the seven builder-menu tiles, by binary name (no subclass, no other tile). */
    private static boolean isBuilderMenuTile(Class<?> tileType) {
        if (tileType == null) return false;
        return switch (tileType.getName()) {
            case PERSONAL_CHEST_TILE,
                    PERSONAL_BARREL_TILE,
                    DYNAMIC_TANK_TILE,
                    DYNAMIC_VALVE_TILE,
                    INDUCTION_CASING_TILE,
                    INDUCTION_PORT_TILE,
                    "mekanism.common.tile.multiblock.TileEntityThermalEvaporationController" -> true;
            default -> false;
        };
    }

    /** Generators is optional even when Mekanism is installed. Match only its exact standalone tile names. */
    private static boolean isStandaloneGenerator(Class<?> tileType) {
        if (tileType == null) return false;
        return switch (tileType.getName()) {
            case "mekanism.generators.common.tile.TileEntityHeatGenerator",
                    "mekanism.generators.common.tile.TileEntityBioGenerator",
                    "mekanism.generators.common.tile.TileEntityGasGenerator",
                    "mekanism.generators.common.tile.TileEntitySolarGenerator",
                    "mekanism.generators.common.tile.TileEntityAdvancedSolarGenerator",
                    "mekanism.generators.common.tile.TileEntityWindGenerator" -> true;
            default -> false;
        };
    }

    private static boolean hasName(Class<?> type, String name) {
        return type != null && name.equals(type.getName());
    }
}
