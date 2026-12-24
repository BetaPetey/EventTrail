package io.github.betapetey.eventtrail.mixin.sophisticated;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SophisticatedPickupAuditBridge;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper;
import net.p3pp3rf1y.sophisticatedcore.inventory.ITrackedContentsItemHandler;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IUpgradeWrapper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The two upgrades that answer a touched ground item. Each filters the stack, inserts it into its own storage and
 * returns what did not fit; the bridge counts an insert only inside the backpacks' pickup listener.
 */
@Pseudo
@Mixin(targets = {
        "net.p3pp3rf1y.sophisticatedcore.upgrades.pickup.PickupUpgradeWrapper",
        "net.p3pp3rf1y.sophisticatedcore.upgrades.magnet.MagnetUpgradeWrapper"}, remap = false)
abstract class SophisticatedPickupUpgradeMixin {
    private static final String PICKUP = "pickup(Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/item/ItemStack;";

    @WrapMethod(method = PICKUP, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$insert(Level level, ItemStack stack, boolean simulate, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACK_PICKUPS, "hook:SophisticatedPickupUpgradeMixin.insert",
                original, once -> SophisticatedPickupAuditBridge.insert(
                        ((IUpgradeWrapper) (Object) this).getUpgradeStack(), stack, simulate, once::call),
                level, stack, simulate);
    }

    @WrapOperation(method = PICKUP, at = @At(value = "INVOKE",
            target = "Lnet/p3pp3rf1y/sophisticatedcore/api/IStorageWrapper;getInventoryForUpgradeProcessing()"
                    + "Lnet/p3pp3rf1y/sophisticatedcore/inventory/ITrackedContentsItemHandler;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ITrackedContentsItemHandler eventtrail$store(
            IStorageWrapper storage, Operation<ITrackedContentsItemHandler> original) {
        return HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACK_PICKUPS, "hook:SophisticatedPickupUpgradeMixin.store",
                original, once -> {
                    once.call();
                    SophisticatedPickupAuditBridge.store(storage.getWrappedStorageStack());
                }, storage);
    }
}
