package io.github.betapetey.eventtrail.mixin.foundation;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.foundation.FoundationStorageActions;
import io.github.betapetey.eventtrail.inventory.adapters.foundation.FoundationStorageActions.Source;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.satisfy.vinery.core.block.WineBottleBlock", remap = false)
abstract class VineryWineBottleBlockMixin {
    @WrapMethod(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$use(ItemStack held, BlockState state, Level level, BlockPos pos,
                                                  Player player, InteractionHand hand, BlockHitResult hit,
                                                  Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.VINERY, "hook:VineryWineBottleBlockMixin.use", original,
                once -> FoundationStorageActions.use(Source.VINERY_BOTTLE, held, state, level, pos, player,
                        hand, once::call), held, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;split(I)Lnet/minecraft/world/item/ItemStack;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$depositOne(ItemStack receiver, int count, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.VINERY, "hook:VineryWineBottleBlockMixin.depositOne", original,
                once -> FoundationStorageActions.deposit(receiver, count, once::call), receiver, count);
    }

    @WrapOperation(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$giveStack(Inventory receiver, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.VINERY, "hook:VineryWineBottleBlockMixin.giveStack", original,
                once -> FoundationStorageActions.give(receiver, stack, once::call), receiver, stack);
    }

    @WrapOperation(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Player;drop(Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/entity/item/ItemEntity;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemEntity eventtrail$dropStack(Player receiver, ItemStack stack, boolean flag,
                                           Operation<ItemEntity> original) {
        return HookGuard.wrap(AdapterKey.VINERY, "hook:VineryWineBottleBlockMixin.dropStack", original,
                once -> FoundationStorageActions.drop(receiver, stack, flag, once::call), receiver, stack, flag);
    }
}
