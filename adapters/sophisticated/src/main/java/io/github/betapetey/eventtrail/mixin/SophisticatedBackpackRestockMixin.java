package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.sophisticated.BackpackUpgradeTransferActions;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Consumer;

/** The Restock upgrade's one transfer call: out of the block, into the backpack. */
@Pseudo
@Mixin(targets = "net.p3pp3rf1y.sophisticatedbackpacks.upgrades.restock.RestockUpgradeWrapper", remap = false)
public abstract class SophisticatedBackpackRestockMixin {
    @WrapOperation(method = "restockFromHandler(Lnet/neoforged/neoforge/items/IItemHandler;)Ljava/util/List;",
            at = @At(value = "INVOKE",
            target = "Lnet/p3pp3rf1y/sophisticatedcore/util/InventoryHelper;transfer("
                    + "Lnet/neoforged/neoforge/items/IItemHandler;Lnet/neoforged/neoforge/items/IItemHandler;"
                    + "Ljava/util/function/Consumer;)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$restock(IItemHandler from, IItemHandler to, Consumer<?> inserted,
                                    Operation<Void> original, @Local(argsOnly = true) IItemHandler block) {
        HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACKS, "hook:SophisticatedBackpackRestockMixin.restock", original,
                call -> {
                    BackpackUpgradeTransferActions.transfer(false, to, block, call::call);
                }, from, to, inserted);
    }
}
