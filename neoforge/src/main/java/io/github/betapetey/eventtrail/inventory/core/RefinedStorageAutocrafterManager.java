package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The Autocrafter Manager of Refined Storage 2.0.9. The block holds nothing itself: its screen shows the pattern
 * cells of every Autocrafter on its network. The screen's open and close rows name the manager; a pattern's row
 * names the Autocrafter whose cell changed.
 */
public final class RefinedStorageAutocrafterManager {
    private static final String REFINED_STORAGE = "com.refinedmods.refinedstorage.common.";
    private static final String MANAGER = REFINED_STORAGE + "autocrafting.autocraftermanager.AutocrafterManager";
    private static final String AUTOCRAFTER = REFINED_STORAGE + "autocrafting.autocrafter.AutocrafterBlockEntity";
    private static final String PATTERN_STORE = REFINED_STORAGE + "autocrafting.PatternInventory";
    private static final String PATTERN_SLOT = REFINED_STORAGE + "autocrafting.PatternSlot";
    private static final String PLAYER_SLOT = REFINED_STORAGE + "support.PlayerInventorySlot";
    private static final int PLAYER_SLOTS = 36;

    private RefinedStorageAutocrafterManager() {}

    public static boolean isMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(MANAGER + "ContainerMenu");
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory inventory, BlockEntity manager) throws ReflectiveOperationException {
        int firstPlayerSlot = menu.slots.size() - PLAYER_SLOTS;
        if (firstPlayerSlot < 1 || !manager.getClass().getName().equals(MANAGER + "BlockEntity")
                || OwnedBackingProof.readMachineMenuField(menu.getClass(), "autocrafterManager", menu) != manager
                || OwnedBackingProof.readMachineMenuField(menu.getClass(), "playerInventory", menu) != inventory) {
            return Optional.empty();
        }
        Class<?> patternSlot = menu.slots.getFirst().getClass();
        if (!patternSlot.getName().equals(PATTERN_SLOT)
                || !WholeMenuPhysicalTargetResolver.nativeSlotAccess(menu.slots.getFirst(), false)) {
            return Optional.empty();
        }

        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var backings = new ArrayList<MenuPhysicalBacking.Backing>();
        var cells = new ArrayList<OwnedBackingProof.Cell>(firstPlayerSlot);
        // The menu adds each Autocrafter's whole store in cell order, one store after the other.
        while (declared.size() < firstPlayerSlot) {
            int first = declared.size();
            Container store = menu.slots.get(first).container;
            var leaf = patternStore(store);
            if (leaf == null || leaf.size() < 1 || leaf.size() > firstPlayerSlot - first) return Optional.empty();
            backings.add(new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read));
            for (int cell = 0; cell < leaf.size(); cell++) {
                Slot slot = menu.slots.get(first + cell);
                if (slot.getClass() != patternSlot || slot.index != first + cell || slot.container != store
                        || slot.getContainerSlot() != cell) return Optional.empty();
                int index = cell;
                declared.add(new MenuPhysicalBacking.DeclaredSlot(slot.index, slot, InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(leaf.identity(), index, () -> leaf.read(index)))));
                cells.add(new OwnedBackingProof.Cell(leaf, cell));
            }
        }
        for (int cell = 0; cell < PLAYER_SLOTS; cell++) {
            Slot slot = menu.slots.get(firstPlayerSlot + cell);
            if (!slot.getClass().getName().equals(PLAYER_SLOT) || slot.index != firstPlayerSlot + cell
                    || slot.container != inventory || slot.getContainerSlot() != (cell + 9) % PLAYER_SLOTS) {
                return Optional.empty();
            }
            declared.add(new MenuPhysicalBacking.DeclaredSlot(slot.index, slot, InventorySlotRole.PLAYER,
                    Optional.empty()));
        }
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(
                new MenuPhysicalBacking.Description(manager, backings, declared, true), cells));
    }

    /**
     * A pattern store tells its changes to one Autocrafter, and that Autocrafter must hold this very store: neither
     * can belong to a second block. So the server-wide list of stores, which one large network would fill, is not
     * needed. The open screen keeps the cells of an Autocrafter that was broken or unloaded since. They stay
     * readable so that the other Autocrafters are still logged, but {@link #locate} never names a block for them.
     */
    private static OwnedBackingProof.Leaf patternStore(Container store) throws ReflectiveOperationException {
        if (!store.getClass().getName().equals(PATTERN_STORE)
                || !OwnedBackingProof.hasInheritedMachineContainerReads(store.getClass())
                || !(OwnedBackingProof.readMachineMenuField(store.getClass(), "listener", store)
                        instanceof BlockEntity autocrafter)
                || !autocrafter.getClass().getName().equals(AUTOCRAFTER)
                || OwnedBackingProof.readMachineMenuField(autocrafter.getClass(), "patternContainer", autocrafter)
                        != store) return null;
        return new OwnedBackingProof.Leaf(store, OwnedBackingProof.Kind.CONTAINER, store.getContainerSize(),
                autocrafter, OwnedBackingProof.readMachineMenuField(SimpleContainer.class, "items", store));
    }

    /** The Autocrafter of each pattern cell, in the order the screen shows and captures them. */
    public static List<BlockEntity> cellOwners(WholeMenuPhysicalTargetResolver.OwnedMenu owned) {
        return owned.nativeCells().stream().map(cell -> (BlockEntity) cell.leaf().owner()).toList();
    }

    /** The same target the Autocrafter's own screen gives its rows. Empty unless the block is loaded and live. */
    public static Optional<ContainerTarget> locate(BlockEntity autocrafter) {
        if (!OwnedBackingProof.isLive(autocrafter)) return Optional.empty();
        var level = autocrafter.getLevel();
        var pos = autocrafter.getBlockPos().immutable();
        String name = DisplayNameResolver.blockDisplayName(level.getBlockState(pos).getBlock());
        var target = ContainerTarget.block(level.dimension().location().toString(), pos,
                name == null || name.isBlank() ? "Container" : name, BackingContextKind.WORLD_BLOCK,
                WholeMenuPhysicalTargetResolver.blockKey(level, pos));
        return PhysicalContainerLocationBinding.capture(level, target, List.of(autocrafter), () -> true)
                .flatMap(PhysicalContainerLocationBinding::currentTarget);
    }
}
