package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Storage Drawers' screen of one drawer block, ordinary or compacting. The upgrades are the block's own; the screen
 * reaches them through a container that is made anew for each player who opens it. The drawers above them give nothing
 * out, and take items only from a stack that is dragged over more than one slot.
 */
public final class DrawerScreen {
    private static final String DRAWERS = "com.jaquadro.minecraft.storagedrawers.";
    private static final String SCREEN = DRAWERS + "inventory.";
    private static final Set<String> MENUS = Set.of(SCREEN + "ContainerDrawers1", SCREEN + "ContainerDrawers2",
            SCREEN + "ContainerDrawers4", SCREEN + "ContainerDrawersComp2", SCREEN + "ContainerDrawersComp3");
    private static final String DRAWER_SLOT = SCREEN + "SlotDrawer";
    private static final String UPGRADE_SLOT = SCREEN + "SlotUpgrade";
    private static final String UPGRADE_VIEW = SCREEN + "InventoryUpgrade";
    private static final String BLOCK = DRAWERS + "block.tile.BlockEntityDrawers";
    private static final String UPGRADES = DRAWERS + "block.tile.tiledata.UpgradeData";
    private static final String ORDINARY = DRAWERS + "block.tile.tiledata.StandardDrawerGroup$DrawerData";
    private static final String COMPACTING = DRAWERS + "block.tile.tiledata.FractionalDrawerGroup$FractionalDrawer";

    private DrawerScreen() {}

    public static boolean isMenu(AbstractContainerMenu menu) {
        return menu != null && MENUS.contains(menu.getClass().getName());
    }

    static Optional<WholeMenuPhysicalTargetResolver.OwnedMenu> describe(AbstractContainerMenu menu,
            Inventory playerInventory, BlockEntity owner) throws ReflectiveOperationException {
        Class<?> block = named(owner.getClass(), BLOCK);
        if (block == null) return Optional.empty();
        Object upgrades = OwnedBackingProof.readMachineMenuField(block, "upgradeData", owner);
        ItemStack[] fitted = (ItemStack[]) OwnedBackingProof.readMachineMenuField(
                named(upgrades.getClass(), UPGRADES), "upgrades", upgrades);
        Object group = block.getMethod("getGroup").invoke(owner);
        List<Object> drawers = drawers(menu);
        if (drawers.isEmpty()) return Optional.empty();
        for (Object drawer : drawers) if (content(drawer) == null) return Optional.empty();

        var upgradeLeaf = new OwnedBackingProof.Leaf(upgrades, OwnedBackingProof.Kind.CONTAINER, fitted.length, owner,
                fitted, cell -> fitted[cell]);
        var drawerLeaf = new OwnedBackingProof.Leaf(group, OwnedBackingProof.Kind.CONTAINER, drawers.size(), owner,
                group, cell -> stored(drawers.get(cell)));
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var cells = new ArrayList<OwnedBackingProof.Cell>(drawers.size() + fitted.length);
        int shown = 0;
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot.container == playerInventory) {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            OwnedBackingProof.Cell cell;
            InventorySlotRole role;
            if (slot.getClass().getName().equals(DRAWER_SLOT)) {
                if (OwnedBackingProof.readMachineMenuField(slot.getClass(), "group", slot) != group) return Optional.empty();
                cell = new OwnedBackingProof.Cell(drawerLeaf, shown++);
                role = InventorySlotRole.STORAGE;
            } else {
                if (!slot.getClass().getName().equals(UPGRADE_SLOT)
                        || !slot.container.getClass().getName().equals(UPGRADE_VIEW)
                        || OwnedBackingProof.readMachineMenuField(slot.container.getClass(), "blockEntityDrawers",
                                slot.container) != owner) return Optional.empty();
                cell = new OwnedBackingProof.Cell(upgradeLeaf, slot.getContainerSlot());
                role = InventorySlotRole.REAL_UPGRADE;
            }
            cells.add(cell);
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, role, Optional.of(new MenuSlotAccess(
                    cell.leaf().identity(), cell.index(), () -> cell.leaf().read(cell.index())))));
        }
        var backings = List.of(new MenuPhysicalBacking.Backing(group, drawers.size(), drawerLeaf::read),
                new MenuPhysicalBacking.Backing(upgrades, fitted.length, upgradeLeaf::read));
        return Optional.of(new WholeMenuPhysicalTargetResolver.OwnedMenu(
                new MenuPhysicalBacking.Description(owner, backings, declared, true), cells));
    }

    /**
     * Compacting Drawers show one amount in several forms, so nine ingots that go in can be one more block and no more
     * ingots. The player's items count as put in when that one amount grew by exactly what they are worth.
     */
    public static Optional<FramingTableScreen.PutFramed> putCompacted(AbstractContainerMenu menu,
            BoundedMenuInventoryView.Capture before, BoundedMenuInventoryView.Capture after,
            PhysicalInventoryActionCorrelator.Snapshot playerBefore, PhysicalInventoryActionCorrelator.Snapshot playerAfter) {
        Map<InventoryItemIdentity, Long> given = FramingTableScreen.given(playerBefore, playerAfter);
        if (given.size() != 1) return Optional.empty();
        var put = given.entrySet().iterator().next();
        long growth = 0L;
        long worth = 0L;
        try {
            List<Object> drawers = drawers(menu);
            for (int index = 0; index < after.slots().size(); index++) {
                var now = after.slots().get(index);
                if (now.role() != InventorySlotRole.STORAGE) continue;
                Content content = content(drawers.get(now.backingSlotIndex()));
                if (content.worth() == 0) continue;
                growth += (long) (now.count() - before.slots().get(index).count()) * content.worth();
                if (InventoryItemIdentity.of(content.item()).equals(put.getKey())) worth = content.worth();
            }
        } catch (ReflectiveOperationException unreadable) {
            return Optional.empty();
        }
        return worth > 0L && growth == put.getValue() * worth
                ? Optional.of(new FramingTableScreen.PutFramed(Map.of(), given)) : Optional.empty();
    }

    private static List<Object> drawers(AbstractContainerMenu menu) throws ReflectiveOperationException {
        var drawers = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (slot.getClass().getName().equals(DRAWER_SLOT)) {
                drawers.add(OwnedBackingProof.readMachineMenuField(slot.getClass(), "drawer", slot));
            }
        }
        return drawers;
    }

    private static ItemStack stored(Object drawer) {
        try {
            Content content = content(drawer);
            return content.item().copyWithCount(content.count());
        } catch (ReflectiveOperationException unreadable) {
            throw new IllegalStateException(unreadable);
        }
    }

    /** {@code worth} is how much one of a compacting drawer's form adds to the amount; an ordinary drawer has none. */
    private record Content(ItemStack item, int count, int worth) {}

    /**
     * What the block itself keeps for this drawer, or null for a drawer of another kind. The mod's own answer is no
     * help: with the creative vending upgrade it is a huge number, from the click that puts the upgrade in. A form of a
     * compacting drawer counts only what doesn't make up the next larger form.
     */
    private static Content content(Object drawer) throws ReflectiveOperationException {
        Class<?> ordinary = named(drawer.getClass(), ORDINARY);
        if (ordinary != null) {
            return new Content((ItemStack) OwnedBackingProof.readMachineMenuField(ordinary, "protoStack", drawer),
                    (int) OwnedBackingProof.readMachineMenuField(ordinary, "count", drawer), 0);
        }
        if (!drawer.getClass().getName().equals(COMPACTING)) return null;
        Object all = OwnedBackingProof.readMachineMenuField(drawer.getClass(), "storage", drawer);
        int form = (int) OwnedBackingProof.readMachineMenuField(drawer.getClass(), "slot", drawer);
        var items = (ItemStack[]) OwnedBackingProof.readMachineMenuField(all.getClass(), "protoStack", all);
        var worths = (int[]) OwnedBackingProof.readMachineMenuField(all.getClass(), "convRate", all);
        int amount = (int) OwnedBackingProof.readMachineMenuField(all.getClass(), "pooledCount", all);
        if (worths[form] == 0) return new Content(ItemStack.EMPTY, 0, 0);
        int left = form == 0 ? amount : amount % worths[form - 1];
        return new Content(items[form], left / worths[form], worths[form]);
    }

    private static Class<?> named(Class<?> type, String name) {
        while (type != null && !type.getName().equals(name)) type = type.getSuperclass();
        return type;
    }
}
