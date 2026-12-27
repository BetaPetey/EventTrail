package io.github.betapetey.eventtrail.mixin.snowrealmagic;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.snowrealmagic.SnowRealMagicCoveredBreak;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Observes the covered block's loot and the successful replacement with plain snow. */
@Pseudo
@Mixin(targets = "snownee.snow.block.SRMSnowLayerBlock", remap = false)
abstract class SnowRealMagicAttackMixin {
    @WrapMethod(method = "attack(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$attack(BlockState state, Level level, BlockPos pos, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SNOW_REAL_MAGIC, "hook:SnowRealMagicAttackMixin.attack", original,
                once -> SnowRealMagicCoveredBreak.attack(state, level, pos, player, once::call),
                state, level, pos, player);
    }

    @WrapOperation(method = "attack(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/Block;dropResources(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/item/ItemStack;)V",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$covered(BlockState covered, Level level, BlockPos pos, BlockEntity blockEntity,
                                   Entity entity, ItemStack tool, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SNOW_REAL_MAGIC, "hook:SnowRealMagicAttackMixin.covered", original,
                once -> SnowRealMagicCoveredBreak.covered(covered, level, pos, blockEntity, entity, tool, once::call),
                covered, level, pos, blockEntity, entity, tool);
    }

    @WrapOperation(method = "attack(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$snowed(Level level, BlockPos pos, BlockState newState, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SNOW_REAL_MAGIC, "hook:SnowRealMagicAttackMixin.snowed", original,
                once -> SnowRealMagicCoveredBreak.replaced(level, pos, newState, once::call), level, pos, newState);
    }
}
