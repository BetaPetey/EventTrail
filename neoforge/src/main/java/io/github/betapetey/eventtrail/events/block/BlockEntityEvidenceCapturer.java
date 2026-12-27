package io.github.betapetey.eventtrail.events.block;

import io.github.betapetey.eventtrail.util.ItemAndBlockData;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.nio.charset.StandardCharsets;

/** Captures one bounded, sanitized block-entity metadata result without retaining live state. */
public final class BlockEntityEvidenceCapturer {
    private BlockEntityEvidenceCapturer() {
    }

    /**
     * What the block at a place holds. Nothing goes wrong for the caller: a block that can't be read gives "failed", so
     * that the entry is still written and doesn't claim that the block held nothing.
     *
     * @param captureFullMetadata false while the writer is too busy for full copies
     */
    public static BlockEntityEvidence capture(Level level, BlockPos position, boolean captureFullMetadata) {
        if (level == null || position == null) return BlockEntityEvidence.failed();
        BlockEntity found;
        try {
            found = level.getBlockEntity(position);
        } catch (RuntimeException | LinkageError failure) {
            // Finding it can run the code of any mod.
            ItemAndBlockData.reportSerializationFailure(
                    "block entity", whereForWarning(level) + " " + position.toShortString(), failure);
            return BlockEntityEvidence.failed();
        }
        return capture(found, captureFullMetadata);
    }

    /** What a block entity holds that the caller already has; null means that there's none. */
    public static BlockEntityEvidence capture(BlockEntity blockEntity, boolean captureFullMetadata) {
        return capture(blockEntity, ItemAndBlockData::blockToData, captureFullMetadata);
    }

    static BlockEntityEvidence capture(
            BlockEntity blockEntity,
            BlockEntityEncoder encoder,
            boolean captureFullMetadata) {
        if (blockEntity == null) return BlockEntityEvidence.absent();
        if (!captureFullMetadata) return BlockEntityEvidence.omittedForWriterPressure();
        try {
            CompoundTag encoded = encoder.encode(blockEntity);
            CompoundTag sanitized = BlockEntityTagSanitizer.sanitize(encoded);
            if (sanitized.sizeInBytes() > BlockAuditLimits.MAX_BLOCK_ENTITY_METADATA_NBT_BYTES) {
                ItemAndBlockData.reportMetadataTooLarge(
                        "block entity", blockEntity.getClass().getName(), sanitized.sizeInBytes());
                return BlockEntityEvidence.tooLarge();
            }
            String canonical = BlockEntityTagSanitizer.canonicalSnbt(sanitized);
            int utf8Bytes = canonical.getBytes(StandardCharsets.UTF_8).length;
            if (canonical.length() > BlockAuditLimits.MAX_BLOCK_ENTITY_METADATA_CHARS
                    || utf8Bytes > BlockAuditLimits.MAX_BLOCK_ENTITY_METADATA_UTF8_BYTES) {
                ItemAndBlockData.reportMetadataTooLarge(
                        "block entity", blockEntity.getClass().getName(),
                        Math.max(canonical.length(), utf8Bytes));
                return BlockEntityEvidence.tooLarge();
            }
            return BlockEntityEvidence.captured(sanitized, canonical);
        } catch (BlockEntityTagSanitizer.LimitExceededException tooLarge) {
            ItemAndBlockData.reportMetadataTooLarge(
                    "block entity", blockEntity.getClass().getName(), tooLarge.observedAmount());
            return BlockEntityEvidence.tooLarge();
        } catch (RuntimeException | LinkageError failure) {
            ItemAndBlockData.reportSerializationFailure(
                    "block entity", blockEntity.getClass().getName(), failure);
            return BlockEntityEvidence.failed();
        }
    }

    /** The world's name for a warning. Something has gone wrong already by then, so this mustn't fail as well. */
    static String whereForWarning(Level level) {
        try {
            return level.dimension().location().toString();
        } catch (RuntimeException | LinkageError nameless) {
            return "unknown world";
        }
    }

    @FunctionalInterface
    interface BlockEntityEncoder {
        CompoundTag encode(BlockEntity blockEntity);
    }
}
