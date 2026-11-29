package io.github.betapetey.eventtrail.mixin.createtweakedcontrollers;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createtweakedcontrollers.CreateTweakedControllersActions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.getitemfromblock.create_tweaked_controllers.block.TweakedLecternControllerBlockEntity", remap = false)
abstract class TweakedLecternBlockEntityMixin {
    @WrapMethod(method = "swapControllers(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/level/block/state/BlockState;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$controllerSwap(ItemStack stack, Player player, InteractionHand hand, BlockState state,
                                           Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockEntityMixin.controllerSwap", original,
                once -> CreateTweakedControllersActions.swap(this, stack, player, hand, once::call),
                stack, player, hand, state);
    }

    @WrapMethod(method = "dropController(Lnet/minecraft/world/level/block/state/BlockState;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$controllerDrop(BlockState state, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockEntityMixin.controllerDrop", original,
                once -> CreateTweakedControllersActions.dropController(this, once::call), state);
    }

    @WrapOperation(method = "swapControllers(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/level/block/state/BlockState;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Player;setItemInHand(Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$controllerHandBack(Player player, InteractionHand hand, ItemStack stack,
                                               Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockEntityMixin.controllerHandBack", original,
                once -> CreateTweakedControllersActions.handBack(player, hand, stack, once::call), player, hand, stack);
    }

    @WrapOperation(method = "dropController(Lnet/minecraft/world/level/block/state/BlockState;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$controllerSpawn(Level level, Entity entity, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockEntityMixin.controllerSpawn", original,
                once -> CreateTweakedControllersActions.spawn(level, entity, once::call), level, entity);
    }
}
