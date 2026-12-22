package io.github.betapetey.eventtrail.mixin.createaddition;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Brackets the output and input delivery calls of the native Rolling Mill click. */
@Pseudo
@Mixin(targets = "com.mrh0.createaddition.blocks.rolling_mill.RollingMillBlock", remap = false)
abstract class CreateAdditionRollingMillReturnMixin {
    @WrapOperation(method = "lambda$useItemOn$0(Lnet/minecraft/world/entity/player/Player;"
            + "Lcom/mrh0/createaddition/blocks/rolling_mill/RollingMillBlockEntity;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;"
                    + "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 2, expect = 2, allow = 2)
    private static void eventtrail$returnStack(Inventory inventory, ItemStack stack, Operation<Void> original,
            Player actor,
            @Local ItemStackHandler handler, @Local int slot) {
        HookGuard.wrap(AdapterKey.CREATE_ADDITION, "hook:CreateAdditionRollingMillReturnMixin.returnStack", original,
                once -> DirectStoreActions.observeRollingMillReturn(
                        inventory, stack, actor, handler, slot, once::call),
                inventory, stack);
    }
}
