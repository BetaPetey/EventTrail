package io.github.betapetey.eventtrail.inventory.adapters.excessiveutilities;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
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
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Exact custody and access evidence for the player's currently held Bag of Holding. */
public final class BagOfHoldingMenuAdapter implements MenuTransactionAdapter {
    private static final AdapterKey KEY = AdapterKey.EXCESSIVE_UTILITIES;
    private static final String MENU_CLASS = "dev.aaronhowser.mods.excessive_utilities.menu.bag_of_holding.BagOfHoldingMenu";
    private static final String CONTAINER_CLASS =
            "dev.aaronhowser.mods.excessive_utilities.handler.bag_of_holding.BagOfHolding$BagOfHoldingContainer";
    private static final String SLOT_CLASS = "dev.aaronhowser.mods.aaron.menu.components.ContainerSlot";
    private static final String HELD_MENU_CLASS = "dev.aaronhowser.mods.aaron.menu.HeldItemMenu";
    private static final String AARON_MENU_PACKAGE = "dev.aaronhowser.mods.aaron.menu.";
    private static final int PLAYER_CELLS = 36;

    public BagOfHoldingMenuAdapter() {
    }

    @Override public String adapterId() { return "excessiveutilities-bag-of-holding-1.12.0"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        try {
            Class<?> menuType = context.menu().getClass();
            if (namedClass(menuType, MENU_CLASS) == null) return AdapterMatch.NO_MATCH;
            return chain(context) == null ? AdapterMatch.AMBIGUOUS : AdapterMatch.SUPPORTED;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:BagOfHoldingMenuAdapter.match", failure);
            return AdapterMatch.AMBIGUOUS;
        }
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null) return Optional.empty();
            Container container = chain.storage().container();
            List<Slot> slots = context.menu().slots;
            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(slots.size());
            for (int index = 0; index < slots.size(); index++) {
                Slot slot = slots.get(index);
                int cell = chain.storage().cellsBySlot()[index];
                if (cell >= 0) {
                    var access = new MenuSlotAccess(container, cell, () -> container.getItem(cell));
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(
                            index, slot, InventorySlotRole.STORAGE, Optional.of(access)));
                } else {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(
                            index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                }
            }
            var backing = new MenuPhysicalBacking.Backing(container, chain.storage().cells(), container::getItem);
            return Optional.of(new MenuPhysicalBacking.Description(container, List.of(backing), declared, true));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:BagOfHoldingMenuAdapter.describePhysicalBacking", failure);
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
            AdapterFailSafe.report(KEY, "adapter:BagOfHoldingMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            return chain == null ? Optional.empty() : Optional.of(target(context.player(), chain));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:BagOfHoldingMenuAdapter.resolveMenuBackingTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null) return Optional.empty();
            String id = BuiltInRegistries.ITEM.getKey(chain.held().getItem()).toString();
            if (!id.startsWith("excessive_utilities:")) return Optional.empty();
            return Optional.of(new MenuAccessTarget(target(context.player(), chain), id));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:BagOfHoldingMenuAdapter.resolveContainerAccessTarget", failure);
            return Optional.empty();
        }
    }

    private static ContainerTarget target(ServerPlayer player, Chain chain) {
        BlockPos pos = player.blockPosition();
        return new ContainerTarget(player.level().dimension().location().toString(), pos.getX(), pos.getY(), pos.getZ(),
                DisplayNameResolver.itemContainerLabel(chain.held()), AccessKind.PORTABLE_MENU,
                BackingContextKind.ITEM_BOUND, "excessive_utilities:bag-of-holding:" + chain.bagId());
    }

    private static Chain chain(MenuAdapterContext context) throws ReflectiveOperationException {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !menu.getClass().getName().equals(MENU_CLASS)
                || !menu.stillValid(player)) return null;

        if (!(readBagId(menu) instanceof UUID bagId) || !(readUsedHand(menu) instanceof InteractionHand hand)) {
            return null;
        }
        ItemStack held = player.getItemInHand(hand);
        if (held.isEmpty() || !Boolean.TRUE.equals(testHeldItem(menu, held))) return null;

        List<Slot> slots = menu.slots;
        if (slots.size() > MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS + PLAYER_CELLS) return null;
        Inventory inventory = player.getInventory();
        Storage storage = proveStorage(slots, inventory);
        if (storage == null || !provePlayerSlots(slots, inventory, storage.cellsBySlot())) return null;
        return new Chain(bagId, held, storage);
    }

    private static Storage proveStorage(List<Slot> slots, Inventory inventory) {
        Container container = null;
        boolean[] seen = null;
        int count = 0;
        // A negative entry is a non-storage slot. Keep the cells that passed the proof for this call.
        int[] cellsBySlot = new int[slots.size()];
        Arrays.fill(cellsBySlot, -1);
        for (int index = 0; index < slots.size(); index++) {
            Slot slot = slots.get(index);
            if (slot == null || !slot.getClass().getName().equals(SLOT_CLASS)) continue;
            if (container == null) {
                container = slot.container;
                if (container == null || container == inventory
                        || !container.getClass().getName().equals(CONTAINER_CLASS)) return null;
                int size = container.getContainerSize();
                if (size < 1 || size > MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS) return null;
                seen = new boolean[size];
            } else if (slot.container != container) {
                return null;
            }
            int cell = slot.getContainerSlot();
            if (cell < 0 || cell >= seen.length || seen[cell]) return null;
            seen[cell] = true;
            cellsBySlot[index] = cell;
            count++;
        }
        return seen != null && count == seen.length ? new Storage(container, count, cellsBySlot) : null;
    }

    private static boolean provePlayerSlots(List<Slot> slots, Inventory inventory, int[] storageCells) {
        if (inventory == null || inventory.getClass() != Inventory.class) return false;
        boolean[] seen = new boolean[PLAYER_CELLS];
        for (int index = 0; index < slots.size(); index++) {
            if (storageCells[index] >= 0) continue;
            Slot slot = slots.get(index);
            if (slot == null) return false;
            Class<?> slotType = slot.getClass();
            if (slot.container != inventory
                    || (slotType != Slot.class && !slotType.getName().startsWith(AARON_MENU_PACKAGE))) return false;
            int cell = slot.getContainerSlot();
            if (cell < 0 || cell >= seen.length || seen[cell]) return false;
            seen[cell] = true;
        }
        return true;
    }

    private static Class<?> namedClass(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (current.getName().equals(name)) return current;
        }
        return null;
    }

    private static Object readBagId(AbstractContainerMenu menu) {
        String name = "bagId";
        String descriptor = "Ljava/util/UUID;";
        try {
            Field field = menu.getClass().getDeclaredField(name);
            if (field.getType() != UUID.class || Modifier.isStatic(field.getModifiers())) {
                throw MissingAdapterMemberException.missing(MENU_CLASS, name, descriptor, null);
            }
            field.setAccessible(true);
            return field.get(menu);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(MENU_CLASS, name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(MENU_CLASS, name, descriptor, failure);
        }
    }

    private static Object readUsedHand(AbstractContainerMenu menu) throws ReflectiveOperationException {
        String name = "getUsedHand";
        String descriptor = "()Lnet/minecraft/world/InteractionHand;";
        Class<?> owner = namedClass(menu.getClass().getSuperclass(), HELD_MENU_CLASS);
        if (owner == null) throw MissingAdapterMemberException.missing(HELD_MENU_CLASS, name, descriptor, null);
        try {
            Method method = owner.getDeclaredMethod(name);
            if (method.getReturnType() != InteractionHand.class || Modifier.isStatic(method.getModifiers())) {
                throw MissingAdapterMemberException.missing(HELD_MENU_CLASS, name, descriptor, null);
            }
            method.setAccessible(true);
            return method.invoke(menu);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(HELD_MENU_CLASS, name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(HELD_MENU_CLASS, name, descriptor, failure);
        }
    }

    private static Object testHeldItem(AbstractContainerMenu menu, ItemStack held) throws ReflectiveOperationException {
        String name = "isValidHeldItem";
        String descriptor = "(Lnet/minecraft/world/item/ItemStack;)Z";
        try {
            Method method = menu.getClass().getDeclaredMethod(name, ItemStack.class);
            if (method.getReturnType() != boolean.class || Modifier.isStatic(method.getModifiers())) {
                throw MissingAdapterMemberException.missing(MENU_CLASS, name, descriptor, null);
            }
            method.setAccessible(true);
            return method.invoke(menu, held);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(MENU_CLASS, name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(MENU_CLASS, name, descriptor, failure);
        }
    }

    private record Storage(Container container, int cells, int[] cellsBySlot) {}
    private record Chain(UUID bagId, ItemStack held, Storage storage) {}
}
