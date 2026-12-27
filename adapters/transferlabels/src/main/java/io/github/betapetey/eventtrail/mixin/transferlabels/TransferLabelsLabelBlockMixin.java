package io.github.betapetey.eventtrail.mixin.transferlabels;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.transferlabels.TransferLabelsRemovals;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Wraps the three giveItemToPlayer calls in LabelBlock.remove to capture what was actually handed over. */
@Pseudo
@Mixin(targets = "com.buuz135.transfer_labels.storage.LabelBlock", remap = false)
abstract class TransferLabelsLabelBlockMixin {
    @WrapOperation(method = "remove(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/core/Direction;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/items/ItemHandlerHelper;giveItemToPlayer("
                            + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 3, expect = 3, allow = 3)
    private void eventtrail$handOver(Player player, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TRANSFER_LABELS, "hook:TransferLabelsLabelBlockMixin.handOver", original,
                once -> TransferLabelsRemovals.handOver(player, stack, once::call), player, stack);
    }
}
