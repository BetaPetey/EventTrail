package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SupplementariesCannonAuditBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The cannonball's own blast: it replaces the vanilla block removal, so the vanilla explosion hook never sees it. */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.misc.explosion.CannonBallExplosion", remap = false)
abstract class SupplementariesCannonballExplosionMixin {
    @WrapMethod(method = "finalizeExplosion(Z)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$blast(boolean spawnParticles, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesCannonballExplosionMixin.blast", original,
                once -> SupplementariesCannonAuditBridge.blast((Explosion) (Object) this, once::call),
                spawnParticles);
    }

    @WrapOperation(method = "destroyBlockNoEffects(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/world/entity/Entity;ILcom/google/common/collect/Multiset;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;setBlock(Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/level/block/state/BlockState;II)Z"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$remove(Level level, BlockPos position, BlockState state, int flags, int recursion,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesCannonballExplosionMixin.remove",
                original, once -> SupplementariesCannonAuditBridge.remove((Explosion) (Object) this, level, position,
                        once::call), level, position, state, flags, recursion);
    }
}
