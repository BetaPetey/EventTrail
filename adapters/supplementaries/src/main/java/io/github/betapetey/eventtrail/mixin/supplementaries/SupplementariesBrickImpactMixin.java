package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A thrown brick's own hit. Its base class (Moonlight's) calls onHit itself and never goes through the vanilla method
 * whose hook opens a player's impact scope, so the glass and pots a brick breaks had no scope to be logged in.
 */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.entities.ThrowableBrickEntity", remap = false)
abstract class SupplementariesBrickImpactMixin {
    @WrapMethod(method = "onHit(Lnet/minecraft/world/phys/HitResult;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$brickHit(HitResult hit, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesBrickImpactMixin.brickHit", original, once -> {
            try (var scope = PlayerActionScopes.openImpact((Projectile) (Object) this, hit)) {
                once.call();
            }
        }, hit);
    }
}
