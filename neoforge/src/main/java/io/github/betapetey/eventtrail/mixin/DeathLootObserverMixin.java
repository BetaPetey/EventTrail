package io.github.betapetey.eventtrail.mixin;

import io.github.betapetey.eventtrail.events.platform.CountedKills;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read only: every mob's death loot, also when its own code drops it without die() ({@link CountedKills}). The priority is
 * below the default, so that this comes before another mod's hook at the same place: Pastel 1.1.5.5 may drop something else
 * there and cancel the rest.
 */
@Mixin(value = LivingEntity.class, priority = 500)
abstract class DeathLootObserverMixin {
    @Inject(
            method = "dropAllDeathLoot(Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/damagesource/DamageSource;)V",
            at = @At("HEAD"),
            require = 1)
    private void eventtrail$observeDeathLoot(ServerLevel level, DamageSource source, CallbackInfo callback) {
        CountedKills.lootPaid((LivingEntity) (Object) this, source);
    }
}
