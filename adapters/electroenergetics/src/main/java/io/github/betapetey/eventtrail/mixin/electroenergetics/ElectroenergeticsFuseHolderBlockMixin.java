package io.github.betapetey.eventtrail.mixin.electroenergetics;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.electroenergetics.ElectroenergeticsDirectActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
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
@Mixin(targets = "com.george_vi.electroenergetics.content.fuse.FuseHolderBlock", remap = false)
abstract class ElectroenergeticsFuseHolderBlockMixin {
    private static final String USE = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";

    @WrapMethod(method = USE, remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$fuseUse(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                 Player player, InteractionHand hand, BlockHitResult hit,
                                                 Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsFuseHolderBlockMixin.fuseUse", original,
                once -> ElectroenergeticsDirectActions.use(((Object) this).getClass().getName(), stack, level, pos,
                        player, hand, once::call), stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$fuseShrink(ItemStack stack, int count, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsFuseHolderBlockMixin.fuseShrink", original,
                once -> ElectroenergeticsDirectActions.shrink(stack, count, once::call), stack, count);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Inventory;"
                    + "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$fuseTakeBack(Inventory inventory, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsFuseHolderBlockMixin.fuseTakeBack",
                original, once -> ElectroenergeticsDirectActions.takeBack(inventory, stack, once::call),
                inventory, stack);
    }
}
