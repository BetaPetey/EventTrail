package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.draconicevolution.DraconicEnderCollectionReceipts;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Measures the exact bulk insertion into the acting player's personal Ender Chest. */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.api.modules.entities.EnderCollectionEntity", remap = false)
abstract class DraconicEnderCollectionReceiptMixin {
    @WrapOperation(method = "insertStacks(Lnet/minecraft/world/entity/player/Player;Ljava/util/Collection;"
            + "Lcom/brandon3055/brandonscore/api/power/IOPStorage;)Ljava/util/List;",
            at = @At(value = "INVOKE", target = "Lcodechicken/lib/inventory/InventoryUtils;"
                    + "insertItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/item/ItemStack;Z)I"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private int eventtrail$personalDeposit(Container backing, ItemStack offered, boolean simulate,
            Operation<Integer> original, @Local(argsOnly = true) Player player) {
        return HookGuard.wrap(AdapterKey.DRACONIC_ENDER_COLLECTION,
                "hook:DraconicEnderCollectionReceiptMixin.personalDeposit", original, once -> {
                    if (DraconicEnderCollectionReceipts.nativeReceiptCall()) {
                        DraconicEnderCollectionReceipts.receive(player, backing, offered, simulate, once::call);
                    } else {
                        once.call();
                    }
                }, backing, offered, simulate);
    }
}
