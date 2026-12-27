package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.draconic.DraconicMeltdownBlasts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Draconic #11 M: the reactor detonation's lava, inside the meltdown's bracket. */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.blocks.reactor.ProcessExplosion", remap = false)
abstract class DraconicMeltdownLavaMixin {
    @WrapMethod(method = "detonate()Z", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$detonate(Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownLavaMixin.detonate",
                original, once -> DraconicMeltdownBlasts.detonate(once::call));
    }

    @WrapOperation(method = "detonate()Z", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$lava(ServerLevel level, BlockPos position, BlockState state,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownLavaMixin.lava", original,
                once -> DraconicMeltdownBlasts.lava(level, position, once::call), level, position, state);
    }
}
