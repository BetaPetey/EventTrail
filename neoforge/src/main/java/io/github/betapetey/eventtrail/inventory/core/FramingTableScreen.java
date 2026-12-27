package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Storage Drawers' Framing Table. Its block entity keeps four ingredients in fields of its own and answers for them, and
 * for the framed result, through one container. The ingredients are the block's items. The result is not an item in the
 * block: it is made of the ingredients when a player takes it.
 */
public final class FramingTableScreen {
    private static final String DRAWERS = "com.jaquadro.minecraft.storagedrawers.";
    private static final String MENU = DRAWERS + "inventory.ContainerFramingTable";
    private static final String BLOCK = DRAWERS + "block.BlockFramingTable";
    private static final String TABLE = DRAWERS + "block.tile.BlockEntityFramingTable";
    private static final String STORE = TABLE + "$BlockInventory";
    private static final String INGREDIENT_SLOT = DRAWERS + "inventory.RestrictedSlot";
    static final String RESULT_SLOT = DRAWERS + "inventory.CraftResultSlot";
    private static final int INGREDIENTS = 4;

    private FramingTableScreen() {}

    public static boolean isMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(MENU);
    }

    /**
     * The table is two blocks wide and both halves have a block entity, but a click on either opens the right half's
     * screen. For a clicked table block this is the place clockwise of it: beside a left half, its right half.
     */
    public static Optional<BlockPos> besideClickedHalf(BlockState clicked, BlockPos pos) {
        return clicked.getBlock().getClass().getName().equals(BLOCK)
                ? Optional.of(pos.relative(clicked.getValue(HorizontalDirectionalBlock.FACING).getClockWise()))
                : Optional.empty();
    }

    /** The table whose store this is. Anything else comes back as it is. */
    public static Object tableOf(Object store) throws ReflectiveOperationException {
        return store != null && store.getClass().getName().equals(STORE)
                ? OwnedBackingProof.readMachineMenuField(store.getClass(), "entity", store) : store;
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory playerInventory, BlockEntity owner) throws ReflectiveOperationException {
        if (!owner.getClass().getName().equals(TABLE)) return Optional.empty();
        Container store = (Container) OwnedBackingProof.readMachineMenuField(owner.getClass(), "inventory", owner);
        if (OwnedBackingProof.readMachineMenuField(store.getClass(), "entity", store) != owner) return Optional.empty();
        var leaf = new OwnedBackingProof.Leaf(store, OwnedBackingProof.Kind.CONTAINER, INGREDIENTS, owner, owner);
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var cells = new ArrayList<OwnedBackingProof.Cell>(INGREDIENTS);
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (index > INGREDIENTS) {
                if (slot.container != playerInventory) return Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            boolean result = index == INGREDIENTS;
            if (slot.container != store || slot.getContainerSlot() != index
                    || !slot.getClass().getName().equals(result ? RESULT_SLOT : INGREDIENT_SLOT)) return Optional.empty();
            if (result) {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.CRAFTING_OUTPUT,
                        Optional.empty()));
                continue;
            }
            int cell = index;
            cells.add(new OwnedBackingProof.Cell(leaf, cell));
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(store, cell, () -> store.getItem(cell)))));
        }
        var backing = new MenuPhysicalBacking.Backing(store, INGREDIENTS, store::getItem);
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(
                new MenuPhysicalBacking.Description(owner, List.of(backing), declared, true), cells));
    }

    /** What the table's first cell held before a click, and the framed drawers that the player put there. */
    public record PutFramed(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after) {}

    /**
     * The table takes an already framed drawer apart as it goes in: the plain drawers land in the first cell and their
     * materials in the other three, over anything there. So the player's items are in no cell after the click. They
     * count as put in when its first cell holds as many as the player gave. The exact comparison then still refuses a
     * click that lost anything from that cell.
     */
    public static Optional<PutFramed> putFramed(
            BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after,
            PhysicalInventoryActionCorrelator.Snapshot playerBefore, PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        if (before.slots().equals(after.slots())) return Optional.empty();
        Map<InventoryItemIdentity, Long> given = given(playerBefore, playerAfter);
        if (given.size() != 1 || given.values().iterator().next() != after.slots().getFirst().count()) return Optional.empty();
        var first = before.slots().getFirst();
        return Optional.of(new PutFramed(
                first.item().map(item -> Map.of(item, (long) first.count())).orElse(Map.of()), given));
    }

    /** The items that left the player and the mouse in a click. */
    static Map<InventoryItemIdentity, Long> given(PhysicalInventoryActionCorrelator.Snapshot playerBefore,
            PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        Map<InventoryItemIdentity, Long> given = new HashMap<>(playerBefore.player());
        playerBefore.cursor().forEach((item, count) -> given.merge(item, count, Long::sum));
        playerAfter.player().forEach((item, count) -> given.merge(item, -count, Long::sum));
        playerAfter.cursor().forEach((item, count) -> given.merge(item, -count, Long::sum));
        given.values().removeIf(count -> count <= 0L);
        return Map.copyOf(given);
    }
}
