package io.github.betapetey.eventtrail.events.evidence;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Predicate;

/**
 * The cells of one Mekanism Digital Miner: its main block and the 17 bounding blocks around it. A player places and
 * breaks one machine, so only the main block has a row. Mekanism's other machines use the same bounding block; it is a
 * miner's only when its own link, or a miner that the same action removed, says so.
 */
public final class DigitalMinerParts {
    private static final ResourceLocation SIDE = ResourceLocation.fromNamespaceAndPath("mekanism", "bounding_block");
    private static final ResourceLocation MINER = ResourceLocation.fromNamespaceAndPath("mekanism", "digital_miner");

    private DigitalMinerParts() {
    }

    public static boolean isSide(BlockState state) {
        return state != null && SIDE.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    public static boolean isMiner(BlockState state) {
        return state != null && MINER.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    /** The main block recorded by a side's own tile; null without one (the tile then answers with its own cell). */
    static BlockPos linkedMain(Level level, BlockPos side, BlockEntity tile) {
        if (tile == null || tile.isRemoved() || tile.getLevel() != level || !side.equals(tile.getBlockPos())) return null;
        try {
            Object link = tile.getClass().getMethod("getMainPos").invoke(tile);
            return link instanceof BlockPos position && !side.equals(position) ? position.immutable() : null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    /**
     * The main block of the standing machine, a Digital Miner or any other of Mekanism's, that the bounding block
     * {@code state} at {@code side} belongs to by its own live link. Null for any other block, for a side whose link or
     * chunk can't be read, and when no machine stands at the link.
     */
    public static BlockPos standingMachine(Level level, BlockPos side, BlockState state) {
        if (!isSide(state)) return null;
        try {
            var chunk = level.getChunkSource().getChunkNow(side.getX() >> 4, side.getZ() >> 4);
            BlockPos main = chunk == null ? null : linkedMain(level, side, chunk.getBlockEntities().get(side));
            if (main == null || !level.hasChunkAt(main)) return null;
            BlockState machine = level.getBlockState(main);
            return machine.hasBlockEntity() && !isSide(machine) ? main : null;
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /** MekanismBlockTypes$1 enumerates a 3x2x3 volume, omitting the main cell. */
    public static boolean inFootprint(BlockPos main, BlockPos side) {
        int dy = side.getY() - main.getY();
        return !main.equals(side) && dy >= 0 && dy <= 1
                && Math.abs((long) side.getX() - main.getX()) <= 1
                && Math.abs((long) side.getZ() - main.getZ()) <= 1;
    }

    /**
     * Whether the bounding block at {@code side} is a Digital Miner's. The machine's own removal detaches a side's tile
     * before the side goes, so the tile is read from the loaded chunk only (a level lookup would make a new one), and a
     * detached side is matched to a miner {@code removed} by the same action.
     */
    public static boolean belongsToMiner(Level level, BlockPos side, Predicate<BlockPos> removed) {
        var chunk = level.getChunkSource().getChunkNow(side.getX() >> 4, side.getZ() >> 4);
        if (chunk != null && chunk.getBlockEntities().containsKey(side)) {
            BlockPos main = linkedMain(level, side, chunk.getBlockEntities().get(side));
            if (main != null) {
                return inFootprint(main, side)
                        && (removed.test(main) || level.hasChunkAt(main) && isMiner(level.getBlockState(main)));
            }
        }
        for (BlockPos main : BlockPos.betweenClosed(side.offset(-1, -1, -1), side.offset(1, 0, 1))) {
            if (!main.equals(side) && removed.test(main)) return true;
        }
        return false;
    }
}
