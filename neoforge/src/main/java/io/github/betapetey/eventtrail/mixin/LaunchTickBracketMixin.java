package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence;
import io.github.betapetey.eventtrail.events.platform.UnprovenOwner;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-LAUNCH E3 (p2gf-13 F2: built here as shared code, GF-SCOPE-IMPACT's second review's design): the proven
 * projectile's whole server tick, the {@code Entity#tick} call of {@code ServerLevel#tickNonPassenger}. Only a
 * projectile carrying a depth-0 launch mark for an online real player, inside the lifetime bound, opens a bracket;
 * every other entity costs one field read. A projectile whose owner did not fire it ({@link UnprovenOwner}) names that
 * owner for nothing while it ticks.
 */
@Mixin(ServerLevel.class)
abstract class LaunchTickBracketMixin {
    @WrapOperation(
            method = "tickNonPassenger(Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;tick()V"),
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$launchTickBracket(Entity entity, Operation<Void> original) {
        try (NeoForgeLaunchEvidence.Bracket bracket = NeoForgeLaunchEvidence.openTick(entity);
             UnprovenOwner.Tick unproven = UnprovenOwner.openTick(entity)) {
            original.call(entity);
        }
    }
}
