package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.refinedmods.refinedstorage.common.support.resource.ItemResource;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.refinedstorage.RefinedStorageTransactionBridge;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/** The Crafting Grid's clear buttons and its recipe transfer, which move the crafting cells' items without a click. */
@Pseudo
@Mixin(targets = "com.refinedmods.refinedstorage.common.grid.AbstractCraftingGridContainerMenu", remap = false)
abstract class RefinedStorageCraftingCellsMixin {
    @Shadow
    @Final
    private Player gridPlayer;

    @WrapMethod(method = "clear(Z)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeClear(boolean toPlayerInventory, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.REFINED_STORAGE, "hook:RefinedStorageCraftingCellsMixin.observeClear", original,
                once -> {
                    RefinedStorageTransactionBridge.Scope scope = eventtrail$begin();
                    try {
                        once.call();
                        RefinedStorageTransactionBridge.complete(scope);
                    } catch (Throwable failure) {
                        RefinedStorageTransactionBridge.fail(scope);
                        throw failure;
                    }
                }, toPlayerInventory);
    }

    @WrapMethod(method = "transferRecipe(Ljava/util/List;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeRecipeTransfer(List<List<ItemResource>> recipe, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.REFINED_STORAGE, "hook:RefinedStorageCraftingCellsMixin.observeRecipeTransfer", original,
                once -> {
                    RefinedStorageTransactionBridge.Scope scope = eventtrail$begin();
                    try {
                        once.call();
                        RefinedStorageTransactionBridge.complete(scope);
                    } catch (Throwable failure) {
                        RefinedStorageTransactionBridge.fail(scope);
                        throw failure;
                    }
                }, recipe);
    }

    private RefinedStorageTransactionBridge.Scope eventtrail$begin() {
        return gridPlayer instanceof ServerPlayer player
                ? RefinedStorageTransactionBridge.beginAuthoritative(player, (AbstractContainerMenu) (Object) this) : null;
    }
}
