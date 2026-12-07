package io.github.betapetey.eventtrail.mixin.farmandcharm;

import io.github.betapetey.eventtrail.events.farmandcharm.FarmAndCharmCartAccess;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the puller of either cart from the pulling field on their shared AbstractCartEntity base. */
@Pseudo
@Mixin(targets = "net.satisfy.farm_and_charm.core.entity.AbstractCartEntity", remap = false)
public interface FarmAndCharmCartAccessor extends FarmAndCharmCartAccess {
    @Override
    @Accessor("pulling")
    Entity eventtrail$farmAndCharmPulling();
}
