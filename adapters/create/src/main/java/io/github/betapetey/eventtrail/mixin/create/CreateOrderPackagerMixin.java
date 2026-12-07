package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateLogisticsActions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

import java.util.List;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.packager.PackagerBlockEntity", remap = false)
public abstract class CreateOrderPackagerMixin {
    @WrapMethod(method = "attemptToSend(Ljava/util/List;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$send(List<?> requests, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateOrderPackagerMixin.send", original, call -> {
            var packager = (PackagerBlockEntity) (Object) this;
            CreateLogisticsActions.packagerPass(packager, requests, call::call);
        }, requests);
    }
}
