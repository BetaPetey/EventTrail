package io.github.betapetey.eventtrail.mixin.createtweakedcontrollers;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createtweakedcontrollers.CreateTweakedControllersActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.getitemfromblock.create_tweaked_controllers.block.TweakedLecternControllerBlock", remap = false)
abstract class TweakedLecternBlockMixin {
    @WrapMethod(method = "replaceLectern(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$lecternDock(BlockState state, Level level, BlockPos pos, ItemStack stack,
                                        Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockMixin.lecternDock", original,
                once -> CreateTweakedControllersActions.dock(this, level, pos, stack, once::call),
                state, level, pos, stack);
    }

    @WrapMethod(method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$lecternTake(BlockState state, Level level, BlockPos pos, Player player,
                                                      BlockHitResult hit, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockMixin.lecternTake", original,
                once -> CreateTweakedControllersActions.takeOut(this, level, pos, player, once::call),
                state, level, pos, player, hit);
    }

    @WrapOperation(method = "replaceWithLectern(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$lecternReplace(Level level, BlockPos pos, BlockState replacement,
                                              Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.CREATE_TWEAKED_CONTROLLERS, "hook:TweakedLecternBlockMixin.lecternReplace", original,
                once -> CreateTweakedControllersActions.takeReplace(this, level, pos, replacement, once::call),
                level, pos, replacement);
    }
}
