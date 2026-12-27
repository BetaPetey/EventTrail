package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SupplementariesPickupAuditBridge;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.entities.SlingshotProjectileEntity", remap = false)
abstract class SupplementariesSlingshotPickupMixin {
    @WrapOperation(method = "playerTouch(Lnet/minecraft/world/entity/player/Player;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$recover(Inventory inventory, ItemStack offered, Operation<Boolean> original,
            Player player) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesSlingshotPickupMixin.recover",
                original, once -> SupplementariesPickupAuditBridge.projectileInsert(
                        (Entity) (Object) this, player, inventory, offered, once::call), inventory, offered);
    }
}
