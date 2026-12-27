package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeArrowPickupAuditBridge;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-DROPPICK part (c): wraps the call in {@link AbstractArrow#playerTouch}
 * so the bridge measures the touching player's own inventory gain, including
 * when a mod overrides tryPickup without calling super.
 */
@Mixin(AbstractArrow.class)
abstract class ArrowPickupMixin {
    @WrapOperation(
            method = "playerTouch(Lnet/minecraft/world/entity/player/Player;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/projectile/AbstractArrow;tryPickup(Lnet/minecraft/world/entity/player/Player;)Z"),
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$arrowPickupCapture(
            AbstractArrow arrow, Player player, Operation<Boolean> original) {
        NeoForgeArrowPickupAuditBridge.Boundary boundary = NeoForgeArrowPickupAuditBridge.begin(arrow, player);
        boolean result = original.call(arrow, player);
        NeoForgeArrowPickupAuditBridge.finish(boundary, arrow, player);
        return result;
    }
}
