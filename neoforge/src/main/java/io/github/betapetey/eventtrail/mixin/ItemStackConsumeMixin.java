package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.CreativeSkips;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ItemStack.class)
abstract class ItemStackConsumeMixin {
    @WrapOperation(
            method = "consume(ILnet/minecraft/world/entity/LivingEntity;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/LivingEntity;hasInfiniteMaterials()Z"),
            require = 1,
            allow = 1)
    private boolean eventtrail$noteSkippedShrink(LivingEntity entity, Operation<Boolean> original, int count) {
        boolean infinite = original.call(entity);
        if (infinite) CreativeSkips.skippedUse(entity, (ItemStack) (Object) this, count);
        return infinite;
    }
}
