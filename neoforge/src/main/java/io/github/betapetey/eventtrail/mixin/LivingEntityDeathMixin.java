package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.evidence.CommittedEntityDeathEvidence;
import io.github.betapetey.eventtrail.events.evidence.EntityDeathAuditSession;
import io.github.betapetey.eventtrail.events.platform.EntityRemovalKills;
import io.github.betapetey.eventtrail.events.platform.HeldDeath;
import io.github.betapetey.eventtrail.events.platform.ItemFinish;
import io.github.betapetey.eventtrail.events.platform.NeoForgeEntityDeathAuditBridge;
import io.github.betapetey.eventtrail.events.platform.OwnDeathRoutine;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Records non-player living deaths only after the exact die operation commits. A die operation that begins with health
 * left and ends so is held on the mob instead ({@link HeldDeath}), and a mob whose own die() never comes here is recorded
 * around the hit that killed it ({@link OwnDeathRoutine}).
 */
@Mixin(LivingEntity.class)
abstract class LivingEntityDeathMixin implements HeldDeath.Carrier {
    @Shadow
    protected boolean dead;

    /** Exact-instance, server-thread-owned state for one synchronous die call. */
    @Unique
    private EntityDeathAuditSession eventtrail$activeDeathAudit;

    @Unique
    private DamageSource eventtrail$activeDeathSource;

    /** Whether the active die operation began with health left. */
    @Unique
    private boolean eventtrail$activeDeathHealthLeft;

    /** An accepted death that left this mob some health, until its removal; never saved or copied. */
    @Unique
    private HeldDeath eventtrail$heldDeath;

    @WrapMethod(
            method = "die(Lnet/minecraft/world/damagesource/DamageSource;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$recordCommittedLivingDeath(
            DamageSource source,
            Operation<Void> original) {
        LivingEntity self = (LivingEntity) (Object) this;
        // GF-ENTITYREMOVAL: a die() entered inside a player's attack or interaction frame is the death path's, so a
        // removal of the same entity in that frame writes no second row (One Killer). Never throws.
        EntityRemovalKills.dieEntered(self);
        ItemFinish.gameDieEntered(self);
        OwnDeathRoutine.gameDieEntered(self);
        EntityDeathAuditSession active = this.eventtrail$activeDeathAudit;
        // Inside a die operation that began with health left, a death at 0 health is the ordinary one: it is recorded as
        // usual below, and the outer operation then keeps no evidence of its own.
        boolean ordinaryInsideEarly = active != null
                && this.eventtrail$activeDeathHealthLeft
                && self.getHealth() <= 0.0F;
        if (active != null && !ordinaryInsideEarly) {
            // A nested death of the same live object cannot be separated into
            // trustworthy physical operations. Preserve gameplay but fail both
            // audit candidates closed.
            active.abort();
            DamageSource previousSource = this.eventtrail$activeDeathSource;
            this.eventtrail$activeDeathAudit = null;
            this.eventtrail$activeDeathSource = null;
            try {
                original.call(source);
            } finally {
                this.eventtrail$activeDeathAudit = active;
                this.eventtrail$activeDeathSource = previousSource;
            }
            return;
        }

        // A mob whose earlier accepted death left it some health and was never written is not recorded yet: this death is.
        boolean wasDead = this.dead && !HeldDeath.outstanding(self);
        if (wasDead
                || self.isRemoved()
                || !NeoForgeEntityDeathAuditBridge.canBegin(self)) {
            original.call(source);
            return;
        }
        // The ordinary death takes over from the early one around it: never a row from both. A nested die() that records
        // nothing (above) leaves the early one's evidence alone.
        if (active != null) active.abort();

        EntityDeathAuditSession session = new EntityDeathAuditSession(self.getUUID());
        this.eventtrail$activeDeathAudit = session;
        this.eventtrail$activeDeathSource = source;
        boolean healthLeft = self.getHealth() > 0.0F;
        this.eventtrail$activeDeathHealthLeft = healthLeft;
        boolean completedNormally = false;
        try {
            original.call(source);
            completedNormally = true;
        } finally {
            this.eventtrail$activeDeathAudit = null;
            this.eventtrail$activeDeathSource = null;
            if (!completedNormally) {
                session.abort();
            } else {
                boolean healthGone = self.getHealth() <= 0.0F;
                boolean committed = !wasDead
                        && this.dead
                        && (healthGone || healthLeft)
                        && self.getPose() == Pose.DYING;
                CommittedEntityDeathEvidence evidence =
                        session.complete(self.getUUID(), committed).orElse(null);
                if (evidence != null && healthGone) {
                    HeldDeath.drop(self);
                    NeoForgeEntityDeathAuditBridge.persist(evidence);
                } else {
                    // Health left: only the mob's own removal inside the same act proves this death.
                    HeldDeath.hold(self, source, evidence);
                }
            }
        }
    }

    @WrapOperation(
            method = "die(Lnet/minecraft/world/damagesource/DamageSource;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/common/CommonHooks;onLivingDeath("
                            + "Lnet/minecraft/world/entity/LivingEntity;"
                            + "Lnet/minecraft/world/damagesource/DamageSource;)Z"),
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$captureAcceptedLivingDeath(
            LivingEntity victim,
            DamageSource source,
            Operation<Boolean> original) {
        boolean canceled = original.call(victim, source);
        EntityDeathAuditSession session = this.eventtrail$activeDeathAudit;
        if (!canceled
                && session != null
                && victim == (LivingEntity) (Object) this
                && source == this.eventtrail$activeDeathSource) {
            NeoForgeEntityDeathAuditBridge.capture(victim, source)
                    .ifPresent(session::accept);
        }
        return canceled;
    }

    /** The lethal hit's own call of {@code die}, whatever the mob's class: a mob with its own copy never reaches the hooks above. */
    @WrapOperation(
            method = "hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/LivingEntity;die("
                            + "Lnet/minecraft/world/damagesource/DamageSource;)V"),
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$watchOwnDeathRoutine(
            LivingEntity victim,
            DamageSource source,
            Operation<Void> original) {
        OwnDeathRoutine.around(victim, source, () -> original.call(victim, source));
    }

    @Override
    public boolean eventtrail$dead() {
        return this.dead;
    }

    @Override
    public boolean eventtrail$dyingWithHealthLeft() {
        return this.eventtrail$activeDeathAudit != null && this.eventtrail$activeDeathHealthLeft;
    }

    @Override
    public HeldDeath eventtrail$heldDeath() {
        return this.eventtrail$heldDeath;
    }

    @Override
    public void eventtrail$setHeldDeath(HeldDeath held) {
        this.eventtrail$heldDeath = held;
    }
}
