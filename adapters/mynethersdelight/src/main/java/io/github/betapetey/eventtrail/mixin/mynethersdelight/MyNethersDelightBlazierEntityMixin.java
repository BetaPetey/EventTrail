package io.github.betapetey.eventtrail.mixin.mynethersdelight;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mynethersdelight.BlazierActions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.soytutta.mynethersdelight.common.block.entity.BlazierBlockEntity", remap = false)
abstract class MyNethersDelightBlazierEntityMixin {
    @WrapMethod(method = "placeFood(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;I)Z",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$placeFood(LivingEntity entity, ItemStack stack, int count, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.MY_NETHERS_DELIGHT, "hook:MyNethersDelightBlazierEntityMixin.placeFood", original,
                once -> {
                    BlockEntity blazier = (BlockEntity) (Object) this;
                    BlazierActions.place(entity, blazier.getLevel(), blazier.getBlockPos(), stack, once::call);
                }, entity, stack, count);
    }
}
