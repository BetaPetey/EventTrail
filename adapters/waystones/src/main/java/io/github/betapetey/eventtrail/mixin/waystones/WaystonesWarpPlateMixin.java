package io.github.betapetey.eventtrail.mixin.waystones;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.waystones.WaystonesWarpPlateActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.blay09.mods.waystones.block.WarpPlateBlock", remap = false)
abstract class WaystonesWarpPlateMixin {
    @Unique
    private static final String PUT = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";
    @Unique
    private static final String TAKE = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;";
    @WrapMethod(method = PUT, require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$put(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                Player player, InteractionHand hand, BlockHitResult hit,
                                                Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.WAYSTONES, "hook:WaystonesWarpPlateMixin.put", original, once -> {
            var click = WaystonesWarpPlateActions.beginPut(state, level, pos, player, hand, stack);
            boolean completed = false;
            try {
                completed = once.call().consumesAction();
            } finally {
                WaystonesWarpPlateActions.finish(click, completed);
            }
        }, stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = PUT, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;split(I)Lnet/minecraft/world/item/ItemStack;", remap = false),
            require = 0, expect = 0, remap = false)
    @HookSite(require = 2, expect = 2, allow = 2)
    private ItemStack eventtrail$splitShard(ItemStack source, int amount, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.WAYSTONES, "hook:WaystonesWarpPlateMixin.splitShard", original,
                once -> WaystonesWarpPlateActions.nativeSplit(source, amount, once::call), source, amount);
    }

    @WrapMethod(method = TAKE, require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$take(BlockState state, Level level, BlockPos pos, Player player,
                                             BlockHitResult hit, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.WAYSTONES, "hook:WaystonesWarpPlateMixin.take", original, once -> {
            var click = WaystonesWarpPlateActions.beginTake(state, level, pos, player);
            boolean completed = false;
            try {
                completed = once.call().consumesAction();
            } finally {
                WaystonesWarpPlateActions.finish(click, completed);
            }
        }, state, level, pos, player, hit);
    }

    @WrapOperation(method = TAKE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z", remap = false),
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$spawn(Level level, Entity entity, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.WAYSTONES, "hook:WaystonesWarpPlateMixin.spawn", original,
                once -> WaystonesWarpPlateActions.nativeSpawn(level, entity, once::call), level, entity);
    }
}
