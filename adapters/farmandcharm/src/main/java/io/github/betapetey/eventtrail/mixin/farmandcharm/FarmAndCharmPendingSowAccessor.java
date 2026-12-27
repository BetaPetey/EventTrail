package io.github.betapetey.eventtrail.mixin.farmandcharm;

import io.github.betapetey.eventtrail.events.farmandcharm.FarmAndCharmSowAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the exact position and state objects a PendingSow passes to the later block set. */
@Pseudo
@Mixin(targets = "net.satisfy.farm_and_charm.core.entity.SeederCartEntity$PendingSow", remap = false)
public interface FarmAndCharmPendingSowAccessor extends FarmAndCharmSowAccess {
    @Override
    @Accessor("pos")
    BlockPos eventtrail$farmAndCharmSowPos();

    @Override
    @Accessor("state")
    BlockState eventtrail$farmAndCharmSowState();
}
