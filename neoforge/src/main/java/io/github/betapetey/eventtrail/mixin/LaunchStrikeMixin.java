package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-LAUNCH E6: the strike of a marked LightningBolt, around each {@code Entity#thunderHit} call of
 * {@code LightningBolt#tick}. Inside it, LIGHTNING_BOLT damage to the struck entity is the marker's kill; an unmarked
 * bolt (a storm, a Drowned's Channeling trident, a dispenser's trident) opens nothing.
 */
@Mixin(LightningBolt.class)
abstract class LaunchStrikeMixin {
    @WrapOperation(
            method = "tick()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;thunderHit("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LightningBolt;)V"),
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$launchStrike(Entity struck, ServerLevel level, LightningBolt bolt,
                                         Operation<Void> original) {
        try (NeoForgeLaunchEvidence.Bracket strike = NeoForgeLaunchEvidence.openStrike(bolt, struck)) {
            original.call(struck, level, bolt);
        }
    }
}
