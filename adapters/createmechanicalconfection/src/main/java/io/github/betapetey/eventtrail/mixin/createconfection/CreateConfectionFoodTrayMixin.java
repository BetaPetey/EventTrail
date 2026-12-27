package io.github.betapetey.eventtrail.mixin.createconfection;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createconfection.CreateConfectionTrayActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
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
@Mixin(targets = "com.upo.createmechanicalconfection.content.blocks.foodtray.FoodTrayBlock", remap = false)
abstract class CreateConfectionFoodTrayMixin {
    @WrapMethod(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$trayPut(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                     Player player, InteractionHand hand, BlockHitResult hit,
                                                     Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_MECHANICAL_CONFECTION, "hook:CreateConfectionFoodTrayMixin.trayPut",
                original, once -> {
                    var interaction = hand == InteractionHand.MAIN_HAND
                            ? CreateConfectionTrayActions.beginInteraction(level, pos, player) : null;
                    boolean consumed = false;
                    try {
                        ItemInteractionResult result = once.call();
                        consumed = result == ItemInteractionResult.SUCCESS || result == ItemInteractionResult.CONSUME;
                    } finally {
                        CreateConfectionTrayActions.finishInteraction(interaction, consumed);
                    }
                }, stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = "useItemOn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V", remap = false),
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$trayDeposit(ItemStack stack, int amount, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_MECHANICAL_CONFECTION, "hook:CreateConfectionFoodTrayMixin.trayDeposit",
                original, once -> CreateConfectionTrayActions.deposit(stack, amount, once::call), stack, amount);
    }

    @WrapMethod(method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$trayTake(BlockState state, Level level, BlockPos pos, Player player,
                                                   BlockHitResult hit, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_MECHANICAL_CONFECTION, "hook:CreateConfectionFoodTrayMixin.trayTake",
                original, once -> {
                    var interaction = player.getItemInHand(InteractionHand.MAIN_HAND).isEmpty()
                            ? CreateConfectionTrayActions.beginInteraction(level, pos, player) : null;
                    boolean consumed = false;
                    try {
                        InteractionResult result = once.call();
                        consumed = result != null && result.consumesAction();
                    } finally {
                        CreateConfectionTrayActions.finishInteraction(interaction, consumed);
                    }
                }, state, level, pos, player, hit);
    }

    @WrapOperation(method = "useWithoutItem", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Inventory;placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;)V",
            remap = false), require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$trayWithdraw(Inventory inventory, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_MECHANICAL_CONFECTION, "hook:CreateConfectionFoodTrayMixin.trayWithdraw",
                original, once -> CreateConfectionTrayActions.withdraw(inventory, stack, once::call), inventory, stack);
    }
}
