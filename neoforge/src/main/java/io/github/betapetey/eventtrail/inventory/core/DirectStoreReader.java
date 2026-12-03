package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** S3a: a per-mod reader of one kind of block store, registered in DirectStoreReaders.SPECS. */
public interface DirectStoreReader {
    /**
     * The store this reader owns for the block at position, or null when the block is not its own.
     * The block entity at position may be null. Read only on the server thread, without loading chunks.
     * A read may throw; the fail-safe contains it.
     */
    DirectStoreReaders.Store read(Level level, BlockPos position, BlockState state, BlockEntity blockEntity);
}
