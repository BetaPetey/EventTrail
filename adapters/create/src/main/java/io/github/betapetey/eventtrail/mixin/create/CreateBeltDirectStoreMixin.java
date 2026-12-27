package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.kinetics.belt.behaviour.TransportedItemStackHandlerBehaviour.TransportedResult;
import com.simibubi.create.content.kinetics.belt.transport.BeltInventory;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateDirectStoreReader;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Function;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.kinetics.belt.BeltBlock", remap = false)
public abstract class CreateBeltDirectStoreMixin {
    private static final String USE = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";

    @WrapMethod(method = USE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$use(ItemStack stack, BlockState state, Level level, BlockPos pos,
            Player player, InteractionHand hand, BlockHitResult hit, Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBeltDirectStoreMixin.use", original,
                call -> PlayerActionScopes.observeCreateUse(player, level, pos, hand, stack, call::call),
                stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/items/IItemHandler;"
            + "insertItem(ILnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/item/ItemStack;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$acceptPackage(IItemHandler handler, int slot, ItemStack stack, boolean simulate,
            Operation<ItemStack> original, @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand,
            @Local(argsOnly = true) ItemStack held) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBeltDirectStoreMixin.acceptPackage", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            ItemStack offered = use != null && use.clickingStack(held) && !simulate && slot == 0
                    && ItemStack.matches(stack, held) && CreateDirectStoreReader.beltHandler(use, handler)
                    ? stack.copy() : ItemStack.EMPTY;
            ItemStack remainder = call.call();
            // Native use consumes one held package only on an empty remainder.
            if (!offered.isEmpty() && remainder != null && remainder.isEmpty()
                    && PlayerActionScopes.currentCreateUse(player, level, pos, hand) == use
                    && CreateDirectStoreReader.beltHandler(use, handler)) use.stageDeposit(offered);
        }, handler, slot, stack, simulate);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V", ordinal = 0),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$consumePackage(ItemStack held, int count, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBeltDirectStoreMixin.consumePackage", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            ItemStack offer = use == null ? ItemStack.EMPTY : use.takeDeposit();
            ItemStack before = !offer.isEmpty() && count == 1 && use.clickingStack(held)
                    ? held.copy() : ItemStack.EMPTY;
            call.call();
            if (!before.isEmpty()) use.deposit(offer, ItemStack.EMPTY, before);
        }, held, count);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/kinetics/belt/transport/BeltInventory;"
                    + "applyToEachWithin(FFLjava/util/function/Function;)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$takeOnSegment(BeltInventory inventory, float center, float distance,
            Function<TransportedItemStack, TransportedResult> take, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand) {
        // The guard keeps this very array and calls Create with it, so the body swaps the function in place.
        Object[] callArgs = {inventory, center, distance, take};
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBeltDirectStoreMixin.takeOnSegment", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            if (use != null && hand == InteractionHand.MAIN_HAND && player.getMainHandItem().isEmpty()
                    && CreateDirectStoreReader.beltWindow(use, inventory, center, distance)) {
                Function<TransportedItemStack, TransportedResult> observed = transported ->
                        HookGuard.<TransportedResult>wrap(AdapterKey.CREATE,
                                "hook:CreateBeltDirectStoreMixin.takeOnSegment", args -> take.apply(transported),
                                taken -> {
                                    if (PlayerActionScopes.currentCreateUse(player, level, pos, hand) != use
                                            || !CreateDirectStoreReader.beltWindow(use, inventory, center, distance)) {
                                        taken.call();
                                        return;
                                    }
                                    ItemStack returned = use.handoff(player.getInventory(), transported.stack,
                                            taken::call);
                                    if (taken.call() == TransportedResult.removeItem()
                                            && PlayerActionScopes.currentCreateUse(player, level, pos, hand) == use
                                            && CreateDirectStoreReader.beltWindow(use, inventory, center, distance)) {
                                        use.withdraw(returned);
                                    }
                                });
                callArgs[3] = observed;
            }
            call.call();
        }, callArgs);
    }
}
