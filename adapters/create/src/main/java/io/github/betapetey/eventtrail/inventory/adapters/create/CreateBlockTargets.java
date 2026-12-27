package io.github.betapetey.eventtrail.inventory.adapters.create;

import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.List;

/** The log's name and place for one Create block whose store a player changed. */
final class CreateBlockTargets {
    private CreateBlockTargets() {
    }

    /** Null when the block is no longer where the store was read. */
    static ContainerTarget of(ServerLevel level, BlockPos pos, BlockEntity owner, String provider) {
        String dimension = level.dimension().location().toString();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|" + provider;
        ContainerTarget at = ContainerTarget.block(dimension, pos,
                DisplayNameResolver.blockDisplayName(level.getBlockState(pos).getBlock()),
                BackingContextKind.WORLD_BLOCK, key);
        return PhysicalContainerLocationBinding.capture(level, at, List.of(owner), () -> !owner.isRemoved())
                .flatMap(PhysicalContainerLocationBinding::currentTarget).orElse(null);
    }
}
