package io.github.betapetey.eventtrail.mixin.sophisticated;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SophisticatedPickupAuditBridge;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper;
import net.p3pp3rf1y.sophisticatedcore.inventory.ITrackedContentsItemHandler;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IUpgradeWrapper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** The Magnet Upgrade's own insert of one ground item. The mod passes null for the player of a placed storage. */
@Pseudo
@Mixin(targets = "net.p3pp3rf1y.sophisticatedcore.upgrades.magnet.MagnetUpgradeWrapper", remap = false)
abstract class SophisticatedMagnetPullMixin {
    private static final String INSERT = "tryToInsertItem(Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/entity/item/ItemEntity;)Z";

    @WrapMethod(method = INSERT, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$pull(Player player, ItemEntity item, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACK_PICKUPS, "hook:SophisticatedMagnetPullMixin.pull",
                original, once -> SophisticatedPickupAuditBridge.pull(item, player,
                        ((IUpgradeWrapper) (Object) this).getUpgradeStack(), once::call), player, item);
    }

    @WrapOperation(method = INSERT, at = @At(value = "INVOKE",
            target = "Lnet/p3pp3rf1y/sophisticatedcore/api/IStorageWrapper;getInventoryForUpgradeProcessing()"
                    + "Lnet/p3pp3rf1y/sophisticatedcore/inventory/ITrackedContentsItemHandler;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ITrackedContentsItemHandler eventtrail$pullStore(
            IStorageWrapper storage, Operation<ITrackedContentsItemHandler> original) {
        return HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACK_PICKUPS, "hook:SophisticatedMagnetPullMixin.pullStore",
                original, once -> {
                    once.call();
                    SophisticatedPickupAuditBridge.store(storage.getWrappedStorageStack());
                }, storage);
    }
}
