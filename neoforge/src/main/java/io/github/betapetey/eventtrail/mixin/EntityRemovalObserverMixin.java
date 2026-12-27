package io.github.betapetey.eventtrail.mixin;

import io.github.betapetey.eventtrail.events.platform.EntityRemovalKills;
import io.github.betapetey.eventtrail.events.platform.HeldDeath;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * GF-ENTITYREMOVAL: sees every removal at the head of {@code Entity.setRemoved}, before the entity leaves its level,
 * and again at its end. Read-only: it never cancels and never changes the removal; with no attack or interaction frame
 * open, and no held death on the entity, it returns at once.
 */
@Mixin(Entity.class)
abstract class EntityRemovalObserverMixin {
    @Inject(
            method = "setRemoved(Lnet/minecraft/world/entity/Entity$RemovalReason;)V",
            at = @At("HEAD"),
            require = 1)
    private void eventtrail$observeRemoval(Entity.RemovalReason reason, CallbackInfo callback) {
        EntityRemovalKills.beforeRemoved((Entity) (Object) this, reason);
    }

    /** Once the removal is done: a mob whose accepted death left it some health is certainly gone ({@link HeldDeath}). */
    @Inject(
            method = "setRemoved(Lnet/minecraft/world/entity/Entity$RemovalReason;)V",
            at = @At("TAIL"),
            require = 1)
    private void eventtrail$observeCompletedRemoval(Entity.RemovalReason reason, CallbackInfo callback) {
        HeldDeath.afterRemoval((Entity) (Object) this);
    }
}
