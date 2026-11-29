package io.github.betapetey.eventtrail.mixin.storagenetwork;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.storagenetwork.StorageNetworkDrawerActions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.lothrazar.storagenetwork.block.drawer.BlockDrawer", remap = false)
abstract class StorageNetworkDrawerMixin {
    @WrapMethod(method = "handleLeftClick(Lnet/neoforged/neoforge/event/entity/player/"
                    + "PlayerInteractEvent$LeftClickBlock;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$drawerClick(PlayerInteractEvent.LeftClickBlock event, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.STORAGE_NETWORK, "hook:StorageNetworkDrawerMixin.drawerClick", original, once -> {
            var scope = StorageNetworkDrawerActions.beginClick(event);
            boolean completed = false;
            try {
                once.call();
                completed = true;
            } finally {
                StorageNetworkDrawerActions.finishClick(scope, completed);
            }
        }, event);
    }

    @WrapOperation(method = "handleLeftClick(Lnet/neoforged/neoforge/event/entity/player/"
                    + "PlayerInteractEvent$LeftClickBlock;)V",
            at = @At(value = "INVOKE", target = "Lcom/lothrazar/storagenetwork/block/drawer/BlockDrawer;giveOrDrop("
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$drawerGive(Player player, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.STORAGE_NETWORK, "hook:StorageNetworkDrawerMixin.drawerGive", original,
                once -> StorageNetworkDrawerActions.handOver(player, stack, once::call), player, stack);
    }
}
