package io.github.betapetey.eventtrail.mixin.createtweakedcontrollers;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createtweakedcontrollers.CreateTweakedControllersActions;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.getitemfromblock.create_tweaked_controllers.item.TweakedLinkedControllerItem", remap = false)
abstract class TweakedLinkedControllerItemMixin {
    @WrapMethod(method = "onItemUseFirst(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$controllerUse(ItemStack stack, UseOnContext context,
                                                        Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLinkedControllerItemMixin.controllerUse", original,
                once -> CreateTweakedControllersActions.itemUse(stack, context, once::call), stack, context);
    }
}
