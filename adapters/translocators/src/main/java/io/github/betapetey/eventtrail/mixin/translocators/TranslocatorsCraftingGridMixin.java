package io.github.betapetey.eventtrail.mixin.translocators;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.translocators.TranslocatorsGridActions;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "codechicken.translocators.tile.TileCraftingGrid", remap = false)
abstract class TranslocatorsCraftingGridMixin {
    @Shadow public ItemStack[] items;

    @WrapMethod(method = "activate(ILnet/minecraft/world/entity/player/Player;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$activate(int slot, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TRANSLOCATORS, "hook:TranslocatorsCraftingGridMixin.activate", original,
                once -> TranslocatorsGridActions.activate((BlockEntity) (Object) this, items, slot, player, once::call),
                slot, player);
    }

    @WrapOperation(method = "activate(ILnet/minecraft/world/entity/player/Player;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;removeItem(II)Lnet/minecraft/world/item/ItemStack;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$removeOne(Inventory receiver, int slot, int count, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.TRANSLOCATORS, "hook:TranslocatorsCraftingGridMixin.removeOne", original,
                once -> TranslocatorsGridActions.removeOne(receiver, slot, count, once::call), receiver, slot, count);
    }

    @WrapMethod(method = "giveOrDropItem(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$giveOrDrop(ItemStack stack, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TRANSLOCATORS, "hook:TranslocatorsCraftingGridMixin.giveOrDrop", original,
                once -> TranslocatorsGridActions.giveOrDrop(stack, player, once::call), stack, player);
    }

    @WrapOperation(method = "giveOrDropItem(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$giveStack(Inventory receiver, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.TRANSLOCATORS, "hook:TranslocatorsCraftingGridMixin.giveStack", original,
                once -> TranslocatorsGridActions.give(receiver, stack, once::call), receiver, stack);
    }
}
