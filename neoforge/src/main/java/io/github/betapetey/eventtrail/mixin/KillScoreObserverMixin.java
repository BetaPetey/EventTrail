package io.github.betapetey.eventtrail.mixin;

import io.github.betapetey.eventtrail.events.platform.CountedKills;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read only: who gets the game's score for a kill ({@link CountedKills}); a player's own override comes here too. The
 * priority is below the default, as in {@link DeathLootObserverMixin}.
 */
@Mixin(value = Entity.class, priority = 500)
abstract class KillScoreObserverMixin {
    @Inject(
            method = "awardKillScore(Lnet/minecraft/world/entity/Entity;I"
                    + "Lnet/minecraft/world/damagesource/DamageSource;)V",
            at = @At("HEAD"),
            require = 1)
    private void eventtrail$observeKillScore(Entity killed, int score, DamageSource source, CallbackInfo callback) {
        CountedKills.scored((Entity) (Object) this, killed, source);
    }
}
