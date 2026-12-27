package io.github.betapetey.eventtrail.mixin.mynethersdelight;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mynethersdelight.BlazierActions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.world.InteractionHand;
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
@Mixin(targets = "com.soytutta.mynethersdelight.common.block.BlazierBlock", remap = false)
abstract class MyNethersDelightBlazierBlockMixin {
    @WrapMethod(method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$blazierTake(BlockState state, Level level, BlockPos pos, Player player,
                                                    BlockHitResult hit, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.MY_NETHERS_DELIGHT, "hook:MyNethersDelightBlazierBlockMixin.blazierTake", original,
                once -> {
                    var interaction = player.isShiftKeyDown() && player.getItemInHand(InteractionHand.MAIN_HAND).isEmpty()
                            ? BlazierActions.beginInteraction(level, pos, player) : null;
                    boolean consumed = false;
                    try {
                        InteractionResult result = once.call();
                        consumed = result != null && result.consumesAction();
                    } finally {
                        BlazierActions.finishInteraction(interaction, consumed);
                    }
                }, state, level, pos, player, hit);
    }

    @WrapOperation(method = "useWithoutItem", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/Containers;dropContents(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/NonNullList;)V",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$blazierDump(Level level, BlockPos pos, NonNullList<ItemStack> items, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MY_NETHERS_DELIGHT, "hook:MyNethersDelightBlazierBlockMixin.blazierDump", original,
                once -> BlazierActions.dump(level, pos, items, once::call), level, pos, items);
    }
}
