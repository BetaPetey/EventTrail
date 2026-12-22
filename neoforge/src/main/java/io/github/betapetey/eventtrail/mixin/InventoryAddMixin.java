package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.CreativeSkips;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Inventory.class)
abstract class InventoryAddMixin {
    @Shadow @Final public Player player;

    @WrapOperation(
            method = "add(ILnet/minecraft/world/item/ItemStack;)Z",
            at = {
                    @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;setCount(I)V", ordinal = 0),
                    @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;setCount(I)V", ordinal = 3)
            },
            require = 2,
            expect = 2,
            allow = 2)
    private void eventtrail$noteDiscardedTake(ItemStack stack, int count, Operation<Void> original) {
        CreativeSkips.discardedTake(player, stack);
        original.call(stack, count);
    }
}
