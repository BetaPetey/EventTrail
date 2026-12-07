package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * G-SCOPE-IMPACT: the one {@code Projectile#onHit} call of {@code Projectile#hitTargetOrDeflectSelf}, the projectile's
 * own hit. A block hit of a real, online, listed player's own depth-0 marked projectile, inside its tick bracket, opens
 * an IMPACT scope around the hit ({@link PlayerActionScopes#openImpact}), so the blocks its hit places or breaks are
 * that player's place and break rows. Because onHit is a virtual call, a projectile's own onHit, onHitBlock and
 * onProjectileHit overrides run inside the scope. Every other hit costs the opener's first checks and opens nothing.
 */
@Mixin(Projectile.class)
abstract class PlayerActionScopeImpactMixin {
    @WrapOperation(
            method = "hitTargetOrDeflectSelf(Lnet/minecraft/world/phys/HitResult;)Lnet/minecraft/world/entity/projectile/ProjectileDeflection;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/projectile/Projectile;onHit(Lnet/minecraft/world/phys/HitResult;)V"),
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$impactScope(Projectile self, HitResult result, Operation<Void> original) {
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openImpact(self, result)) {
            original.call(self, result);
        }
    }
}
