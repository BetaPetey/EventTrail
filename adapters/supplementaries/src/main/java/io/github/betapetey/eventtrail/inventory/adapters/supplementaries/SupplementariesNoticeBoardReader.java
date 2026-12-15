package io.github.betapetey.eventtrail.inventory.adapters.supplementaries;

import io.github.betapetey.eventtrail.inventory.core.DirectStoreReader;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.Store;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Set;

/** Reads the Notice Board's single vanilla Container slot. */
public final class SupplementariesNoticeBoardReader implements DirectStoreReader {
    private static final ResourceLocation NOTICE_BOARD = ResourceLocation.parse("supplementaries:notice_board");

    public SupplementariesNoticeBoardReader() {
    }

    @Override
    public Store read(Level level, BlockPos position, BlockState state, BlockEntity blockEntity) {
        if (state == null || !NOTICE_BOARD.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()))
                || !(blockEntity instanceof Container container) || container.getContainerSize() != 1) {
            return null;
        }

        return new Store(position, blockEntity, List.of(container.getItem(0)), Set.of(), Set.of(), null);
    }
}
