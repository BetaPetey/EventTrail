package io.github.betapetey.eventtrail.inventory.adapters.legendarymonuments;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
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
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Exact access to a player's Key Items store through the live Legendary Monuments menu. */
public final class LegendaryMonumentsMenuAdapter implements MenuTransactionAdapter {
    private static final String MENU_CLASS = "com.jorgaomc.legendarymonuments.menu.KeyItemsMenu";
    private static final String SLOT_CLASS = "com.jorgaomc.legendarymonuments.menu.KeyItemsMenu$KeyItemSlot";
    private static final int KEY_CELLS = 63; // KeyItemsMenu.setupSlots, facts.txt F1 offsets 11-57: seven rows of nine.
    private static final int TOTAL_SLOTS = 99; // F1 offsets 11-191: 63 key, 27 inventory and nine hotbar slots.
    private static final int PLAYER_CELLS_FIRST = 63; // F1 offsets 90-136: player inventory starts after the key slots.
    private static final int HOTBAR_FIRST = 90; // F1 offsets 164-191: hotbar follows 27 player inventory slots.
    private static final String LABEL = "Key Items";
    private static final String TARGET_ID = "legendarymonuments:key_items";
    private static final String KEY_PREFIX = TARGET_ID + ":";
    private static final String SITE_PREFIX = "adapter:LegendaryMonumentsMenuAdapter.";

    @Override public String adapterId() { return "legendarymonuments-8.2-key-items"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        Class<?> menuClass = context.menu().getClass();
        if (MENU_CLASS.equals(menuClass.getName())) return AdapterMatch.SUPPORTED;
        for (Class<?> parent = menuClass.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            if (MENU_CLASS.equals(parent.getName())) return AdapterMatch.AMBIGUOUS;
        }
        return AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return identity(context).flatMap(LegendaryMonumentsMenuAdapter::target);
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return resolveMenuBackingTarget(context).map(target -> new MenuAccessTarget(target, TARGET_ID));
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return current(context).map(binding -> () -> current(context)
                .filter(live -> live.store() == binding.store()).isPresent());
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        Optional<ServerPlayer> player = identity(context);
        if (player.isEmpty()) return Optional.empty();
        Optional<Binding> binding = current(context, player.orElseThrow());
        if (binding.isEmpty()) {
            RecordingGaps.bindingShapeFailed(AdapterKey.LEGENDARY_MONUMENTS, SITE_PREFIX + "describePhysicalBacking");
            return Optional.empty();
        }
        Binding live = binding.orElseThrow();
        if (target(live.player()).isEmpty()) return Optional.empty();

        try {
            AbstractContainerMenu menu = context.menu();
            SimpleContainer store = live.store();
            List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(TOTAL_SLOTS);
            for (int index = 0; index < KEY_CELLS; index++) {
                int cell = index;
                slots.add(new MenuPhysicalBacking.DeclaredSlot(index, menu.slots.get(index), InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(store, cell, () -> store.getItem(cell)))));
            }
            for (int index = PLAYER_CELLS_FIRST; index < TOTAL_SLOTS; index++) {
                slots.add(new MenuPhysicalBacking.DeclaredSlot(index, menu.slots.get(index), InventorySlotRole.PLAYER,
                        Optional.empty()));
            }
            return Optional.of(new MenuPhysicalBacking.Description(store,
                    List.of(new MenuPhysicalBacking.Backing(store, KEY_CELLS, store::getItem)),
                    slots, true, List.of(store, menu)));
        } catch (RuntimeException | LinkageError failure) {
            report("describePhysicalBacking", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        if (slot == null) return InventorySlotRole.UNKNOWN;
        Optional<Binding> binding = current(context);
        if (binding.isEmpty()) return InventorySlotRole.UNKNOWN;
        Binding live = binding.orElseThrow();
        try {
            if (slot.getClass() == Slot.class && slot.container == live.player().getInventory()) {
                return InventorySlotRole.PLAYER;
            }
            if (SLOT_CLASS.equals(slot.getClass().getName()) && slot.container == live.store()) {
                return InventorySlotRole.STORAGE;
            }
            return InventorySlotRole.UNKNOWN;
        } catch (RuntimeException | LinkageError failure) {
            report("classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    private static Optional<ServerPlayer> identity(MenuAdapterContext context) {
        try {
            if (context == null || context.player() == null || context.menu() == null) return Optional.empty();
            ServerPlayer player = context.player();
            if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                    || player.containerMenu != context.menu() || !MENU_CLASS.equals(context.menu().getClass().getName())) {
                return Optional.empty();
            }
            return Optional.of(player);
        } catch (RuntimeException | LinkageError failure) {
            report("identity", failure);
            return Optional.empty();
        }
    }

    private static Optional<Binding> current(MenuAdapterContext context) {
        return identity(context).flatMap(player -> current(context, player));
    }

    private static Optional<Binding> current(MenuAdapterContext context, ServerPlayer player) {
        try {
            AbstractContainerMenu menu = context.menu();
            if (menu.slots.size() != TOTAL_SLOTS) return Optional.empty();
            Inventory inventory = player.getInventory();
            Slot first = menu.slots.get(0);
            Container container = first == null ? null : first.container;
            if (container == null || container == inventory || container.getClass() != SimpleContainer.class
                    || container.getContainerSize() != KEY_CELLS) return Optional.empty();
            for (int index = 0; index < KEY_CELLS; index++) {
                Slot slot = menu.slots.get(index);
                if (slot == null || !SLOT_CLASS.equals(slot.getClass().getName()) || slot.index != index
                        || slot.getContainerSlot() != index || slot.container != container) return Optional.empty();
            }
            // The menu built these slots over its constructor's Inventory. Identity proves its owner.
            for (int index = PLAYER_CELLS_FIRST; index < TOTAL_SLOTS; index++) {
                Slot slot = menu.slots.get(index);
                int cell = index < HOTBAR_FIRST ? index - PLAYER_CELLS_FIRST + 9 : index - HOTBAR_FIRST;
                if (slot == null || slot.getClass() != Slot.class || slot.index != index
                        || slot.container != inventory || slot.getContainerSlot() != cell) return Optional.empty();
            }
            return Optional.of(new Binding((SimpleContainer) container, player));
        } catch (RuntimeException | LinkageError failure) {
            report("current", failure);
            return Optional.empty();
        }
    }

    private static Optional<ContainerTarget> target(ServerPlayer player) {
        try {
            BlockPos position = player.blockPosition();
            return Optional.of(new ContainerTarget(player.level().dimension().location().toString(),
                    position.getX(), position.getY(), position.getZ(), LABEL,
                    AccessKind.PORTABLE_MENU, BackingContextKind.PLAYER_BOUND, KEY_PREFIX + player.getUUID()));
        } catch (RuntimeException | LinkageError failure) {
            report("target", failure);
            return Optional.empty();
        }
    }

    private static void report(String method, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.LEGENDARY_MONUMENTS, SITE_PREFIX + method, failure);
    }

    private record Binding(SimpleContainer store, ServerPlayer player) {}
}
