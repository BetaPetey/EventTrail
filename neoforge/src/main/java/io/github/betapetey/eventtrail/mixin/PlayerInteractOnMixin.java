package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.events.platform.CreativeSkips;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Player.class)
abstract class PlayerInteractOnMixin {
    @WrapOperation(
            method = "interactOn(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/InteractionHand;)"
                    + "Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;setCount(I)V", ordinal = 0),
            require = 1,
            allow = 1)
    private void eventtrail$noteRestoredHand(ItemStack hand, int count, Operation<Void> original,
                                             @Local(ordinal = 1) ItemStack copy) {
        CreativeSkips.restoredUse((Player) (Object) this, copy, count, hand.getCount());
        original.call(hand, count);
    }

    @WrapOperation(
            method = "interactOn(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/InteractionHand;)"
                    + "Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;interactLivingEntity("
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/entity/LivingEntity;"
                    + "Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;"),
            require = 1,
            allow = 1)
    private InteractionResult eventtrail$observeUseOnCopy(ItemStack stack, Player player, LivingEntity target,
                                                         InteractionHand hand, Operation<InteractionResult> original,
                                                         @Local(ordinal = 1) ItemStack copy) {
        if (stack != copy || !CreativeSkips.watching(player)) return original.call(stack, player, target, hand);
        ItemStack before = copy.copy();
        InteractionResult result = original.call(stack, player, target, hand);
        CreativeSkips.restoredUse(player, before, before.getCount(), copy.getCount());
        return result;
    }
}
