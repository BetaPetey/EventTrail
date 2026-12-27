package io.github.betapetey.eventtrail.events.farmandcharm;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Implemented by the accessor mixin for the queued PendingSow's position and state. */
public interface FarmAndCharmSowAccess {
    BlockPos eventtrail$farmAndCharmSowPos();

    BlockState eventtrail$farmAndCharmSowState();
}
