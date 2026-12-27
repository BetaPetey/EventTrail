package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.processing.basin.BasinBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateDirectStoreReader;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.processing.basin.BasinBlock", remap = false)
public abstract class CreateBasinDirectStoreMixin {
    private static final String USE = "lambda$useItemOn$1(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/core/BlockPos;"
            + "Lcom/simibubi/create/content/processing/basin/BasinBlockEntity;)Lnet/minecraft/world/ItemInteractionResult;";

    @WrapMethod(method = USE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static ItemInteractionResult eventtrail$use(ItemStack stack, Level level, Player player,
            InteractionHand hand, BlockPos pos, BasinBlockEntity basin, Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBasinDirectStoreMixin.use", original,
                call -> PlayerActionScopes.observeCreateUse(player, level, pos, hand, stack, call::call),
                stack, level, player, hand, pos, basin);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;"
            + "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$returnSlot(Inventory recipient, ItemStack stack, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand,
            @Local(argsOnly = true) BasinBlockEntity basin, @Local IItemHandlerModifiable combined) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBasinDirectStoreMixin.returnSlot", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            if (use == null || use.holder() != basin || use.backing().tertiary() != combined) {
                call.call();
                return;
            }
            use.stageWithdrawal(stack, use.handoff(recipient, stack, call::call));
        }, recipient, stack);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/items/"
            + "IItemHandlerModifiable;setStackInSlot(ILnet/minecraft/world/item/ItemStack;)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$clearSlot(IItemHandlerModifiable combined, int slot, ItemStack empty,
            Operation<Void> original, @Local(argsOnly = true) Player player, @Local(argsOnly = true) Level level,
            @Local(argsOnly = true) BlockPos pos, @Local(argsOnly = true) InteractionHand hand,
            @Local(argsOnly = true) BasinBlockEntity basin) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBasinDirectStoreMixin.clearSlot", original, call -> {
            var use = PlayerActionScopes.currentCreateUse(player, level, pos, hand);
            ItemStack returned = ItemStack.EMPTY;
            if (use != null && use.holder() == basin && use.backing().tertiary() == combined
                    && empty.isEmpty() && slot >= 0 && slot < combined.getSlots()) {
                ItemStack source = combined.getStackInSlot(slot);
                if (CreateDirectStoreReader.basinSlot(use, basin, combined, slot, source)) {
                    returned = use.takeWithdrawal(source);
                }
            }
            call.call();
            if (!returned.isEmpty() && combined.getStackInSlot(slot).isEmpty()) use.withdraw(returned);
        }, combined, slot, empty);
    }
}
