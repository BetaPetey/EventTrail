package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateItemHatchActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.itemHatch.ItemHatchBlock", remap = false)
public abstract class CreateItemHatchMixin {
    private static final String USE = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";

    @WrapMethod(method = USE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$click(ItemStack held, BlockState state, Level level, BlockPos pos,
            Player player, InteractionHand hand, BlockHitResult hit, Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateItemHatchMixin.click", original,
                call -> CreateItemHatchActions.click(level, pos,
                        pos.relative(state.getValue(HorizontalDirectionalBlock.FACING)), player, call::call),
                held, state, level, pos, player, hand, hit);
    }

    /** Create asks twice: first a trial, then the insert that counts. */
    @WrapOperation(method = USE,
            at = @At(value = "INVOKE", ordinal = 1, target = "Lnet/neoforged/neoforge/items/ItemHandlerHelper;"
                    + "insertItemStacked(Lnet/neoforged/neoforge/items/IItemHandler;"
                    + "Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/item/ItemStack;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$insert(IItemHandler behind, ItemStack offered, boolean simulate,
            Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateItemHatchMixin.insert", original,
                call -> CreateItemHatchActions.insert(offered, simulate, call::call), behind, offered, simulate);
    }
}
