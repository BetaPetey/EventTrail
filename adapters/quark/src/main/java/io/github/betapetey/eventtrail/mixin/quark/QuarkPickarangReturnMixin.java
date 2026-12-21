package io.github.betapetey.eventtrail.mixin.quark;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemPickupAuditBridge;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Marks only the carried ground item's native touch, before Quark handles any surviving remainder. */
@Pseudo
@Mixin(targets = "org.violetmoon.quark.content.tools.entity.rang.AbstractPickarang", remap = false)
abstract class QuarkPickarangReturnMixin {
    @WrapOperation(
            method = "giveItemToPlayer(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/entity/item/ItemEntity;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/item/ItemEntity;playerTouch("
                    + "Lnet/minecraft/world/entity/player/Player;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$returnPickup(ItemEntity item, Player picker, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkPickarangReturnMixin.returnPickup", original, once -> {
            Projectile projectile = (Projectile) (Object) this;
            ResourceLocation type = null;
            if (projectile.getOwner() == picker) {
                type = BuiltInRegistries.ENTITY_TYPE.getKey(projectile.getType());
            }
            // An ineligible touch still masks any enclosing handoff.
            NeoForgeItemPickupAuditBridge.observeQuarkReturn(item, picker, projectile.level(), type, once::call);
        }, item, picker);
    }
}
