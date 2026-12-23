package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.refinedmods.refinedstorage.api.core.Action;
import com.refinedmods.refinedstorage.api.network.storage.StorageNetworkComponent;
import com.refinedmods.refinedstorage.api.resource.ResourceKey;
import com.refinedmods.refinedstorage.api.storage.Actor;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.refinedstorage.RefinedStorageMonitorActions;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** The amount the network accepted from a player at a Storage Monitor. */
@Pseudo
@Mixin(
        targets = "com.refinedmods.refinedstorage.common.storagemonitor.ItemStorageMonitorInsertionStrategy",
        remap = false)
abstract class RefinedStorageMonitorInsertMixin {
    @WrapOperation(
            method = "insert("
                    + "Lcom/refinedmods/refinedstorage/api/resource/ResourceKey;"
                    + "Lnet/minecraft/world/item/ItemStack;"
                    + "Lcom/refinedmods/refinedstorage/api/storage/Actor;"
                    + "Lcom/refinedmods/refinedstorage/api/network/Network;)Ljava/util/Optional;",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/refinedmods/refinedstorage/api/network/storage/StorageNetworkComponent;insert("
                            + "Lcom/refinedmods/refinedstorage/api/resource/ResourceKey;J"
                            + "Lcom/refinedmods/refinedstorage/api/core/Action;"
                            + "Lcom/refinedmods/refinedstorage/api/storage/Actor;)J",
                    remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private long eventtrail$recordAccepted(
            StorageNetworkComponent storage,
            ResourceKey resource,
            long requested,
            Action action,
            Actor actor,
            Operation<Long> original) {
        return HookGuard.wrap(AdapterKey.REFINED_STORAGE, "hook:RefinedStorageMonitorInsertMixin.recordAccepted", original,
                once -> {
                    long accepted = once.call();
                    RefinedStorageMonitorActions.moved(resource, requested, actor, accepted, TransactionDirection.DEPOSIT);
                }, storage, resource, requested, action, actor);
    }
}
