package io.github.betapetey.eventtrail.mixin.farmandcharm;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.farmandcharm.FarmAndCharmCarts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Brackets PlowCartEntity's handlePlowServer so the pulled scope can observe its block changes. */
@Pseudo
@Mixin(targets = "net.satisfy.farm_and_charm.core.entity.PlowCartEntity", remap = false)
abstract class FarmAndCharmPlowCartPullMixin {
    @WrapMethod(method = "handlePlowServer()V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$plow(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.FARM_AND_CHARM, "hook:FarmAndCharmPlowCartPullMixin.plow", original,
                once -> FarmAndCharmCarts.pulled(this, once::call));
    }
}
