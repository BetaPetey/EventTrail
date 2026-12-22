package io.github.betapetey.eventtrail.mixin.twilightforest;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.ItemFinish;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** The Lifedrain Scepter's finish of a mob at 1 health or less: its one die call, which its own discard follows. */
@Pseudo
@Mixin(targets = "twilightforest.item.LifedrainScepterItem", remap = false)
abstract class TwilightLifedrainFinishMixin {
    @WrapOperation(
            method = "onUseTick(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/LivingEntity;"
                    + "Lnet/minecraft/world/item/ItemStack;I)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/LivingEntity;"
                            + "die(Lnet/minecraft/world/damagesource/DamageSource;)V",
                    remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$finish(LivingEntity mob, DamageSource source, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TWILIGHT_FOREST, "hook:TwilightLifedrainFinishMixin.finish", original,
                once -> ItemFinish.around(mob, source, once::call),
                mob, source);
    }
}
