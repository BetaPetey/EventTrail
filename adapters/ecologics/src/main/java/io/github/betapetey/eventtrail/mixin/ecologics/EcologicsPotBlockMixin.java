package io.github.betapetey.eventtrail.mixin.ecologics;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.ecologics.EcologicsPotActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "samebutdifferent.ecologics.block.PotBlock", remap = false)
abstract class EcologicsPotBlockMixin {
    @WrapMethod(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$potUse(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                    Player player, InteractionHand hand, BlockHitResult hit,
                                                    Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.ECOLOGICS, "hook:EcologicsPotBlockMixin.potUse", original,
                once -> EcologicsPotActions.potUse(((Object) this).getClass().getName(), stack, level, pos,
                        player, hand, once::call), stack, state, level, pos, player, hand, hit);
    }
}
