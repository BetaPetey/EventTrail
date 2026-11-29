package io.github.betapetey.eventtrail.mixin.berrypouch;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.berrypouch.BerryPouchHarvestActions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.github.flandre923.berrypouch.item.ApricornBasketItem", remap = false)
abstract class BerryPouchHarvestMixin {
    @WrapMethod(method = "handleRightClickBlock(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/core/BlockPos;)Z",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$click(ServerPlayer player, InteractionHand hand, BlockPos pos,
                                             Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.click", original,
                once -> BerryPouchHarvestActions.click(player, hand, pos, once::call), player, hand, pos);
    }

    @WrapMethod(method = "collectBerryDrops(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)J",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private long eventtrail$berryPosition(ServerLevel level, Player player, BlockPos pos, BlockState state,
                                          Operation<Long> original) {
        return HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.berryPosition", original,
                once -> BerryPouchHarvestActions.position(false, level, player, null, pos, once::call),
                level, player, pos, state);
    }

    @WrapMethod(method = "collectApricornDrops(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)J",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private long eventtrail$apricornPosition(ServerLevel level, Player player, ItemStack basket, BlockPos pos,
                                             BlockState state, Operation<Long> original) {
        return HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.apricornPosition", original,
                once -> BerryPouchHarvestActions.position(true, level, player, basket, pos, once::call),
                level, player, basket, pos, state);
    }

    @WrapMethod(method = "moveToEquippedPouch(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$pouch(Player player, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.pouch", original,
                once -> BerryPouchHarvestActions.pouch(player, stack, once::call), player, stack);
    }

    @WrapOperation(method = "routeBerryDrop(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)J",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$inventory(Inventory inventory, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.inventory", original,
                once -> BerryPouchHarvestActions.inventory(inventory, stack, once::call), inventory, stack);
    }

    @WrapOperation(method = "collectApricornDrops(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)J",
            at = @At(value = "INVOKE",
                    target = "Lcom/github/flandre923/berrypouch/item/pouch/ApricornBasketStorage;add(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/Item;J)J",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private long eventtrail$basket(ItemStack basket, Item item, long amount, Operation<Long> original) {
        return HookGuard.wrap(AdapterKey.BERRY_POUCH, "hook:BerryPouchHarvestMixin.basket", original,
                once -> BerryPouchHarvestActions.basket(basket, item, amount, once::call), basket, item, amount);
    }
}
