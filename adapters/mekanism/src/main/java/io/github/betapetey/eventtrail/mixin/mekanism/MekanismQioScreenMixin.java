package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismQioActions;
import mekanism.common.content.qio.QIOFrequency;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** A shift-click, and a shift double click, that send the player's own items into the QIO. */
@Pseudo
@Mixin(targets = "mekanism.common.inventory.container.QIOItemViewerContainer", remap = false)
abstract class MekanismQioScreenMixin {
    @WrapOperation(method = "quickMoveStack(Lnet/minecraft/world/entity/player/Player;I)"
                    + "Lnet/minecraft/world/item/ItemStack;",
            at = @At(value = "INVOKE", target = "Lmekanism/common/content/qio/QIOFrequency;addItem"
                    + "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$shiftPut(QIOFrequency frequency, ItemStack stack, Operation<ItemStack> original,
                                    @Local(argsOnly = true) Player player) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioScreenMixin.shiftPut", original,
                once -> MekanismQioActions.put(player, stack, once::call), frequency, stack);
    }

    @WrapOperation(method = "handleDoDoubleClickTransfer(Lnet/minecraft/world/entity/player/Player;"
                    + "Lmekanism/common/inventory/container/slot/InsertableSlot;"
                    + "Lmekanism/common/content/qio/QIOFrequency;)V",
            at = @At(value = "INVOKE", target = "Lmekanism/common/content/qio/QIOFrequency;addItem"
                    + "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$doubleClickPut(QIOFrequency frequency, ItemStack stack, Operation<ItemStack> original,
                                    @Local(argsOnly = true) Player player) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioScreenMixin.doubleClickPut", original,
                once -> MekanismQioActions.put(player, stack, once::call), frequency, stack);
    }
}
