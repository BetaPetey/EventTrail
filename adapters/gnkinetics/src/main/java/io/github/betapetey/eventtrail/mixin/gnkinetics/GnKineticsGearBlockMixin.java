package io.github.betapetey.eventtrail.mixin.gnkinetics;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.gnkinetics.GnKineticsGearTickets;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = {
        "dev.lopyluna.gnkinetics.content.blocks.kinetics.planetary_gear.PlanetaryGearBlock",
        "dev.lopyluna.gnkinetics.content.blocks.kinetics.ring_gear.RingGearBlock"
}, remap = false)
abstract class GnKineticsGearBlockMixin {
    @WrapMethod(method = "tick(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/util/RandomSource;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random,
            Operation<Void> original) {
        HookGuard.wrap(AdapterKey.GNKINETICS, "hook:GnKineticsGearBlockMixin.tick", original,
                once -> GnKineticsGearTickets.tick(level, pos, once::call), state, level, pos, random);
    }
}
