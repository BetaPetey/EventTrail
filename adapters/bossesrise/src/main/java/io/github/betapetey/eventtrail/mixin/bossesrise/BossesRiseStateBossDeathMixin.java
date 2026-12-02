package io.github.betapetey.eventtrail.mixin.bossesrise;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.bossesrise.BossesRiseLethalHits;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Bosses'Rise 2.1.2: the cancel-death step of the state-machine bosses (the Kraken and the Sandworm), called from
 * {@code actuallyHurt} after every hit. Keeps the lethal hit's answer when the mod cancels the death.
 */
@Pseudo
@Mixin(targets = "net.unusual.block_factorys_bosses.entity.boss.AbstractStateBossEntity", remap = false)
abstract class BossesRiseStateBossDeathMixin {
    @WrapMethod(method = "maybeCancelDeath(Lnet/minecraft/world/damagesource/DamageSource;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$maybeCancelDeath(DamageSource source, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.BOSSES_RISE, "hook:BossesRiseStateBossDeathMixin.maybeCancelDeath", original,
                once -> BossesRiseLethalHits.maybeCancelDeath(this, source, once::call), source);
    }
}
