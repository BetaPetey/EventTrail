package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A rope arrow's rope. The first piece is placed inside the arrow's block hit, which the ordinary impact scope covers;
 * the rest comes down one piece a tick after that hit has returned, while the arrow sticks in the block.
 */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.entities.RopeArrowEntity", remap = false)
abstract class SupplementariesRopeArrowContinuationMixin {
    @Shadow
    private BlockPos prevPlacedPos;

    @WrapMethod(method = "continueUnwindingRope()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$unwind(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesRopeArrowContinuationMixin.unwind", original,
                once -> {
                    try (var scope = PlayerActionScopes.openAfterImpact((Projectile) (Object) this,
                            this.prevPlacedPos)) {
                        once.call();
                    }
                });
    }

    @WrapOperation(method = {"onHitBlock(Lnet/minecraft/world/phys/BlockHitResult;)V", "continueUnwindingRope()V"},
            at = @At(value = "INVOKE",
                    target = "Lnet/mehvahdjukaar/supplementaries/common/misc/block_movement/InstantPulleyMover;"
                            + "addRopeDown(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;"
                            + "Lnet/minecraft/world/level/block/Block;)Z"),
            require = 0, expect = 0)
    @HookSite(require = 3, expect = 3, allow = 3)
    private boolean eventtrail$ropeDown(BlockPos top, Level level, Player player, InteractionHand hand, Block rope,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesRopeArrowContinuationMixin.ropeDown",
                original, once -> PlayerActionScopes.alongLineDown(top, once::call),
                top, level, player, hand, rope);
    }
}
