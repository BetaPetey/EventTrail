package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.refinedstorage.RefinedStorageMonitorActions;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** The Storage Monitor's own put and take, which know the clicking player. */
@Pseudo
@Mixin(targets = "com.refinedmods.refinedstorage.common.storagemonitor.StorageMonitorBlockEntity", remap = false)
abstract class RefinedStorageStorageMonitorMixin {
    @WrapMethod(
            method = "insert(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observePut(Player player, InteractionHand hand, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.REFINED_STORAGE, "hook:RefinedStorageStorageMonitorMixin.observePut", original, once -> {
            var click = RefinedStorageMonitorActions.begin(this, player, TransactionDirection.DEPOSIT);
            boolean completed = false;
            try {
                once.call();
                completed = true;
            } finally {
                RefinedStorageMonitorActions.finish(click, completed);
            }
        }, player, hand);
    }

    @WrapMethod(
            method = "extract(Lnet/minecraft/server/level/ServerPlayer;)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeTake(ServerPlayer player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.REFINED_STORAGE, "hook:RefinedStorageStorageMonitorMixin.observeTake", original, once -> {
            var click = RefinedStorageMonitorActions.begin(this, player, TransactionDirection.WITHDRAWAL);
            boolean completed = false;
            try {
                once.call();
                completed = true;
            } finally {
                RefinedStorageMonitorActions.finish(click, completed);
            }
        }, player);
    }
}
