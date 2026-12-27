package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.simibubi.create.content.logistics.depot.DepotBehaviour;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.depot.SharedDepotBlockMethods", remap = false)
public abstract class CreateDepotDirectStoreMixin {
    private static final String USE = "onUse(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";
    private static final String HAND_BACK = "Lnet/minecraft/world/entity/player/Inventory;"
            + "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;)V";
    private static final String DEPOT = "Lcom/simibubi/create/content/logistics/depot/DepotBehaviour;";

    @WrapMethod(method = USE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static ItemInteractionResult eventtrail$use(ItemStack stack, BlockState state, Level level, BlockPos pos,
            Player player, InteractionHand hand, BlockHitResult hit, Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.use", original,
                call -> PlayerActionScopes.observeCreateUse(player, level, pos, hand, stack, call::call),
                stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = HAND_BACK, ordinal = 0), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$returnHeld(Inventory recipient, ItemStack stack, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand,
            @Local DepotBehaviour depot) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.returnHeld", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            if (use == null || use.backing().primary() != depot || depot.getHeldItemStack() != stack) {
                call.call();
                return;
            }
            use.stageWithdrawal(stack, use.handoff(recipient, stack, call::call));
        }, recipient, stack);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = DEPOT + "removeHeldItem()V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$removeHeld(DepotBehaviour depot, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.removeHeld", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            ItemStack returned = use != null && use.backing().primary() == depot
                    ? use.takeWithdrawal(depot.getHeldItemStack()) : ItemStack.EMPTY;
            call.call();
            if (!returned.isEmpty() && depot.getHeldItemStack().isEmpty()) use.withdraw(returned);
        }, depot);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = HAND_BACK, ordinal = 1), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$returnOutput(Inventory recipient, ItemStack extracted, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand,
            @Local ItemStackHandler buffer) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.returnOutput", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            if (use == null || use.backing().secondary() != buffer) {
                call.call();
                return;
            }
            // The native call has already executed extractItem on this exact output buffer.
            use.withdraw(use.handoff(recipient, extracted, call::call));
        }, recipient, extracted);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = DEPOT
            + "setHeldItem(Lcom/simibubi/create/content/kinetics/belt/transport/TransportedItemStack;)V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$put(DepotBehaviour depot, TransportedItemStack transported, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.put", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            boolean offered = use != null && use.backing().primary() == depot && use.clickingStack(transported.stack);
            call.call();
            if (offered && depot.getHeldItemStack() == transported.stack) use.stageDeposit(transported.stack.copy());
        }, depot, transported);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;"
            + "setItemInHand(Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/item/ItemStack;)V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$clearHand(Player player, InteractionHand hand, ItemStack replacement,
            Operation<Void> original, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local DepotBehaviour depot) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateDepotDirectStoreMixin.clearHand", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            ItemStack offered = use == null ? ItemStack.EMPTY : use.takeDeposit();
            boolean accepted = !offered.isEmpty() && use.backing().primary() == depot && replacement.isEmpty()
                    && use.clickingStack(depot.getHeldItemStack())
                    && ItemStack.matches(offered, depot.getHeldItemStack());
            call.call();
            if (accepted) use.deposit(offered, ItemStack.EMPTY, offered);
        }, player, hand, replacement);
    }
}
