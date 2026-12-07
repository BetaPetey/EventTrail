package io.github.betapetey.eventtrail.inventory.access;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Access rows B65/B66, the game-object half of the access-point builder. Reads the registry id, game name and
 * translation key of a block entity, a part on a cable block or a carried stack for {@link AccessPointTargets}.
 * The matching close guards check that the same block, part or held stack is still in place.
 */
public final class GameAccessPoints {
    private GameAccessPoints() {
    }

    public static Optional<MenuAccessTarget> block(AdapterKey key, String site, String family, BlockEntity blockEntity,
            BackingContextKind backing) {
        try {
            if (blockEntity == null || blockEntity.isRemoved()) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.TERMINAL_REMOVED);
            }
            Level level = blockEntity.getLevel();
            if (level == null) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.TERMINAL_REMOVED);
            }
            Block block = blockEntity.getBlockState().getBlock();
            String id = BuiltInRegistries.BLOCK.getResourceKey(block)
                    .map(resourceKey -> resourceKey.location().toString())
                    .orElse(null);
            return AccessPointTargets.terminal(key, site, family, level, blockEntity.getBlockPos(), null, backing,
                    id, block.getName().getString(), block.getDescriptionId());
        } catch (RuntimeException failure) {
            return AccessPointTargets.refuse(key, site, AccessPointTargets.READ_FAILED);
        }
    }

    public static Optional<MenuAccessTarget> part(AdapterKey key, String site, String family, BlockEntity host,
            Direction side, ItemLike partItem, BackingContextKind backing) {
        try {
            if (host == null || host.isRemoved()) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.TERMINAL_REMOVED);
            }
            Level level = host.getLevel();
            if (level == null) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.TERMINAL_REMOVED);
            }
            Item item = partItem == null ? null : partItem.asItem();
            if (item == null) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.NO_ID);
            }
            return AccessPointTargets.terminal(key, site, family, level, host.getBlockPos(), side, backing,
                    itemId(item), item.getDescription().getString(), item.getDescriptionId());
        } catch (RuntimeException failure) {
            return AccessPointTargets.refuse(key, site, AccessPointTargets.READ_FAILED);
        }
    }

    public static Optional<MenuAccessTarget> carried(AdapterKey key, String site, String family, ServerPlayer player,
            Player holder, ItemStack opened) {
        if (player == null) return Optional.empty();
        try {
            if (holder != player || opened == null || opened.isEmpty()) {
                return AccessPointTargets.refuse(key, site, AccessPointTargets.TERMINAL_REMOVED);
            }
            Item item = opened.getItem();
            return AccessPointTargets.portable(key, site, family, player,
                    itemId(item), item.getDescription().getString(), item.getDescriptionId());
        } catch (RuntimeException failure) {
            return AccessPointTargets.refuse(key, site, AccessPointTargets.READ_FAILED);
        }
    }

    public static Optional<BooleanSupplier> blockGuard(BlockEntity blockEntity) {
        if (blockEntity == null || blockEntity.isRemoved()) return Optional.empty();
        Level level = blockEntity.getLevel();
        if (level == null) return Optional.empty();

        BlockPos pos = blockEntity.getBlockPos().immutable();
        return Optional.of(() -> !blockEntity.isRemoved() && blockEntity.getLevel() == level
                && level.hasChunkAt(pos) && level.getBlockEntity(pos) == blockEntity);
    }

    public static Optional<BooleanSupplier> partGuard(BlockEntity host, BooleanSupplier stillThere) {
        if (stillThere == null) return Optional.empty();
        return blockGuard(host).map(block -> () -> block.getAsBoolean() && stillThere.getAsBoolean());
    }

    public static Optional<BooleanSupplier> carriedGuard(ServerPlayer player, Supplier<? extends Player> holder,
            Supplier<ItemStack> current, ItemStack opened) {
        if (player == null || holder == null || current == null || opened == null || opened.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(() -> holder.get() == player && current.get() == opened && !opened.isEmpty());
    }

    private static String itemId(Item item) {
        return BuiltInRegistries.ITEM.getResourceKey(item)
                .map(resourceKey -> resourceKey.location().toString())
                .orElse(null);
    }
}
