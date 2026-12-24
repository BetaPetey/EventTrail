package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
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
    private static final ResourceLocation ROD_CONTENTS =
            ResourceLocation.fromNamespaceAndPath("aquaculture", "rod_inventory");
    private static final int ROD_CELLS = 4;
    private static final int BAIT = 2;
    private static final int BOX_CELLS = 17;

    private TackleBoxScreen() {}

    public static boolean isMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(MENU);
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

    /**
     * Whether a click changed one of the rod's four cells that showed something else than the rod in the box held. A screen
     * reads the four cells again only when its own player moves the rod. When another player has changed or swapped the rod,
     * the old cells stay on this screen, and a click on one of them writes all four over the rod that is in the box now. A
     * cell that shows what that rod really holds still gives its item. A cell that doesn't proves nothing. What the click
     * destroys in the rod's other cells reaches nobody and is no take. An item put into a cell needs all four to be right:
     * else it goes into a rod that this player doesn't see, and into the old rod too while the other player holds that one.
     */
    public static boolean cellsOutOfDate(BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after,
            PhysicalInventoryActionCorrelator.Snapshot playerBefore, PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        if (!rodStays(before, after, playerBefore, playerAfter)) return false;
        var type = BuiltInRegistries.DATA_COMPONENT_TYPE.get(ROD_CONTENTS);
        ItemStack rod = before.slots().getFirst().item().orElseThrow().stackWithCount(1);
        var held = type != null && rod.get(type) instanceof ItemContainerContents contents
                ? contents : ItemContainerContents.EMPTY;
        boolean anyWrong = false;
        boolean put = false;
        for (int cell = 0; cell < ROD_CELLS; cell++) {
            var shown = before.slots().get(1 + cell);
            var now = after.slots().get(1 + cell);
            boolean wrong = !ItemStack.matches(cell < held.getSlots() ? held.getStackInSlot(cell) : ItemStack.EMPTY,
                    shown.item().map(item -> item.stackWithCount(shown.count())).orElse(ItemStack.EMPTY));
            anyWrong |= wrong;
            if (shown.equals(now)) continue;
            if (wrong) return true;
            put |= now.item().isPresent() && (!now.item().equals(shown.item()) || now.count() > shown.count());
        }
        return put && anyWrong;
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
        boolean stays = rodStays(before, after, playerBefore, playerAfter);
        boolean baitReplaced = !before.slots().get(BAIT).equals(after.slots().get(BAIT));
        return new Settled(counted(before, stays, stays && baitReplaced), counted(after, stays, false));
    }

    private static boolean rodStays(BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after,
            PhysicalInventoryActionCorrelator.Snapshot playerBefore, PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        var rod = before.slots().getFirst().item();
        var rodNow = after.slots().getFirst().item();
        return rod.isPresent() && rodNow.isPresent()
                && held(playerBefore, rod.orElseThrow()) == held(playerAfter, rod.orElseThrow())
                && held(playerBefore, rodNow.orElseThrow()) == held(playerAfter, rodNow.orElseThrow());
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
