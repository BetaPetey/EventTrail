package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Observes a harvested helper's own native removal, and in it the helper's removal of its main block. */
@Pseudo
@Mixin(targets = "mekanism.common.block.BlockBounding", remap = false)
abstract class MekanismBoundingDeferredRemovalMixin {
    @WrapOperation(
            method = "playerDestroy(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/world/item/ItemStack;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;removeBlock"
                    + "(Lnet/minecraft/core/BlockPos;Z)Z", ordinal = 0, remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$removeHarvestedSide(Level level, BlockPos helper, boolean moving,
                                                   Operation<Boolean> original, Level callbackLevel, Player player,
                                                   BlockPos clicked, BlockState state, BlockEntity tile, ItemStack tool) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismBoundingDeferredRemovalMixin.removeHarvestedSide",
                original, once -> PlayerActionScopes.observeMekanismHarvestRemoval(level, player, helper, once::call),
                level, helper, moving);
    }

    @WrapOperation(
            method = "onRemove(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;removeBlock"
                    + "(Lnet/minecraft/core/BlockPos;Z)Z", ordinal = 0, remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$removeMain(Level level, BlockPos main, boolean moving, Operation<Boolean> original,
                                          BlockState state, Level callbackLevel, BlockPos helper,
                                          BlockState replacement, boolean movedByPiston) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismBoundingDeferredRemovalMixin.removeMain", original,
                once -> PlayerActionScopes.observeMekanismDeferredRemoval(level, main, helper, state, replacement,
                        movedByPiston || level != callbackLevel, once::call), level, main, moving);
    }
}
