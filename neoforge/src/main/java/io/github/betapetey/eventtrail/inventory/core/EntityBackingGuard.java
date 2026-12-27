package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** A standard menu's per-open entity authority, used for both transfers and access rows. */
public final class EntityBackingGuard {
    private EntityBackingGuard() {}

    /** The authority ends for good once the entity leaves the target's block. */
    public static BooleanSupplier capture(ContainerTarget target, ServerLevel level, Entity entity,
            LongSupplier runtimeGeneration, BooleanSupplier adapterEnabled, BooleanSupplier playerCurrent,
            BooleanSupplier backingCurrent, Consumer<Throwable> reportFailure) {
        return capture(target, level, entity, runtimeGeneration, adapterEnabled, playerCurrent, backingCurrent,
                reportFailure, false);
    }

    /** The authority follows the same live entity from block to block in the same level. */
    public static BooleanSupplier captureMoving(ContainerTarget target, ServerLevel level, Entity entity,
            LongSupplier runtimeGeneration, BooleanSupplier adapterEnabled, BooleanSupplier playerCurrent,
            BooleanSupplier backingCurrent, Consumer<Throwable> reportFailure) {
        return capture(target, level, entity, runtimeGeneration, adapterEnabled, playerCurrent, backingCurrent,
                reportFailure, true);
    }

    private static BooleanSupplier capture(ContainerTarget target, ServerLevel level, Entity entity,
            LongSupplier runtimeGeneration, BooleanSupplier adapterEnabled, BooleanSupplier playerCurrent,
            BooleanSupplier backingCurrent, Consumer<Throwable> reportFailure, boolean mayMove) {
        if (target == null || level == null || entity == null || target.accessKind() != AccessKind.PHYSICAL
                || target.backingContextKind() != BackingContextKind.ENTITY_BOUND || !target.hasAccessPosition()) {
            return () -> false;
        }
        try {
            UUID uuid = entity.getUUID();
            BlockPos position = target.accessPosition();
            long generation = runtimeGeneration.getAsLong();
            if (uuid == null || !target.stableContextKey().equals(ContainerTarget.entityKey(uuid))
                    || !target.dimensionId().equals(level.dimension().location().toString())
                    || !currentEntity(level, entity, uuid, position)) return () -> false;
            return new BooleanSupplier() {
                private boolean valid = true;

                @Override
                public boolean getAsBoolean() {
                    if (!valid) return false;
                    try {
                        valid = runtimeGeneration.getAsLong() == generation && adapterEnabled.getAsBoolean()
                                && playerCurrent.getAsBoolean()
                                && currentEntity(level, entity, uuid, mayMove ? entity.blockPosition() : position)
                                && backingCurrent.getAsBoolean();
                    } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                        valid = false;
                        reportFailure.accept(failure);
                    }
                    return valid;
                }
            };
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            reportFailure.accept(failure);
            return () -> false;
        }
    }

    private static boolean currentEntity(ServerLevel level, Entity entity, UUID uuid, BlockPos position) {
        return entity.level() == level && uuid.equals(entity.getUUID()) && !entity.isRemoved() && entity.isAlive()
                && position.equals(entity.blockPosition()) && level.hasChunkAt(position) && level.getEntity(uuid) == entity;
    }
}
