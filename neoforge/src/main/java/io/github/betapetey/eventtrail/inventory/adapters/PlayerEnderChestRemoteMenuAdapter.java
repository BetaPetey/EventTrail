package io.github.betapetey.eventtrail.inventory.adapters;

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
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.inventory.Slot;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * GF-PLAYERBOUND: a player's own Ender Chest without an active block is a portable store at the player.
 * Uses the independent backing and captured access authority pattern of Legendary Monuments Key Items.
 */
public final class PlayerEnderChestRemoteMenuAdapter implements MenuTransactionAdapter {
    private static final String LABEL = "Ender Chest";
    private static final String TARGET_ID = "minecraft:ender_chest";
    private static final String STORE_PREFIX = TARGET_ID + ":";

    @Override public String adapterId() { return "minecraft-1.21.1-ender-chest-remote"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.player() == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        // Own the shape even when the player later fails the live access checks.
        return ownsRemoteMenu(context, context.player().getEnderChestInventory())
                ? AdapterMatch.SUPPORTED : AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        if (current(context).isEmpty()) return Optional.empty();
        try {
            ServerPlayer player = context.player();
            BlockPos pos = player.blockPosition();
            return Optional.of(new ContainerTarget(player.level().dimension().location().toString(),
                    pos.getX(), pos.getY(), pos.getZ(), LABEL, AccessKind.PORTABLE_MENU,
                    BackingContextKind.PLAYER_BOUND, STORE_PREFIX + player.getUUID()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return resolveMenuBackingTarget(context).map(target -> new MenuAccessTarget(target, TARGET_ID));
    }

    /**
     * The live store must still be the one captured. current() already refuses a swapped store while the menu
     * shows the old one; the identity filter is defense in depth for a menu rebuilt over the new store.
     */
    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return current(context).map(store -> () -> current(context).filter(live -> live == store).isPresent());
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        Optional<PlayerEnderChestContainer> currentStore = current(context);
        if (currentStore.isEmpty()) return Optional.empty();

        try {
            PlayerEnderChestContainer store = currentStore.orElseThrow();
            AbstractContainerMenu menu = context.menu();
            List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(menu.slots.size());
            for (int index = 0; index < menu.slots.size(); index++) {
                Slot slot = menu.slots.get(index);
                if (slot.container == store) {
                    int cell = slot.getContainerSlot();
                    slots.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                            Optional.of(new MenuSlotAccess(store, cell, () -> store.getItem(cell)))));
                } else {
                    slots.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                            Optional.empty()));
                }
            }
            return Optional.of(new MenuPhysicalBacking.Description(store,
                    List.of(new MenuPhysicalBacking.Backing(store, store.getContainerSize(), store::getItem)),
                    slots, true, List.of(store, menu)));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (slot == null) return InventorySlotRole.UNKNOWN;
        Optional<PlayerEnderChestContainer> store = current(context);
        if (store.isEmpty()) return InventorySlotRole.UNKNOWN;
        if (slot.container == context.player().getInventory()) return InventorySlotRole.PLAYER;
        return slot.container == store.orElseThrow() ? InventorySlotRole.STORAGE : InventorySlotRole.UNKNOWN;
    }

    private static Optional<PlayerEnderChestContainer> current(MenuAdapterContext context) {
        if (context == null || context.player() == null || context.menu() == null) return Optional.empty();
        try {
            ServerPlayer player = context.player();
            if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                    || player.containerMenu != context.menu()) {
                return Optional.empty();
            }
            PlayerEnderChestContainer store = player.getEnderChestInventory();
            return ownsRemoteMenu(context, store) ? Optional.of(store) : Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private static boolean ownsRemoteMenu(MenuAdapterContext context, PlayerEnderChestContainer store) {
        Inventory viewer = context.player().getInventory();
        return store != null && viewer != null && !VanillaEnderChestMenuAdapter.hasActiveChest(store)
                && VanillaEnderChestMenuAdapter.ownsWholePlayerBoundMenu(context.menu(), store, viewer);
    }
}
