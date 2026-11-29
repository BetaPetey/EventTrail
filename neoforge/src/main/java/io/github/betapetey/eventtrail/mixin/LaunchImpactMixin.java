package io.github.betapetey.eventtrail.mixin;

import io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * GF-LAUNCH E7 (a): the entity a proven projectile hits, noted at the head of {@code Projectile#onHit} while that
 * projectile's own tick bracket is open. Only that entity can take the bracket's entityless impact damage as the
 * launcher's projectile kill. It changes nothing in the hit.
 */
@Mixin(Projectile.class)
abstract class LaunchImpactMixin {
    @Inject(
            method = "onHit(Lnet/minecraft/world/phys/HitResult;)V",
            at = @At("HEAD"),
            require = 1)
    private void eventtrail$noteLaunchImpact(HitResult result, CallbackInfo callback) {
        NeoForgeLaunchEvidence.noteHit((Projectile) (Object) this, result);
    }
}
