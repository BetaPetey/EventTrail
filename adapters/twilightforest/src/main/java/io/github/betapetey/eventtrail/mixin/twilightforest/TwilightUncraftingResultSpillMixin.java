package io.github.betapetey.eventtrail.mixin.twilightforest;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** The result slot's native spill, after the inventory move and result onTake. */
@Pseudo
@Mixin(targets = "twilightforest.inventory.UncraftingMenu", remap = false)
abstract class TwilightUncraftingResultSpillMixin {
    @WrapOperation(
            method = "quickMoveStack(Lnet/minecraft/world/entity/player/Player;I)Lnet/minecraft/world/item/ItemStack;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Player;drop(Lnet/minecraft/world/item/ItemStack;Z)"
                            + "Lnet/minecraft/world/entity/item/ItemEntity;",
                    remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemEntity eventtrail$spillResult(
            Player player, ItemStack residual, boolean thrower, Operation<ItemEntity> original) {
        return HookGuard.wrap(AdapterKey.TWILIGHT_FOREST, "hook:TwilightUncraftingResultSpillMixin.spillResult",
                original,
                once -> NeoForgeItemDropAuditBridge.twilightResultSpill(
                        (AbstractContainerMenu) (Object) this, player, residual, once::call),
                player, residual, thrower);
    }
}
