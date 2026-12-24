package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import appeng.api.ids.AEComponents;
import appeng.api.inventories.ISegmentedInventory;
import appeng.api.inventories.InternalInventory;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.api.upgrades.IUpgradeableObject;
import appeng.blockentity.AEBaseInvBlockEntity;
import appeng.blockentity.crafting.MolecularAssemblerBlockEntity;
import appeng.blockentity.crafting.PatternProviderBlockEntity;
import appeng.blockentity.misc.CellWorkbenchBlockEntity;
import appeng.blockentity.misc.InscriberBlockEntity;
import appeng.blockentity.misc.InterfaceBlockEntity;
import appeng.blockentity.misc.VibrationChamberBlockEntity;
import appeng.blockentity.networking.WirelessAccessPointBlockEntity;
import appeng.blockentity.spatial.SpatialIOPortBlockEntity;
import appeng.blockentity.storage.DriveBlockEntity;
import appeng.blockentity.storage.IOPortBlockEntity;
import appeng.blockentity.storage.MEChestBlockEntity;
import appeng.blockentity.storage.SkyChestBlockEntity;
import appeng.helpers.InterfaceLogicHost;
import appeng.helpers.externalstorage.GenericStackInv;
import appeng.helpers.patternprovider.PatternProviderLogicHost;
import appeng.menu.AEBaseMenu;
import appeng.menu.SlotSemantic;
import appeng.menu.SlotSemantics;
import appeng.menu.implementations.CellWorkbenchMenu;
import appeng.menu.implementations.CondenserMenu;
import appeng.menu.implementations.DriveMenu;
import appeng.menu.implementations.FormationPlaneMenu;
import appeng.menu.implementations.IOBusMenu;
import appeng.menu.implementations.IOPortMenu;
import appeng.menu.implementations.InscriberMenu;
import appeng.menu.implementations.InterfaceMenu;
import appeng.menu.implementations.MEChestMenu;
import appeng.menu.implementations.MolecularAssemblerMenu;
import appeng.menu.implementations.PatternProviderMenu;
import appeng.menu.implementations.QNBMenu;
import appeng.menu.implementations.SkyChestMenu;
import appeng.menu.implementations.SpatialIOPortMenu;
import appeng.menu.implementations.StorageBusMenu;
import appeng.menu.implementations.VibrationChamberMenu;
import appeng.menu.implementations.WirelessAccessPointMenu;
import appeng.menu.slot.AppEngSlot;
import appeng.menu.slot.CellPartitionSlot;
import appeng.menu.slot.FakeSlot;
import appeng.menu.slot.MolecularAssemblerPatternSlot;
import appeng.menu.slot.OptionalRestrictedInputSlot;
import appeng.menu.slot.OutputSlot;
import appeng.menu.slot.RestrictedInputSlot;
import appeng.parts.AEBasePart;
import appeng.parts.crafting.PatternProviderPart;
import appeng.parts.misc.InterfacePart;
import appeng.util.ConfigMenuInventory;
import appeng.util.inv.AppEngInternalInventory;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MachineMenuProof.Kind;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MachineMenuProof.Owned;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MachineMenuProof.Semantic;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MachineMenuProof.View;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Physical click backing for the Interface, Pattern Provider, ME Drive, ME Chest, Sky Chest, IO Port,
 * Inscriber, Condenser, Vibration Chamber, Molecular Assembler, Quantum Network Bridge,
 * Spatial IO Port, Cell Workbench, Wireless Access Point, import and export buses, Storage Bus, and Formation Plane
 * screens. The tracker admits only AE2's own Interface, ME Drive and ME Chest cell screens, and the Inscriber, IO Port,
 * Molecular Assembler, Vibration Chamber, Sky Chest, Spatial IO Port, Cell Workbench, Wireless Access Point and
 * Pattern Provider, each proven whole below; only a Pattern Provider may show other mods' cells beside its own.
 * The Condenser stays out: its input cell destroys the item inside the click and always reads
 * empty, and the same click can fill its output, so what the player moved can't be read from its cells.
 *
 * <p>{@link Ae2MachineMenuProof} checks custody. This adapter maps each physical slot to its
 * inventory (or the config wrapper's delegate) and the container slot index. Ae2MachineMenuProofTest
 * pins that mapping on the comment-stripped source: the open-menu check comes first, each backed
 * slot's identity and container slot index, and the exact slot-semantic table, so a change to any of
 * them fails the test. An unplaceable slot suppresses the description and counts one shape warning per
 * site (GF-WARNINGS (B48)). Filters, toolbox cells and non-item resources supply no device custody; the
 * toolbox cells are the player's own, inside the network tool named by {@link #shownPlayerContainerSlot}.
 * Part screens use the cable bus block as the target. Partial inventories fail the shared physical backing
 * validation.
 */
public final class Ae2MachineMenuAdapter implements MenuTransactionAdapter {
    public static final String ID = "ae2machine-19-physical";
    /** The ME Chest's screen shows only this cell of its two-cell inventory; cell 0 is its automation input. */
    private static final int CHEST_CELL = 1;
    /** The Cell Workbench shows this many cells for the cards of the storage cell lying in it. */
    private static final int WORKBENCH_CARDS = 8;
    /** The Wireless Access Point's screen links a terminal in two cells of its own: one in, one out. */
    private static final int LINK_CELLS = 2;

    @Override
    public String adapterId() {
        return ID;
    }

    @Override
    public boolean exact() {
        return true;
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
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        var menu = context.menu();
        return menu instanceof InterfaceMenu
                || menu instanceof PatternProviderMenu
                || menu instanceof DriveMenu
                || menu instanceof MEChestMenu
                || menu instanceof SkyChestMenu
                || menu instanceof IOPortMenu
                || menu instanceof InscriberMenu
                || menu instanceof CondenserMenu
                || menu instanceof VibrationChamberMenu
                || menu instanceof MolecularAssemblerMenu
                || menu instanceof QNBMenu
                || menu instanceof SpatialIOPortMenu
                || menu instanceof CellWorkbenchMenu
                || menu instanceof WirelessAccessPointMenu
                || menu instanceof IOBusMenu
                || menu instanceof StorageBusMenu
                || menu instanceof FormationPlaneMenu
                ? AdapterMatch.SUPPORTED : AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        if (!Ae2MachineMenuProof.isOwnOpenMenu(context)
                || match(context) != AdapterMatch.SUPPORTED
                || resolvePhysicalBlockTarget(context).isEmpty()
                || !(context.menu() instanceof AEBaseMenu menu)) return Optional.empty();

        Object host = menu.getTarget();
        BlockEntity blockEntity = hostBlockEntity(menu);
        if (blockEntity == null) return Optional.empty();
        List<Owned> owned = ownedInventories(host);
        List<View> views = new ArrayList<>();
        Container playerInventory = context.player().getInventory();
        for (Slot slot : menu.slots) {
            views.add(view(menu, slot, playerInventory, owned));
        }
        Class<?> screen = menu.getClass();
        if (screen == InterfaceMenu.class && !proveInterfaceCells((InterfaceMenu) menu, context, host, views)
                || screen == DriveMenu.class && !proveDriveCells(host, views)
                || screen == MEChestMenu.class && !proveChestCell(host, owned, views)
                || screen == CellWorkbenchMenu.class && !proveWorkbenchCell(menu, host, owned, views)
                || screen == WirelessAccessPointMenu.class && !proveBoosterCell(menu, host, views)
                || screen == PatternProviderMenu.class && !proveProviderCells(menu, host, owned, views)
                || machineBlock(screen) != null && !proveMachineCells(screen, host, views)) {
            return shapeFailed();
        }
        var description = Ae2MachineMenuProof.describe(blockEntity, owned, views);
        return description.isPresent() ? description : shapeFailed();
    }

    /** GF-WARNINGS (B48): a supported menu with a resolved block whose slots fail the proof is counted and warned. */
    static Optional<MenuPhysicalBacking.Description> shapeFailed() {
        RecordingGaps.bindingShapeFailed(AdapterKey.AE2, "adapter:Ae2MachineMenuAdapter.describePhysicalBacking");
        return Optional.empty();
    }

    @Override
    public Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(MenuAdapterContext context) {
        if (context == null || context.player() == null || !(context.menu() instanceof AEBaseMenu menu)) {
            return Optional.empty();
        }
        BlockEntity blockEntity = hostBlockEntity(menu);
        return MenuPhysicalBlockTarget.fromBlockEntity(
                blockEntity, context.player().level(), context.player().level().dimension());
    }

    /**
     * AE2 shows the first network tool the player carries as toolbox cells beside an Interface, and locks the tool's
     * own inventory slot, the only slot these screens lock. The cells live in the tool's CONTAINER component.
     */
    @Override
    public int shownPlayerContainerSlot(MenuAdapterContext context) {
        if (context == null || context.player() == null || !(context.menu() instanceof AEBaseMenu menu)) return -1;
        int size = context.player().getInventory().getContainerSize();
        for (int slot = 0; slot < size; slot++) {
            if (menu.isPlayerInventorySlotLocked(slot)) return slot;
        }
        return -1;
    }

    /**
     * An Interface's stock cells and a Pattern Provider's return cells hold fluids beside items; their own screens pour
     * them into a container and out of one.
     */
    @Override
    public Map<Object, Long> heldFluids(MenuAdapterContext context) {
        GenericStackInv stock = context == null ? null : shownStacks(context.menu());
        if (stock == null) return Map.of();
        Map<Object, Long> held = new HashMap<>();
        for (int cell = 0; cell < stock.size(); cell++) {
            GenericStack stack = stock.getStack(cell);
            if (stack == null || stack.amount() <= 0L || stack.what() instanceof AEItemKey) continue;
            held.merge(stack.what(), stack.amount(), Long::sum);
        }
        return held;
    }

    private static GenericStackInv shownStacks(AbstractContainerMenu menu) {
        if (menu instanceof InterfaceMenu screen) return screen.getHost().getInterfaceLogic().getStorage();
        return menu instanceof PatternProviderMenu screen ? screen.getReturnInv() : null;
    }

    @Override
    public Map<Object, Long> containedFluids(ItemStack container) {
        return Ae2MenuAdapter.fluidsIn(container);
    }

    /**
     * The proven cells beside the block's own in which AE2 changes an item: a card is written into the storage cell lying
     * in a Cell Workbench, and a terminal is linked and moved on in the open screen of a Wireless Access Point.
     */
    @Override
    public Optional<OwnCells> ownCells(MenuAdapterContext context) {
        if (context == null || !(context.menu() instanceof AEBaseMenu menu)) return Optional.empty();
        List<OwnCells.Cell> cells = new ArrayList<>();
        for (Slot slot : menu.slots) {
            boolean beside = menu.getClass() == CellWorkbenchMenu.class
                    ? slot.getClass() == OptionalRestrictedInputSlot.class
                    : menu.getClass() == WirelessAccessPointMenu.class && isLinkCell(menu, slot);
            if (beside) cells.add(new OwnCells.Cell(shownBy(slot), slot.getContainerSlot(), slot::getItem));
        }
        return cells.isEmpty() ? Optional.empty() : Optional.of(new OwnCells(cells, null));
    }

    /** A Wireless Access Point's screen drops what still lies in its two link cells at the player's feet. */
    @Override
    public List<ItemStack> handedBackOnClose(MenuAdapterContext context) {
        if (context == null || context.menu() == null || context.menu().getClass() != WirelessAccessPointMenu.class) {
            return List.of();
        }
        AEBaseMenu menu = (AEBaseMenu) context.menu();
        List<ItemStack> left = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (isLinkCell(menu, slot) && !slot.getItem().isEmpty()) left.add(slot.getItem().copy());
        }
        return left;
    }

    /** A Cell Workbench writes its filters into the storage cell lying there, as this one part of the cell's data. */
    @Override
    public Optional<ItemStack> withoutFilters(MenuAdapterContext context) {
        if (context == null || context.menu() == null || context.menu().getClass() != CellWorkbenchMenu.class
                || !(((AEBaseMenu) context.menu()).getTarget() instanceof CellWorkbenchBlockEntity workbench)) {
            return Optional.empty();
        }
        ItemStack cell = workbench.getSubInventory(ISegmentedInventory.CELLS).getStackInSlot(0).copy();
        cell.remove(AEComponents.STORAGE_CELL_CONFIG_INV);
        return cell.isEmpty() ? Optional.empty() : Optional.of(cell);
    }

    private static boolean isLinkCell(AEBaseMenu menu, Slot slot) {
        SlotSemantic meaning = menu.getSlotSemantic(slot);
        return meaning == SlotSemantics.MACHINE_INPUT || meaning == SlotSemantics.MACHINE_OUTPUT;
    }

    private static BlockEntity hostBlockEntity(AEBaseMenu menu) {
        Object host = menu.getTarget();
        if (host instanceof BlockEntity blockEntity) return blockEntity;
        if (host instanceof AEBasePart part) return part.getBlockEntity();
        if (host instanceof PatternProviderLogicHost provider) return provider.getBlockEntity();
        if (host instanceof InterfaceLogicHost interfaceHost) return interfaceHost.getBlockEntity();
        return null;
    }

    private static List<Owned> ownedInventories(Object host) {
        List<Owned> owned = new ArrayList<>();
        if (host instanceof AEBaseInvBlockEntity blockEntity) add(owned, blockEntity.getInternalInventory());
        if (host instanceof ISegmentedInventory segmented) {
            add(owned, segmented.getSubInventory(ISegmentedInventory.STORAGE));
            add(owned, segmented.getSubInventory(ISegmentedInventory.CELLS));
            add(owned, segmented.getSubInventory(ISegmentedInventory.UPGRADES));
        }
        if (host instanceof MolecularAssemblerBlockEntity assembler) {
            add(owned, assembler.getSubInventory(MolecularAssemblerBlockEntity.INV_MAIN));
        }
        if (host instanceof IUpgradeableObject upgradeable) add(owned, upgradeable.getUpgrades());
        if (host instanceof PatternProviderLogicHost provider) {
            var logic = provider.getLogic();
            add(owned, logic.getPatternInv());
            add(owned, logic.getReturnInv());
            add(owned, importCards(logic));
        }
        if (host instanceof InterfaceLogicHost interfaceHost) add(owned, interfaceHost.getInterfaceLogic().getStorage());
        return owned;
    }

    private static void add(List<Owned> owned, InternalInventory inventory) {
        if (inventory != null && !hasIdentity(owned, inventory)) {
            owned.add(new Owned(inventory, inventory.size(), inventory::getStackInSlot));
        }
    }

    private static void add(List<Owned> owned, GenericStackInv inventory) {
        if (inventory != null && !hasIdentity(owned, inventory)) {
            owned.add(new Owned(inventory, inventory.size(), index -> itemAt(inventory, index)));
        }
    }

    private static ItemStack itemAt(GenericStackInv inventory, int index) {
        GenericStack stack = inventory.getStack(index);
        if (stack == null || !(stack.what() instanceof AEItemKey key)) return ItemStack.EMPTY;
        return key.toStack((int) Math.min(stack.amount(), Integer.MAX_VALUE));
    }

    private static boolean hasIdentity(List<Owned> owned, Object identity) {
        return owned.stream().anyMatch(entry -> entry.identity() == identity);
    }

    private static View view(AEBaseMenu menu, Slot slot, Container playerInventory, List<Owned> owned) {
        if (slot != null && slot.container == playerInventory) return nonCustody(slot, Kind.PLAYER);
        if (slot instanceof FakeSlot) return nonCustody(slot, Kind.FILTER);
        if (slot instanceof AppEngSlot s) {
            InternalInventory inventory = s.getInventory();
            Object identity = inventory instanceof ConfigMenuInventory wrapper ? wrapper.getDelegate() : inventory;
            SlotSemantic semantic = menu.getSlotSemantic(slot);
            if (hasIdentity(owned, identity)) {
                return new View(slot, Kind.BACKED, identity, s.getContainerSlot(), semantic(semantic));
            }
            if (semantic == SlotSemantics.TOOLBOX) return nonCustody(slot, Kind.TOOLBOX);
        }
        return nonCustody(slot, Kind.OTHER);
    }

    private static View nonCustody(Slot slot, Kind kind) {
        return new View(slot, kind, null, -1, null);
    }

    private static boolean proveInterfaceCells(
            InterfaceMenu menu, MenuAdapterContext context, Object host, List<View> views) {
        if (menu.getHost() != host || menu.getPlayer() != context.player()
                || !(host instanceof InterfaceLogicHost interfaceHost)) return false;
        if (host.getClass() == InterfacePart.class) {
            if (!inItsCable((InterfacePart) host)) return false;
        } else if (host.getClass() != InterfaceBlockEntity.class) {
            return false;
        }
        var logic = interfaceHost.getInterfaceLogic();
        var stock = logic.getStorage();
        var config = logic.getConfig();
        InternalInventory upgrades = interfaceHost.getUpgrades();
        if (stock == null || config == null || upgrades == null || stock == config || stock.size() < 1
                || stock.size() > views.size() || config.size() > views.size()) return false;
        boolean[] stockCells = new boolean[stock.size()];
        boolean[] ghostCells = new boolean[config.size()];
        boolean[] upgradeCells = new boolean[upgrades.size()];
        int witnessedStock = 0;
        int witnessedGhosts = 0;
        int witnessedUpgrades = 0;
        for (View view : views) {
            Slot slot = view.slot();
            if (view.semantic() == Semantic.STORAGE) {
                int cell = view.index();
                if (slot.getClass() != AppEngSlot.class || view.inventory() != stock
                        || cell < 0 || cell >= stockCells.length || stockCells[cell]) return false;
                stockCells[cell] = true;
                witnessedStock++;
            } else if (view.kind() == Kind.FILTER) {
                if (slot.getClass() != FakeSlot.class || menu.getSlotSemantic(slot) != SlotSemantics.CONFIG
                        || !(((FakeSlot) slot).getInventory() instanceof ConfigMenuInventory wrapper)
                        || wrapper.getDelegate() != config) return false;
                int cell = ((FakeSlot) slot).getContainerSlot();
                if (cell < 0 || cell >= ghostCells.length || ghostCells[cell]) return false;
                ghostCells[cell] = true;
                witnessedGhosts++;
            } else if (view.semantic() == Semantic.UPGRADE) {
                if (!claimCell(view, upgrades, upgradeCells)) return false;
                witnessedUpgrades++;
            } else if (view.kind() != Kind.PLAYER && view.kind() != Kind.TOOLBOX) {
                return false;
            }
        }
        return witnessedStock == stockCells.length && witnessedGhosts == ghostCells.length
                && witnessedUpgrades == upgradeCells.length;
    }

    private static boolean inItsCable(AEBasePart part) {
        return part.getHost() != null && part.getHost().getPart(part.getSide()) == part;
    }

    /** AE2's own ME Drive: each of its cells is shown once, beside only the player's slots. */
    private static boolean proveDriveCells(Object host, List<View> views) {
        if (host.getClass() != DriveBlockEntity.class) return false;
        InternalInventory cells = ((DriveBlockEntity) host).getInternalInventory();
        return cells != null && proveOnlyCells(views, cells, new boolean[cells.size()]) == cells.size();
    }

    /**
     * AE2's own ME Chest: its screen shows the storage cell alone. The backing is that one cell, read from the live
     * inventory, so the automation input beside it is neither shown nor read.
     */
    private static boolean proveChestCell(Object host, List<Owned> owned, List<View> views) {
        if (host.getClass() != MEChestBlockEntity.class) return false;
        InternalInventory cells = ((MEChestBlockEntity) host).getInternalInventory();
        boolean[] shown = new boolean[CHEST_CELL + 1];
        if (cells == null || cells.size() != shown.length
                || proveOnlyCells(views, cells, shown) != 1 || !shown[CHEST_CELL]) return false;
        views.replaceAll(view -> view.semantic() == Semantic.STORAGE_CELL
                ? new View(view.slot(), view.kind(), cells, 0, view.semantic()) : view);
        owned.clear();
        owned.add(new Owned(cells, 1, ignored -> cells.getStackInSlot(CHEST_CELL)));
        return true;
    }

    /** What the slot of one machine cell must be: AE2's own slot class and the meaning AE2 gives it. */
    private record CellSlot(Class<?> slot, Semantic semantic) {}

    /** The one block each of these screens belongs to; null for every other screen. */
    private static Class<?> machineBlock(Class<?> screen) {
        if (screen == InscriberMenu.class) return InscriberBlockEntity.class;
        if (screen == IOPortMenu.class) return IOPortBlockEntity.class;
        if (screen == MolecularAssemblerMenu.class) return MolecularAssemblerBlockEntity.class;
        if (screen == VibrationChamberMenu.class) return VibrationChamberBlockEntity.class;
        if (screen == SkyChestMenu.class) return SkyChestBlockEntity.class;
        if (screen == SpatialIOPortMenu.class) return SpatialIOPortBlockEntity.class;
        return null;
    }

    /** AE2 19.2.20's own layout of these screens; null for a cell that layout does not have. */
    private static CellSlot machineCell(Class<?> screen, int cell) {
        if (screen == InscriberMenu.class) {
            return switch (cell) {
                case 0 -> new CellSlot(AppEngSlot.class, Semantic.INSCRIBER_PLATE_TOP);
                case 1 -> new CellSlot(AppEngSlot.class, Semantic.INSCRIBER_PLATE_BOTTOM);
                case 2 -> new CellSlot(AppEngSlot.class, Semantic.MACHINE_INPUT);
                case 3 -> new CellSlot(OutputSlot.class, Semantic.MACHINE_OUTPUT);
                default -> null;
            };
        }
        if (screen == IOPortMenu.class) return cell < 12 ? inputOrOutput(cell < 6) : null;
        if (screen == MolecularAssemblerMenu.class) {
            if (cell < 9) return new CellSlot(MolecularAssemblerPatternSlot.class, Semantic.MACHINE_CRAFTING_GRID);
            if (cell == 9) return inputOrOutput(false);
            return cell == 10 ? new CellSlot(RestrictedInputSlot.class, Semantic.ENCODED_PATTERN) : null;
        }
        if (screen == VibrationChamberMenu.class) return cell == 0 ? inputOrOutput(true) : null;
        if (screen == SkyChestMenu.class) return cell < 36 ? new CellSlot(AppEngSlot.class, Semantic.STORAGE) : null;
        return screen == SpatialIOPortMenu.class && cell < 2 ? inputOrOutput(cell == 0) : null;
    }

    private static CellSlot inputOrOutput(boolean input) {
        return input ? new CellSlot(RestrictedInputSlot.class, Semantic.MACHINE_INPUT)
                : new CellSlot(OutputSlot.class, Semantic.MACHINE_OUTPUT);
    }

    /**
     * AE2's own machine and chest blocks: exactly that block, every cell of its item store in its own slot once, every
     * upgrade card cell once, and beside them only the player's slots and the network tool's.
     */
    private static boolean proveMachineCells(Class<?> screen, Object host, List<View> views) {
        if (host.getClass() != machineBlock(screen)) return false;
        InternalInventory cells = ((AEBaseInvBlockEntity) host).getInternalInventory();
        InternalInventory upgrades = host instanceof IUpgradeableObject upgradeable ? upgradeable.getUpgrades() : null;
        if (cells == null || cells == upgrades || cells.size() < 1) return false;
        boolean[] shown = new boolean[cells.size()];
        boolean[] cards = new boolean[upgrades == null ? 0 : upgrades.size()];
        int witnessed = 0;
        int witnessedCards = 0;
        for (View view : views) {
            if (view.semantic() == Semantic.UPGRADE) {
                if (!claimCell(view, upgrades, cards)) return false;
                witnessedCards++;
            } else if (view.inventory() != null) {
                int cell = view.index();
                if (view.inventory() != cells || cell < 0 || cell >= shown.length || shown[cell]) return false;
                CellSlot expected = machineCell(screen, cell);
                if (expected == null || view.slot().getClass() != expected.slot()
                        || view.semantic() != expected.semantic()) return false;
                shown[cell] = true;
                witnessed++;
            } else if (view.kind() != Kind.PLAYER && (view.kind() != Kind.TOOLBOX || upgrades == null)) {
                return false;
            }
        }
        return witnessed == shown.length && witnessedCards == cards.length;
    }

    /**
     * AE2's own Cell Workbench: the one storage cell it holds. Beside it are its filters, which show copies, and the
     * cells for that storage cell's own cards. Those belong to the item lying there, not to the block; a card moved there
     * changes the item, so the tracker reads them through {@link #ownCells}.
     */
    private static boolean proveWorkbenchCell(AEBaseMenu menu, Object host, List<Owned> owned, List<View> views) {
        if (host.getClass() != CellWorkbenchBlockEntity.class) return false;
        CellWorkbenchBlockEntity workbench = (CellWorkbenchBlockEntity) host;
        InternalInventory cells = workbench.getSubInventory(ISegmentedInventory.CELLS);
        GenericStackInv filters = workbench.getConfig();
        if (cells == null || cells.size() != 1 || filters == null) return false;
        boolean[] cell = new boolean[1];
        boolean[] filterCells = new boolean[filters.size()];
        boolean[] cardCells = new boolean[WORKBENCH_CARDS];
        Object cards = null;
        for (int i = 0; i < views.size(); i++) {
            View view = views.get(i);
            if (view.semantic() == Semantic.STORAGE_CELL) {
                if (!claimCell(view, cells, cell)) return false;
            } else if (view.kind() == Kind.FILTER) {
                if (!claimShown(menu, view.slot(), CellPartitionSlot.class, SlotSemantics.CONFIG,
                        filters, filterCells)) return false;
            } else if (view.kind() == Kind.OTHER) {
                if (cards == null) cards = shownBy(view.slot());
                if (!claimShown(menu, view.slot(), OptionalRestrictedInputSlot.class, SlotSemantics.UPGRADE,
                        cards, cardCells)) return false;
                views.set(i, nonCustody(view.slot(), Kind.BESIDE));
            } else if (view.kind() != Kind.PLAYER && view.kind() != Kind.TOOLBOX) {
                return false;
            }
        }
        // With no storage cell in it, the block's card store has no cell at all, so only its item store is named.
        owned.clear();
        add(owned, cells);
        return allShown(cell) && allShown(filterCells) && allShown(cardCells);
    }

    /**
     * AE2's own Wireless Access Point: its booster cell. The two cells beside it belong to the open screen, which links
     * a terminal there and gives back what still lies in them when it closes ({@link #handedBackOnClose}), so they are
     * never the block's own store.
     */
    private static boolean proveBoosterCell(AEBaseMenu menu, Object host, List<View> views) {
        if (host.getClass() != WirelessAccessPointBlockEntity.class) return false;
        InternalInventory boosters = ((WirelessAccessPointBlockEntity) host).getInternalInventory();
        if (boosters == null || boosters.size() != 1) return false;
        boolean[] booster = new boolean[1];
        boolean[] linkCells = new boolean[LINK_CELLS];
        Object links = null;
        for (int i = 0; i < views.size(); i++) {
            View view = views.get(i);
            if (view.semantic() == Semantic.STORAGE) {
                if (!claimCell(view, boosters, booster)) return false;
            } else if (view.kind() == Kind.OTHER) {
                if (links == null) links = shownBy(view.slot());
                boolean in = view.slot().getContainerSlot() == 0;
                if (!(links instanceof AppEngInternalInventory own) || own.getHost() != menu || own.size() != LINK_CELLS
                        || !claimShown(menu, view.slot(), in ? RestrictedInputSlot.class : OutputSlot.class,
                                in ? SlotSemantics.MACHINE_INPUT : SlotSemantics.MACHINE_OUTPUT, links, linkCells)) {
                    return false;
                }
                views.set(i, nonCustody(view.slot(), Kind.BESIDE));
            } else if (view.kind() != Kind.PLAYER) {
                return false;
            }
        }
        return allShown(booster) && allShown(linkCells);
    }

    /**
     * AE2's own Pattern Provider, the block or the cable part: every pattern cell and every return cell once, in AE2's
     * own slots. Other mods add cells to this screen. Those of a card store that is proven the provider's are read as
     * its upgrade cards. Any other is no cell of the provider: nothing is read from it, so a click that moves an item
     * there is counted and writes no row, and the provider's own cells stay tracked.
     */
    private static boolean proveProviderCells(AEBaseMenu menu, Object host, List<Owned> owned, List<View> views) {
        if (host.getClass() == PatternProviderPart.class) {
            if (!inItsCable((PatternProviderPart) host)) return false;
        } else if (host.getClass() != PatternProviderBlockEntity.class) {
            return false;
        }
        var logic = ((PatternProviderLogicHost) host).getLogic();
        InternalInventory patterns = logic.getPatternInv();
        GenericStackInv returned = logic.getReturnInv();
        if (patterns == null || returned == null || patterns.size() < 1 || returned.size() < 1) return false;
        boolean[] patternCells = new boolean[patterns.size()];
        boolean[] returnCells = new boolean[returned.size()];
        for (int i = 0; i < views.size(); i++) {
            View view = views.get(i);
            if (view.kind() == Kind.PLAYER || view.kind() == Kind.TOOLBOX) continue;
            boolean known = view.inventory() != null;
            if (view.inventory() == patterns) {
                known = view.semantic() == Semantic.ENCODED_PATTERN && claimCell(view, patterns, patternCells);
            } else if (view.inventory() == returned) {
                known = claimShown(menu, view.slot(), AppEngSlot.class, SlotSemantics.STORAGE, returned, returnCells);
            }
            if (!known) views.set(i, nonCustody(view.slot(), Kind.BESIDE));
        }
        if (!allShown(patternCells) || !allShown(returnCells)) return false;
        owned.clear();
        add(owned, patterns);
        add(owned, returned);
        // Applied Flux makes the provider an upgradeable object of AE2's own kind, with one card cell.
        claimCards(host instanceof IUpgradeableObject upgradeable ? upgradeable.getUpgrades() : null, owned, views);
        claimCards(importCards(logic), owned, views);
        return true;
    }

    /** Cards the provider itself names as its own, when each cell is shown once in AE2's card slot; else no cell of it. */
    private static void claimCards(InternalInventory cards, List<Owned> owned, List<View> views) {
        if (cards == null || cards.size() < 1) return;
        boolean[] shown = new boolean[cards.size()];
        boolean exact = true;
        for (View view : views) {
            if (view.inventory() == cards) exact &= claimCell(view, cards, shown);
        }
        boolean proven = exact && allShown(shown);
        views.replaceAll(view -> view.inventory() != cards ? view : proven
                ? new View(view.slot(), view.kind(), cards, view.index(), Semantic.UPGRADE)
                : nonCustody(view.slot(), Kind.BESIDE));
        if (proven) add(owned, cards);
    }

    /** The cell AE2 Helpers adds to a provider for its import card, by that mod's own accessor; null without the mod. */
    private static InternalInventory importCards(Object logic) {
        try {
            return logic.getClass().getMethod("ae2helpers$getUpgradeInventory").invoke(logic)
                    instanceof InternalInventory cards ? cards : null;
        } catch (ReflectiveOperationException absent) {
            return null;
        }
    }

    /** Exactly this slot class and AE2 meaning over this inventory, for a cell no other slot shows. */
    private static boolean claimShown(
            AEBaseMenu menu, Slot slot, Class<?> type, SlotSemantic semantic, Object inventory, boolean[] shown) {
        int cell = slot.getContainerSlot();
        if (slot.getClass() != type || menu.getSlotSemantic(slot) != semantic
                || inventory == null || shownBy(slot) != inventory
                || cell < 0 || cell >= shown.length || shown[cell]) return false;
        shown[cell] = true;
        return true;
    }

    private static Object shownBy(Slot slot) {
        if (!(slot instanceof AppEngSlot cell)) return null;
        return cell.getInventory() instanceof ConfigMenuInventory wrapper ? wrapper.getDelegate() : cell.getInventory();
    }

    private static boolean allShown(boolean[] shown) {
        for (boolean cell : shown) {
            if (!cell) return false;
        }
        return true;
    }

    /** How many distinct storage cells are shown, or -1 when any other slot than the player's is beside them. */
    private static int proveOnlyCells(List<View> views, InternalInventory cells, boolean[] shown) {
        int count = 0;
        for (View view : views) {
            if (view.semantic() == Semantic.STORAGE_CELL) {
                if (!claimCell(view, cells, shown)) return -1;
                count++;
            } else if (view.kind() != Kind.PLAYER) {
                return -1;
            }
        }
        return count;
    }

    /** One of AE2's own restricted slots over exactly this inventory, for a cell no other slot shows. */
    private static boolean claimCell(View view, InternalInventory inventory, boolean[] shown) {
        int cell = view.index();
        if (view.slot().getClass() != RestrictedInputSlot.class || view.inventory() != inventory
                || cell < 0 || cell >= shown.length || shown[cell]) return false;
        shown[cell] = true;
        return true;
    }

    private static Semantic semantic(SlotSemantic semantic) {
        if (semantic == SlotSemantics.STORAGE) return Semantic.STORAGE;
        if (semantic == SlotSemantics.STORAGE_CELL) return Semantic.STORAGE_CELL;
        if (semantic == SlotSemantics.UPGRADE) return Semantic.UPGRADE;
        if (semantic == SlotSemantics.MACHINE_INPUT) return Semantic.MACHINE_INPUT;
        if (semantic == SlotSemantics.MACHINE_OUTPUT) return Semantic.MACHINE_OUTPUT;
        if (semantic == SlotSemantics.INSCRIBER_PLATE_TOP) return Semantic.INSCRIBER_PLATE_TOP;
        if (semantic == SlotSemantics.INSCRIBER_PLATE_BOTTOM) return Semantic.INSCRIBER_PLATE_BOTTOM;
        if (semantic == SlotSemantics.MACHINE_CRAFTING_GRID) return Semantic.MACHINE_CRAFTING_GRID;
        if (semantic == SlotSemantics.ENCODED_PATTERN) return Semantic.ENCODED_PATTERN;
        if (semantic == SlotSemantics.TOOLBOX) return Semantic.TOOLBOX;
        return Semantic.OTHER;
    }
}
