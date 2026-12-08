package io.github.betapetey.eventtrail.inventory.adapters.projecte;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Exact access and custody evidence for the opener's own ProjectE Alchemical Bag. The durable backing is keyed by
 * player and colour. Every call proves the exact open menu, its held bag, and all storage and player cells.
 * The exact menu's constructor call supplies the opener's handler. The adapter does not query the capability again.
 * Admin views and immutable slots are refused. The tracker observes the player's menu actions.
 */
public final class ProjectEMenuAdapter implements MenuTransactionAdapter {
    private static final AdapterKey KEY = AdapterKey.PROJECTE;
    private static final String MOD_ID = "projecte";
    private static final String MENU_CLASS = "moze_intel.projecte.gameObjs.container.AlchBagContainer";
    private static final String HAND_MENU_CLASS = "moze_intel.projecte.gameObjs.container.PEHandContainer";
    private static final String BAG_ITEM_CLASS = "moze_intel.projecte.gameObjs.items.AlchemicalBag";
    private static final String BAG_SLOT_CLASS = "moze_intel.projecte.gameObjs.container.slots.InventoryContainerSlot";
    private static final String MAIN_SLOT_CLASS = "moze_intel.projecte.gameObjs.container.slots.MainInventorySlot";
    private static final String HOTBAR_SLOT_CLASS = "moze_intel.projecte.gameObjs.container.slots.HotBarSlot";
    private static final String SELECTED_SLOT_CLASS = HAND_MENU_CLASS + "$1";
    private static final int BAG_CELLS = 104;
    private static final int PLAYER_CELLS = 36;

    public ProjectEMenuAdapter() {
    }

    @Override public String adapterId() { return "projecte-alchemical-bag-pe1.1.0"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        try {
            if (namedClass(context.menu().getClass(), MENU_CLASS) == null) return AdapterMatch.NO_MATCH;
            return chain(context) == null ? AdapterMatch.AMBIGUOUS : AdapterMatch.SUPPORTED;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:ProjectEMenuAdapter.match", failure);
            return AdapterMatch.AMBIGUOUS;
        }
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null) return Optional.empty();
            ItemStackHandler store = chain.storage().store();
            List<Slot> slots = context.menu().slots;
            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(slots.size());
            for (int index = 0; index < slots.size(); index++) {
                Slot slot = slots.get(index);
                int cell = chain.storage().cellsBySlot()[index];
                if (cell >= 0) {
                    var access = new MenuSlotAccess(store, cell, () -> store.getStackInSlot(cell));
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(
                            index, slot, InventorySlotRole.STORAGE, Optional.of(access)));
                } else {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(
                            index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                }
            }
            var backing = new MenuPhysicalBacking.Backing(store, BAG_CELLS, store::getStackInSlot);
            return Optional.of(new MenuPhysicalBacking.Description(store, List.of(backing), declared, true));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:ProjectEMenuAdapter.describePhysicalBacking", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (slot == null) return InventorySlotRole.UNKNOWN;
        try {
            Chain chain = chain(context);
            if (chain == null || menuSlotIndex < 0 || menuSlotIndex >= context.menu().slots.size()
                    || context.menu().slots.get(menuSlotIndex) != slot) return InventorySlotRole.UNKNOWN;
            return chain.storage().cellsBySlot()[menuSlotIndex] >= 0
                    ? InventorySlotRole.STORAGE : InventorySlotRole.PLAYER;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:ProjectEMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            return chain == null ? Optional.empty() : Optional.of(target(context.player(), chain));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:ProjectEMenuAdapter.resolveMenuBackingTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null) return Optional.empty();
            return Optional.of(new MenuAccessTarget(target(context.player(), chain), chain.itemId().toString()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:ProjectEMenuAdapter.resolveContainerAccessTarget", failure);
            return Optional.empty();
        }
    }

    /** Places the access at the opener and identifies the backing by player and bag colour. */
    private static ContainerTarget target(ServerPlayer player, Chain chain) {
        BlockPos pos = player.blockPosition();
        return new ContainerTarget(player.level().dimension().location().toString(), pos.getX(), pos.getY(), pos.getZ(),
                DisplayNameResolver.itemContainerLabel(chain.held()), AccessKind.PORTABLE_MENU,
                BackingContextKind.PLAYER_BOUND, MOD_ID + ":alchemical-bag:" + player.getUUID()
                        + ":" + chain.colour().getName());
    }

    /** Proves eligibility, menu identity, hand, item, and the complete physical slot layout for this call. */
    private static Chain chain(MenuAdapterContext context) throws ReflectiveOperationException {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !menu.getClass().getName().equals(MENU_CLASS)
                || !menu.stillValid(player)) return null;

        Inventory inventory = player.getInventory();
        if (inventory == null || inventory.getClass() != Inventory.class) return null;
        Class<?> handMenu = namedClass(menu.getClass().getSuperclass(), HAND_MENU_CLASS);
        if (!(read(menu, handMenu, HAND_MENU_CLASS, "hand", InteractionHand.class) instanceof InteractionHand hand)
                || !(read(menu, handMenu, HAND_MENU_CLASS, "stack", ItemStack.class) instanceof ItemStack stack)
                || stack.isEmpty()) return null;
        ItemStack held = player.getItemInHand(hand);
        if (held.isEmpty() || held.getItem() != stack.getItem()) return null;
        Class<?> bagItem = namedClass(held.getItem().getClass(), BAG_ITEM_CLASS);
        if (bagItem == null
                || !(read(held.getItem(), bagItem, BAG_ITEM_CLASS, "color", DyeColor.class) instanceof DyeColor colour)) {
            return null;
        }
        ResourceLocation itemId = BuiltInRegistries.ITEM.getKey(held.getItem());
        if (itemId == null || !MOD_ID.equals(itemId.getNamespace())) return null;

        Storage storage = proveSlots(menu.slots, inventory);
        return storage == null ? null : new Chain(held, colour, itemId, storage);
    }

    /** Classifies all menu slots and proves that all bag cells and all opener inventory cells appear exactly once. */
    private static Storage proveSlots(List<Slot> slots, Inventory inventory) {
        if (slots.size() != BAG_CELLS + PLAYER_CELLS) return null;
        ItemStackHandler store = null;
        boolean[] bagCells = new boolean[BAG_CELLS];
        boolean[] playerCells = new boolean[PLAYER_CELLS];
        int[] cellsBySlot = new int[slots.size()];
        int bagSlotCount = 0;
        for (int index = 0; index < slots.size(); index++) {
            Slot slot = slots.get(index);
            if (slot == null) return null;
            String slotType = slot.getClass().getName();
            if (slotType.equals(BAG_SLOT_CLASS)) {
                if (!(slot instanceof SlotItemHandler handlerSlot)) return null;
                if (store == null) {
                    var handler = handlerSlot.getItemHandler();
                    if (handler == null || handler.getClass() != ItemStackHandler.class
                            || handler.getSlots() != BAG_CELLS) return null;
                    store = (ItemStackHandler) handler;
                } else if (handlerSlot.getItemHandler() != store) {
                    return null;
                }
                int cell = handlerSlot.getSlotIndex();
                if (!markCell(bagCells, cell)) return null;
                cellsBySlot[index] = cell;
                bagSlotCount++;
            } else {
                if (slot.container != inventory || !(slotType.equals(MAIN_SLOT_CLASS)
                        || slotType.equals(HOTBAR_SLOT_CLASS) || slotType.equals(SELECTED_SLOT_CLASS))
                        || !markCell(playerCells, slot.getContainerSlot())) return null;
                cellsBySlot[index] = -1;
            }
        }
        return bagSlotCount == BAG_CELLS ? new Storage(store, cellsBySlot) : null;
    }

    /** Records an in-range cell once. */
    private static boolean markCell(boolean[] seen, int cell) {
        if (cell < 0 || cell >= seen.length || seen[cell]) return false;
        seen[cell] = true;
        return true;
    }

    /** Finds the exact declaring class name in the receiver's hierarchy. */
    private static Class<?> namedClass(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (current.getName().equals(name)) return current;
        }
        return null;
    }

    /** Reads the declared instance field with exactly the required JVM type. */
    private static Object read(Object receiver, Class<?> owner, String ownerName, String name, Class<?> type)
            throws ReflectiveOperationException {
        String descriptor = type.descriptorString();
        if (owner == null) throw MissingAdapterMemberException.missing(ownerName, name, descriptor, null);
        try {
            Field field = owner.getDeclaredField(name);
            if (field.getType() != type || Modifier.isStatic(field.getModifiers())) {
                throw MissingAdapterMemberException.missing(ownerName, name, descriptor, null);
            }
            field.setAccessible(true);
            return field.get(receiver);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(ownerName, name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(ownerName, name, descriptor, failure);
        }
    }

    private record Storage(ItemStackHandler store, int[] cellsBySlot) {}
    private record Chain(ItemStack held, DyeColor colour, ResourceLocation itemId, Storage storage) {}
}
