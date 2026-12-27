package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SupplementariesCannonAuditBridge;
import io.github.betapetey.eventtrail.events.platform.SupplementariesLitCannon;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.UUID;

/**
 * The cannon's fuse. The proof of who lit it lives on the cannon object itself, so a cannon broken and replaced while
 * the fuse burned, or one loaded again from disk, has none.
 */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.block.tiles.CannonBlockTile", remap = false)
abstract class SupplementariesCannonIgnitionMixin implements SupplementariesLitCannon {
    @Shadow
    private int fuseTimer;
    @Shadow
    private UUID entityWhoIgnitedId;
    @Shadow
    private UUID controllingEntity;

    @Unique
    private SupplementariesCannonAuditBridge.FuseProof eventtrail$fuseProof;

    @WrapMethod(method = "ignite(Lnet/minecraft/world/entity/Entity;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$ignite(Entity igniter, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesCannonIgnitionMixin.ignite", original,
                once -> SupplementariesCannonAuditBridge.ignite(this, ((BlockEntity) (Object) this).getLevel(),
                        ((BlockEntity) (Object) this).getBlockPos(), igniter, once::call),
                (Object) igniter);
    }

    @WrapMethod(method = "fire()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$fire(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesCannonIgnitionMixin.fire", original,
                once -> SupplementariesCannonAuditBridge.fire(this, once::call));
    }

    @Override
    public int eventtrail$fuse() {
        return this.fuseTimer;
    }

    @Override
    public UUID eventtrail$ignitedBy() {
        return this.entityWhoIgnitedId;
    }

    @Override
    public UUID eventtrail$steeredBy() {
        return this.controllingEntity;
    }

    @Override
    public SupplementariesCannonAuditBridge.FuseProof eventtrail$fuseProof() {
        return this.eventtrail$fuseProof;
    }

    @Override
    public void eventtrail$setFuseProof(SupplementariesCannonAuditBridge.FuseProof proof) {
        this.eventtrail$fuseProof = proof;
    }
}
