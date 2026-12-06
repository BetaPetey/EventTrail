package io.github.betapetey.eventtrail.inventory.adapters;

import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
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
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.inventory.Slot;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * GF-PLAYERBOUND: another online player's Inventory or Ender Chest is a portable
 * store at the viewer. Each action re-proves the owner against the live PlayerList:
 * a listed, real, living player other than the viewer, in the viewer's level, whose
 * own Inventory or Ender Chest is this exact object. A shape that fails the proof
 * stays claimed, so it writes nothing instead of falling through.
 */
public final class OtherPlayerStoreMenuAdapter implements MenuTransactionAdapter {
    private static final int MAIN_INVENTORY_CELLS = 36;
    private static final int ENDER_CHEST_CELLS = 27;

    @Override public String adapterId() { return "minecraft-1.21.1-other-player-store"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        return context != null && shape(context.menu(), context.player()).isPresent()
                ? AdapterMatch.SUPPORTED : AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return current(context).flatMap(store -> target(context.player(), store));
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return current(context).flatMap(store -> target(context.player(), store)
                .map(target -> new MenuAccessTarget(target, store.technicalId())));
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return current(context).map(store -> {
            UUID ownerId = store.owner().getUUID();
            return () -> current(context).filter(live -> live.container() == store.container()
                    && ownerId.equals(live.owner().getUUID())).isPresent();
        });
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        Optional<Store> binding = current(context);
        if (binding.isEmpty()) return Optional.empty();
        Store store = binding.orElseThrow();
        try {
            AbstractContainerMenu menu = context.menu();
            Container container = store.container();
            List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(menu.slots.size());
            for (int index = 0; index < menu.slots.size(); index++) {
                Slot slot = menu.slots.get(index);
                if (slot.container == container) {
                    int cell = slot.getContainerSlot();
                    slots.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                            Optional.of(new MenuSlotAccess(container, cell, () -> container.getItem(cell)))));
                } else {
                    slots.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                            Optional.empty()));
                }
            }
            return Optional.of(new MenuPhysicalBacking.Description(container,
                    List.of(new MenuPhysicalBacking.Backing(container, store.cells(), container::getItem)),
                    slots, true, List.of(container, menu)));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        if (slot == null) return InventorySlotRole.UNKNOWN;
        Optional<Store> store = current(context);
        if (store.isEmpty()) return InventorySlotRole.UNKNOWN;
        if (slot.container == context.player().getInventory()) return InventorySlotRole.PLAYER;
        return slot.container == store.orElseThrow().container()
                ? InventorySlotRole.STORAGE : InventorySlotRole.UNKNOWN;
    }

    private Optional<Store> current(MenuAdapterContext context) {
        if (context == null || context.player() == null || context.menu() == null) return Optional.empty();
        try {
            ServerPlayer viewer = context.player();
            if (EventTrailEventHandler.isFakePlayer(viewer) || viewer.isSpectator() || viewer.isRemoved()
                    || viewer.containerMenu != context.menu()) return Optional.empty();
            // RF-037 MAJOR-1: an Inventory store must be the owner's own live Inventory object, not a copy
            // or a detached Inventory that only points back at the owner. The Ender Chest owner is already
            // found by this identity (enderChestOwner).
            return shape(context.menu(), viewer).filter(store -> liveOwner(store.owner(), viewer)
                    && (store.enderChest() || store.owner().getInventory() == store.container()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private static Optional<Store> shape(AbstractContainerMenu menu, ServerPlayer viewer) {
        if (menu == null || viewer == null || menu.slots.isEmpty()
                || menu.slots.size() > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) return Optional.empty();

        Inventory viewerInventory = viewer.getInventory();
        Container container = null;
        int cells = 0;
        for (Slot slot : menu.slots) {
            if (slot == null || slot.container == null) return Optional.empty();
            if (slot.container == viewerInventory) continue;
            if (container != null && slot.container != container) return Optional.empty();
            container = slot.container;
            cells++;
        }

        if (container instanceof Inventory inventory && inventory != viewerInventory
                && inventory.player instanceof ServerPlayer owner && cells >= MAIN_INVENTORY_CELLS
                && cells <= inventory.getContainerSize() && coversCells(menu, inventory, cells)) {
            return Optional.of(new Store(inventory, owner, cells, false));
        }
        if (container instanceof PlayerEnderChestContainer chest && chest != viewer.getEnderChestInventory()
                && cells == ENDER_CHEST_CELLS && coversCells(menu, chest, cells)) {
            // Claim this shape even when no unique live owner can be proven.
            return Optional.of(new Store(chest, enderChestOwner(chest, viewer), cells, true));
        }
        return Optional.empty();
    }

    private static boolean coversCells(AbstractContainerMenu menu, Container container, int cells) {
        boolean[] seen = new boolean[cells];
        for (Slot slot : menu.slots) {
            if (slot.container != container) continue;
            int cell = slot.getContainerSlot();
            if (cell < 0 || cell >= cells || seen[cell]) return false;
            seen[cell] = true;
        }
        return true;
    }

    private static ServerPlayer enderChestOwner(PlayerEnderChestContainer chest, ServerPlayer viewer) {
        PlayerList players = viewer.server == null ? null : viewer.server.getPlayerList();
        if (players == null) return null;
        ServerPlayer owner = null;
        for (ServerPlayer player : players.getPlayers()) {
            if (player.getEnderChestInventory() == chest) {
                if (owner != null) return null;
                owner = player;
            }
        }
        return owner;
    }

    /**
     * The owner clauses of the landed other-player rule (SophisticatedBackpacksMenuAdapter#liveOtherPlayer):
     * alive and in the viewer's own level. Another level is refused: no landed rule admits it.
     */
    private static boolean liveOwner(ServerPlayer owner, ServerPlayer viewer) {
        return owner != null && !owner.getUUID().equals(viewer.getUUID())
                && !NeoForgePlayerProvenance.isSynthetic(owner) && !owner.isRemoved()
                && NeoForgePlayerProvenance.isListedPlayer(owner)
                && owner.isAlive() && owner.level() == viewer.level();
    }

    private static Optional<ContainerTarget> target(ServerPlayer viewer, Store store) {
        try {
            BlockPos pos = viewer.blockPosition();
            return Optional.of(new ContainerTarget(viewer.level().dimension().location().toString(),
                    pos.getX(), pos.getY(), pos.getZ(), store.enderChest() ? "Ender Chest" : "Player Inventory",
                    AccessKind.PORTABLE_MENU, BackingContextKind.OTHER_PLAYER_BOUND,
                    store.technicalId() + ":" + store.owner().getUUID()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private record Store(Container container, ServerPlayer owner, int cells, boolean enderChest) {
        private String technicalId() {
            return enderChest ? "minecraft:ender_chest" : "minecraft:player_inventory";
        }
    }
}
