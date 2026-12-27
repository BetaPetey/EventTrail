package io.github.betapetey.eventtrail.mixin.farmandcharm;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.farmandcharm.FarmAndCharmCarts;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Wraps the block set in SeederCartEntity's tickPendingSows so only that queued seed can redeem its permit. */
@Pseudo
@Mixin(targets = "net.satisfy.farm_and_charm.core.entity.SeederCartEntity", remap = false)
abstract class FarmAndCharmPendingSowMixin {
    @Shadow @Final
    private List<Object> pendingSows;

    @WrapOperation(method = "tickPendingSows()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$plant(Level level, BlockPos pos, BlockState state, int flags, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.FARM_AND_CHARM, "hook:FarmAndCharmPendingSowMixin.plant", original,
                once -> FarmAndCharmCarts.planted(this, pendingSows, level, pos, state, once::call),
                level, pos, state, flags);
    }
}
