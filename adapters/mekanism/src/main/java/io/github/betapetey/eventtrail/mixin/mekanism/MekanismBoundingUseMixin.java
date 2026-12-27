package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Observes the one call that hands an empty-handed use of a side block to its machine's main block. */
@Pseudo
@Mixin(targets = "mekanism.common.block.BlockBounding", remap = false)
abstract class MekanismBoundingUseMixin {
    @WrapOperation(
            method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;useWithoutItem"
                    + "(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
                    ordinal = 0, remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$forwardUse(BlockState main, Level level, Player player, BlockHitResult hit,
                                                    Operation<InteractionResult> original, BlockState side,
                                                    Level callbackLevel, BlockPos helper, Player callbackPlayer,
                                                    BlockHitResult clicked) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismBoundingUseMixin.forwardUse", original,
                once -> {
                    if (level instanceof ServerLevel server && player instanceof ServerPlayer actor) {
                        UniversalContainerTracker.withDigitalMinerBoundingForward(actor, server, helper,
                                hit.getBlockPos(), main, once::call);
                    } else {
                        once.call();
                    }
                }, main, level, player, hit);
    }
}
