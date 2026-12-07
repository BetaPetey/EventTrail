package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import appeng.api.inventories.ISegmentedInventory;
import appeng.api.inventories.InternalInventory;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.api.upgrades.IUpgradeableObject;
import appeng.blockentity.AEBaseInvBlockEntity;
import appeng.blockentity.crafting.MolecularAssemblerBlockEntity;
import appeng.helpers.InterfaceLogicHost;
import appeng.helpers.externalstorage.GenericStackInv;
import appeng.helpers.patternprovider.PatternProviderLogicHost;
import appeng.menu.AEBaseMenu;
import appeng.menu.SlotSemantic;
import appeng.menu.SlotSemantics;
import appeng.menu.implementations.CondenserMenu;
import appeng.menu.implementations.DriveMenu;
import appeng.menu.implementations.FormationPlaneMenu;
import appeng.menu.implementations.IOBusMenu;
import appeng.menu.implementations.IOPortMenu;
import appeng.menu.implementations.InscriberMenu;
import appeng.menu.implementations.InterfaceMenu;
import appeng.menu.implementations.MolecularAssemblerMenu;
import appeng.menu.implementations.PatternProviderMenu;
import appeng.menu.implementations.QNBMenu;
import appeng.menu.implementations.SkyChestMenu;
import appeng.menu.implementations.SpatialIOPortMenu;
import appeng.menu.implementations.StorageBusMenu;
import appeng.menu.implementations.VibrationChamberMenu;
import appeng.menu.slot.AppEngSlot;
import appeng.menu.slot.FakeSlot;
import appeng.parts.AEBasePart;
import appeng.util.ConfigMenuInventory;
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
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Physical click backing for the Interface, Pattern Provider, Drive, Sky Chest, IO Port,
 * Inscriber, Condenser, Vibration Chamber, Molecular Assembler, Quantum Network Bridge,
 * Spatial IO Port, import and export buses, Storage Bus, and Formation Plane screens.
 * Registration follows in part r2.
 *
 * <p>{@link Ae2MachineMenuProof} checks custody. This adapter maps each physical slot to its
 * inventory (or the config wrapper's delegate) and the container slot index. Ae2MachineMenuProofTest
 * pins that mapping on the comment-stripped source: the open-menu check comes first, each backed
 * slot's identity and container slot index, and the exact slot-semantic table, so a change to any of
 * them fails the test. An unplaceable slot suppresses the description and counts one shape warning per
 * site (GF-WARNINGS (B48)). Filters, toolbox cells and non-item resources supply no custody.
 * Packet actions outside slot clicks are outside this adapter's scope. Part screens use the cable
 * bus block as the target. Partial inventories fail the shared physical backing validation.
 */
public final class Ae2MachineMenuAdapter implements MenuTransactionAdapter {
    @Override
    public String adapterId() {
        return "ae2machine-19-physical";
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
                || menu instanceof SkyChestMenu
                || menu instanceof IOPortMenu
                || menu instanceof InscriberMenu
                || menu instanceof CondenserMenu
                || menu instanceof VibrationChamberMenu
                || menu instanceof MolecularAssemblerMenu
                || menu instanceof QNBMenu
                || menu instanceof SpatialIOPortMenu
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
