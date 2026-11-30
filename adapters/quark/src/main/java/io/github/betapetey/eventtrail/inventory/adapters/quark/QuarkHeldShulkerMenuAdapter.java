package io.github.betapetey.eventtrail.inventory.adapters.quark;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ShulkerBoxSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ShulkerBoxBlock;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Exact, action-scoped custody for a shulker box held in the opener's main, hotbar, armor or offhand slots. */
public final class QuarkHeldShulkerMenuAdapter implements MenuTransactionAdapter {
    private static final AdapterKey KEY = AdapterKey.QUARK;
    private static final String MENU_CLASS = "org.violetmoon.quark.content.management.inventory.HeldShulkerBoxMenu";
    private static final String CONTAINER_CLASS = "org.violetmoon.quark.content.management.inventory.HeldShulkerBoxContainer";
    private static final int BOX_CELLS = 27;
    private static final int INVENTORY_CELLS = 36;
    private static final int MENU_SLOTS_INSIDE = BOX_CELLS + INVENTORY_CELLS - 1;
    private static final int MENU_SLOTS_OUTSIDE = BOX_CELLS + INVENTORY_CELLS;
    private static final int LAST_HELD_SLOT = 40;

    public QuarkHeldShulkerMenuAdapter() {}

    @Override public String adapterId() { return "quark-held-shulker-4.1-488"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        try {
            Class<?> menuType = context.menu().getClass();
            if (MENU_CLASS.equals(menuType.getName())) {
                return prove(context) == null ? AdapterMatch.AMBIGUOUS : AdapterMatch.SUPPORTED;
            }
            for (Class<?> parent = menuType.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
                if (MENU_CLASS.equals(parent.getName())) return AdapterMatch.AMBIGUOUS;
            }
            return AdapterMatch.NO_MATCH;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(KEY, "adapter:QuarkHeldShulkerMenuAdapter.match", failure);
            return AdapterMatch.AMBIGUOUS;
        }
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Chain chain = prove(context);
            if (chain == null) return Optional.empty();
            Container box = chain.box();
            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(chain.slots().length);
            for (int index = 0; index < chain.slots().length; index++) {
                Slot slot = chain.slots()[index];
                if (index < BOX_CELLS) {
                    int cell = slot.getContainerSlot();
                    MenuSlotAccess access = new MenuSlotAccess(box, cell, () -> box.getItem(cell));
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                            Optional.of(access)));
                } else {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                            Optional.empty()));
                }
            }
            return Optional.of(new MenuPhysicalBacking.Description(box,
                    List.of(new MenuPhysicalBacking.Backing(box, BOX_CELLS, box::getItem)),
                    declared, false, List.of(box, chain.stack())));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(KEY, "adapter:QuarkHeldShulkerMenuAdapter.describePhysicalBacking", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        try {
            Chain chain = prove(context);
            if (chain == null) return Optional.empty();
            ServerPlayer player = context.player();
            BlockPos position = player.blockPosition();
            return Optional.of(new ContainerTarget(player.level().dimension().location().toString(),
                    position.getX(), position.getY(), position.getZ(),
                    DisplayNameResolver.itemContainerLabel(chain.stack()), AccessKind.PORTABLE_MENU,
                    BackingContextKind.ITEM_BOUND, "quark:held-shulker:" + player.getUUID() + ":" + chain.heldSlot()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(KEY, "adapter:QuarkHeldShulkerMenuAdapter.resolveMenuBackingTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        if (context == null || context.player() == null || slot == null) return InventorySlotRole.UNKNOWN;
        try {
            Inventory inventory = context.player().getInventory();
            if (inventory != null && slot.container == inventory) return InventorySlotRole.PLAYER;
            Chain chain = prove(context);
            if (chain != null && slot.container == chain.box() && slot.getClass() == ShulkerBoxSlot.class) {
                int cell = slot.getContainerSlot();
                if (cell >= 0 && cell < BOX_CELLS && chain.slots()[cell] == slot) return InventorySlotRole.STORAGE;
            }
            return InventorySlotRole.UNKNOWN;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(KEY, "adapter:QuarkHeldShulkerMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    private static Chain prove(MenuAdapterContext context) throws ReflectiveOperationException {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !MENU_CLASS.equals(menu.getClass().getName())) return null;

        Inventory inventory = player.getInventory();
        int menuSize = menu.slots.size();
        if (inventory == null || inventory.getClass() != Inventory.class
                || (menuSize != MENU_SLOTS_INSIDE && menuSize != MENU_SLOTS_OUTSIDE)) return null;

        Slot first = menu.slots.get(0);
        if (first == null) return null;
        Container box = first.container;
        for (int cell = 0; cell < BOX_CELLS; cell++) {
            Slot slot = menu.slots.get(cell);
            if (slot == null || slot.getClass() != ShulkerBoxSlot.class
                    || slot.getContainerSlot() != cell || slot.container != box) return null;
        }
        if (box == null || box == inventory || !CONTAINER_CLASS.equals(box.getClass().getName())
                || box.getContainerSize() != BOX_CELLS) return null;

        Player owner = (Player) readField(box, "player", Player.class);
        ItemStack stack = (ItemStack) readField(box, "stack", ItemStack.class);
        int heldSlot = (int) readField(box, "slot", int.class);
        int blockedSlot = (int) readField(menu, "blockedSlot", int.class);
        if (owner != player || heldSlot < 0 || heldSlot > LAST_HELD_SLOT || heldSlot != blockedSlot
                || stack == null || stack.isEmpty() || !(stack.getItem() instanceof BlockItem item)
                || !(item.getBlock() instanceof ShulkerBoxBlock) || inventory.getItem(heldSlot) != stack) return null;

        boolean heldInside = heldSlot < INVENTORY_CELLS;
        if (menuSize != (heldInside ? MENU_SLOTS_INSIDE : MENU_SLOTS_OUTSIDE)) return null;

        Slot[] slots = menu.slots.toArray(new Slot[menuSize]);
        boolean[] seen = new boolean[INVENTORY_CELLS];
        if (heldInside) seen[heldSlot] = true;
        for (int index = BOX_CELLS; index < slots.length; index++) {
            Slot slot = slots[index];
            if (slot == null || slot.getClass() != Slot.class || slot.container != inventory) return null;
            int cell = slot.getContainerSlot();
            if (cell < 0 || cell >= INVENTORY_CELLS || seen[cell]) return null;
            seen[cell] = true;
        }
        return new Chain(box, stack, heldSlot, slots);
    }

    private static Object readField(Object receiver, String name, Class<?> type) throws ReflectiveOperationException {
        Class<?> owner = receiver.getClass();
        try {
            Field field = owner.getField(name);
            int modifiers = field.getModifiers();
            if (field.getDeclaringClass() != owner || field.getType() != type
                    || !Modifier.isFinal(modifiers) || Modifier.isStatic(modifiers)) {
                throw MissingAdapterMemberException.missing(owner.getName(), name, type.descriptorString(), null);
            }
            return field.get(receiver);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, type.descriptorString(), failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, type.descriptorString(), failure);
        }
    }

    private record Chain(Container box, ItemStack stack, int heldSlot, Slot[] slots) {}
}
