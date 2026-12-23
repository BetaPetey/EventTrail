package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Aquaculture's Tackle Box: a cell for a fishing rod, sixteen cells for tackle, and the hook, bait, line and bobber cells
 * of the rod that is in the box. Those four are kept inside the rod's own item, which changes with each of them.
 */
public final class TackleBoxScreen {
    private static final String AQUACULTURE = "com.teammetallurgy.aquaculture.";
    private static final String MENU = AQUACULTURE + "inventory.container.TackleBoxContainer";
    private static final String BOX = AQUACULTURE + "block.blockentity.TackleBoxBlockEntity";
    static final String ROD_SLOT = AQUACULTURE + "inventory.container.slot.SlotFishingRod";
    private static final int ROD_CELLS = 4;
    private static final int BAIT = 2;
    private static final int BOX_CELLS = 17;

    private TackleBoxScreen() {}

    /** The box is not tracked yet: with two players at one box, a take that never happened could be logged. */
    public static boolean isMenu(AbstractContainerMenu menu) {
        return false;
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory playerInventory, BlockEntity owner) throws ReflectiveOperationException {
        if (!owner.getClass().getName().equals(BOX)) return Optional.empty();
        var box = (IItemHandler) OwnedBackingProof.readMachineMenuField(owner.getClass().getSuperclass(), "handler", owner);
        var rod = menu.slots.getFirst();
        var boxLeaf = new OwnedBackingProof.Leaf(box, OwnedBackingProof.Kind.HANDLER, BOX_CELLS, owner, box);
        // The screen makes a new handler whenever the rod changes, so these cells are known by the rod's own slot.
        var rodLeaf = new OwnedBackingProof.Leaf(rod, OwnedBackingProof.Kind.HANDLER, ROD_CELLS, owner, rod,
                cell -> menu.slots.get(1 + cell).getItem());
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var cells = new ArrayList<OwnedBackingProof.Cell>(BOX_CELLS + ROD_CELLS);
        for (int index = 0; index < menu.slots.size(); index++) {
            var slot = menu.slots.get(index);
            if (index >= BOX_CELLS + ROD_CELLS) {
                if (slot.container != playerInventory) return Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            boolean inRod = index > 0 && index <= ROD_CELLS;
            int cell = index == 0 ? 0 : inRod ? index - 1 : index - ROD_CELLS;
            if (!slot.getClass().getName().equals(index == 0 ? ROD_SLOT : MENU + "$" + (inRod ? index : ROD_CELLS + 1))
                    || slot.getSlotIndex() != cell
                    || (inRod ? OwnedBackingProof.readMachineMenuField(slot.getClass().getSuperclass(), "fishingRod", slot) != rod
                            : ((SlotItemHandler) slot).getItemHandler() != box)) return Optional.empty();
            var leaf = inRod ? rodLeaf : boxLeaf;
            cells.add(new OwnedBackingProof.Cell(leaf, cell));
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
        }
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(new MenuPhysicalBacking.Description(owner,
                List.of(new MenuPhysicalBacking.Backing(box, BOX_CELLS, boxLeaf::read),
                        new MenuPhysicalBacking.Backing(rod, ROD_CELLS, rodLeaf::read)), declared, true), cells));
    }

    /** The box before and after a click, with every item in it counted once. */
    public record Settled(BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after) {}

    /**
     * A rod holds its four cells, so it would count twice. While the same rod stays in the box, its cells count and the
     * rod, whose item changes with them, does not. When the rod itself goes in or out, the rod counts and its cells go
     * with it. The box destroys a bait that another one replaces and never gives one back, so an old bait is no take.
     */
    public static Settled settle(BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after,
            PhysicalInventoryActionCorrelator.Snapshot playerBefore, PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        var rod = before.slots().getFirst().item();
        var rodNow = after.slots().getFirst().item();
        boolean stays = rod.isPresent() && rodNow.isPresent()
                && held(playerBefore, rod.orElseThrow()) == held(playerAfter, rod.orElseThrow())
                && held(playerBefore, rodNow.orElseThrow()) == held(playerAfter, rodNow.orElseThrow());
        boolean baitReplaced = !before.slots().get(BAIT).equals(after.slots().get(BAIT));
        return new Settled(counted(before, stays, stays && baitReplaced), counted(after, stays, false));
    }

    private static long held(PhysicalInventoryActionCorrelator.Snapshot player, InventoryItemIdentity item) {
        return player.player().getOrDefault(item, 0L) + player.cursor().getOrDefault(item, 0L);
    }

    private static BoundedMenuInventoryView.Capture counted(
            BoundedMenuInventoryView.Capture box, boolean rodStays, boolean withoutBait) {
        var slots = new ArrayList<BoundedMenuInventoryView.CapturedSlot>();
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (int index = 0; index < box.slots().size(); index++) {
            boolean inRod = index > 0 && index <= ROD_CELLS;
            if (rodStays ? index == 0 || withoutBait && index == BAIT : inRod) continue;
            var slot = box.slots().get(index);
            slots.add(slot);
            slot.item().ifPresent(item -> totals.merge(item, (long) slot.count(), Long::sum));
        }
        return new BoundedMenuInventoryView.Capture(
                box.valid(), box.targetIdentity(), slots, totals, box.failureReason());
    }
}
