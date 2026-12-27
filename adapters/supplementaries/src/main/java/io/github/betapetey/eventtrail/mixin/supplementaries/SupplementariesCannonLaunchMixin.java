package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SupplementariesCannonAuditBridge;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The add of a cannon's payload to the server level. The mod drops the answer, so only this call has it. */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.block.fire_behaviors.GenericProjectileBehavior",
        remap = false)
abstract class SupplementariesCannonLaunchMixin {
    @WrapOperation(method = "fireInner(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/server/level/ServerLevel;"
            + "Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;FILnet/minecraft/world/entity/Entity;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$launch(ServerLevel level, Entity payload, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesCannonLaunchMixin.launch", original,
                once -> SupplementariesCannonAuditBridge.launch(level, payload, once::call), level, payload);
    }
}
