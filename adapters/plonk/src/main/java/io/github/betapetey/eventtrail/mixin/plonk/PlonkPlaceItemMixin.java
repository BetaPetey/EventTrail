package io.github.betapetey.eventtrail.mixin.plonk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.plonk.PlonkPlacedItemsActions;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Wraps the one ItemStack.useOn call in Plonk's place-item payload to observe the pile and held stack. */
@Pseudo
@Mixin(targets = "com.breakinblocks.plonk.common.packet.PacketPlaceItem", remap = false)
abstract class PlonkPlaceItemMixin {
    @WrapOperation(method = "handle(Lcom/breakinblocks/plonk/common/packet/PacketPlaceItem;Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;useOn(Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static InteractionResult eventtrail$placeUse(ItemStack stack, UseOnContext context,
                                                        Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.PLONK, "hook:PlonkPlaceItemMixin.placeUse", original,
                once -> PlonkPlacedItemsActions.use(stack, context, once::call), stack, context);
    }
}
