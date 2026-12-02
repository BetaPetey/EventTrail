package io.github.betapetey.eventtrail.mixin.bossesrise;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.bossesrise.BossesRiseLethalHits;
import net.neoforged.neoforge.common.damagesource.DamageContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Bosses'Rise 2.1.2: the cancel-death step of the other bosses (the Infernal Dragon and the Underworld Knight; the
 * Yeti never reaches it), a private method called from {@code onDamageTaken} after every hit. Keeps the lethal hit's
 * answer when the mod cancels the death into the boss's "dead" state, its death sequence; the Knight's fake death and
 * its phase-2 end leave it fighting and keep nothing.
 */
@Pseudo
@Mixin(targets = "net.unusual.block_factorys_bosses.entity.boss.AbstractBossEntity", remap = false)
abstract class BossesRiseBossDeathMixin {
    /** The mod's own state test (public in AbstractBossEntity 2.1.2). */
    @Shadow
    public abstract boolean isState(String state);

    @WrapMethod(method = "maybeCancelDeath(Lnet/neoforged/neoforge/common/damagesource/DamageContainer;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$maybeCancelDeath(DamageContainer container, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.BOSSES_RISE, "hook:BossesRiseBossDeathMixin.maybeCancelDeath", original,
                once -> BossesRiseLethalHits.maybeCancelDeath(this, container == null ? null : container.getSource(),
                        once::call, () -> isState("dead")), container);
    }
}
