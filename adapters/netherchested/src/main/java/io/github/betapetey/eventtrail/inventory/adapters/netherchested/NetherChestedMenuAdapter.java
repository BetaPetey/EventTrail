package io.github.betapetey.eventtrail.inventory.adapters.netherchested;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Exact access to a placed Nether Chest through the menu bound at its creation. */
public final class NetherChestedMenuAdapter implements MenuTransactionAdapter {
    private static final AdapterKey KEY = AdapterKey.NETHER_CHESTED;
    private static final int PLAYER_SLOTS = 36;

    public NetherChestedMenuAdapter() {
    }

    @Override public String adapterId() { return "netherchested-chest-21.1.1"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        try {
            if (context == null || context.menu() == null || !isNetherChestMenu(context.menu().getClass())) {
                return AdapterMatch.NO_MATCH;
            }
            return chain(context) == null ? AdapterMatch.AMBIGUOUS : AdapterMatch.SUPPORTED;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:NetherChestedMenuAdapter.match", failure);
            return AdapterMatch.AMBIGUOUS;
        }
    }

    @Override
    public Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            return chain == null ? Optional.empty() : liveTarget(chain, context.player());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:NetherChestedMenuAdapter.resolvePhysicalBlockTarget", failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Chain chain = chain(context);
            if (chain == null || liveTarget(chain, context.player()).isEmpty()) return Optional.empty();

            Container container = chain.container();
            List<Slot> slots = chain.menu().slots;
            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(slots.size());
            for (int index = 0; index < slots.size(); index++) {
                if (index < chain.cells()) {
                    int cell = index;
                    MenuSlotAccess access = new MenuSlotAccess(container, cell, () -> container.getItem(cell));
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slots.get(index),
                            InventorySlotRole.STORAGE, Optional.of(access)));
                } else {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slots.get(index),
                            InventorySlotRole.PLAYER, Optional.empty()));
                }
            }
            return Optional.of(new MenuPhysicalBacking.Description(chain.blockEntity(),
                    List.of(new MenuPhysicalBacking.Backing(container, chain.cells(), container::getItem)), declared, true));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:NetherChestedMenuAdapter.describePhysicalBacking", failure);
            return Optional.empty();
        }
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        try {
            Chain chain = chain(context);
            if (chain == null || menuSlotIndex < 0 || menuSlotIndex >= chain.menu().slots.size()
                    || chain.menu().slots.get(menuSlotIndex) != slot) {
                return InventorySlotRole.UNKNOWN;
            }
            return menuSlotIndex < chain.cells() ? InventorySlotRole.STORAGE : InventorySlotRole.PLAYER;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(KEY, "adapter:NetherChestedMenuAdapter.classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    private static boolean isNetherChestMenu(Class<?> type) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (NetherChestedMenuBinding.MENU_CLASS.equals(current.getName())) return true;
        }
        return false;
    }

    private static Chain chain(MenuAdapterContext context) throws ReflectiveOperationException {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !NetherChestedMenuBinding.MENU_CLASS.equals(menu.getClass().getName())) {
            return null;
        }

        BlockEntity blockEntity = NetherChestedMenuBinding.boundBlockEntity(menu);
        if (blockEntity == null || !NetherChestedMenuBinding.BLOCK_ENTITY_CLASS.equals(blockEntity.getClass().getName())
                || !isLiveInLevel(blockEntity, player.level())) {
            return null;
        }

        Container container = NetherChestedMenuBinding.container(blockEntity);
        if (container == null) return null;
        int cells = NetherChestedMenuBinding.size(blockEntity);
        if (cells < 1 || cells > MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS
                || container.getContainerSize() != cells || menu.slots.size() != cells + PLAYER_SLOTS) {
            return null;
        }
        for (int index = 0; index < cells; index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || !NetherChestedMenuBinding.SLOT_CLASS.equals(slot.getClass().getName())
                    || slot.container != container || slot.getContainerSlot() != index) {
                return null;
            }
        }

        Inventory inventory = player.getInventory();
        if (inventory == null || inventory.getClass() != Inventory.class) return null;
        boolean[] seen = new boolean[PLAYER_SLOTS];
        for (int index = cells; index < cells + PLAYER_SLOTS; index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || slot.getClass() != Slot.class || slot.container != inventory) return null;
            int cell = slot.getContainerSlot();
            if (cell < 0 || cell >= PLAYER_SLOTS || seen[cell]) return null;
            seen[cell] = true;
        }
        return new Chain(menu, blockEntity, container, cells);
    }

    private static Optional<MenuPhysicalBlockTarget> liveTarget(Chain chain, ServerPlayer player) {
        Level level = player.level();
        BlockEntity blockEntity = chain.blockEntity();
        if (!isLiveInLevel(blockEntity, level)) return Optional.empty();
        return MenuPhysicalBlockTarget.fromBlockEntity(blockEntity, level, level.dimension());
    }

    private static boolean isLiveInLevel(BlockEntity blockEntity, Level level) {
        return level != null && !blockEntity.isRemoved() && blockEntity.getLevel() == level
                && level.hasChunkAt(blockEntity.getBlockPos());
    }

    /** Read afresh on each adapter call. */
    private record Chain(AbstractContainerMenu menu, BlockEntity blockEntity, Container container, int cells) {
    }
}
