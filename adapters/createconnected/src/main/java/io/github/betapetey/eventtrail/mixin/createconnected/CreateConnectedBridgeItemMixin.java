package io.github.betapetey.eventtrail.mixin.createconnected;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.createconnected.CreateConnectedBridgeTickets;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.hlysine.create_connected.content.kineticbridge.KineticBridgeBlockItem", remap = false)
abstract class CreateConnectedBridgeItemMixin {
    @WrapMethod(method = "place(Lnet/minecraft/world/item/context/BlockPlaceContext;)Lnet/minecraft/world/InteractionResult;",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$placed(BlockPlaceContext context, Operation<InteractionResult> original) {
        Block expected = null;
        BlockState before = null;
        try {
            if (context != null) {
                if (context.getItemInHand().getItem() instanceof BlockItem blockItem) {
                    expected = blockItem.getBlock();
                }
                before = context.getLevel().getBlockState(context.getClickedPos());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(AdapterKey.CREATE_CONNECTED, "hook:CreateConnectedBridgeTickets.read", failure);
        }
        Block expectedBlock = expected;
        BlockState beforeState = before;
        return HookGuard.wrap(AdapterKey.CREATE_CONNECTED, "hook:CreateConnectedBridgeItemMixin.placed", original,
                once -> CreateConnectedBridgeTickets.placed(context, expectedBlock, beforeState, once::call), context);
    }
}
