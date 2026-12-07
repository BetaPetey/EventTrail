package io.github.betapetey.eventtrail.mixin.farmandcharm;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.farmandcharm.FarmAndCharmCarts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Brackets SeederCartEntity's handleSowServer and issues a permit after its List.add queues a seed. */
@Pseudo
@Mixin(targets = "net.satisfy.farm_and_charm.core.entity.SeederCartEntity", remap = false)
abstract class FarmAndCharmSeederCartPullMixin {
    @WrapMethod(method = "handleSowServer()V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$sow(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.FARM_AND_CHARM, "hook:FarmAndCharmSeederCartPullMixin.sow", original,
                once -> FarmAndCharmCarts.pulled(this, once::call));
    }

    @WrapOperation(method = "handleSowServer()V", at = @At(value = "INVOKE",
            target = "Ljava/util/List;add(Ljava/lang/Object;)Z", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$queue(List<Object> list, Object element, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.FARM_AND_CHARM, "hook:FarmAndCharmSeederCartPullMixin.queue", original,
                once -> FarmAndCharmCarts.queued(this, element, once::call), list, element);
    }
}
