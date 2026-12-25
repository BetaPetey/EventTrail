package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;

import java.util.UUID;

/**
 * NeoForge 1.21.1 boundary proving that projectile ownership was assigned
 * synchronously inside a real ServerGamePacketListenerImpl use/release action.
 * No candidate outlives that packet call; the retained projectile marker is a
 * single UUID and is cleared whenever ownership changes without that proof.
 * With no packet context on the thread at all, the player's own use-tick or payload scope proves the assignment the
 * same way (G-LAUNCH-SCOPES).
 *
 * <p>KL-60 (item 2 F3): a context is stored unarmed and armed only after {@code ThreadLocal.set} returns. A set that
 * throws after storing (a {@link VirtualMachineError} in its clean-up) leaves an unarmed context that proves nothing;
 * as before, every later {@link #begin} on that thread refuses until stop (D-673).</p>
 */
public final class NeoForgeProjectileActionAuditBridge {
    private static final ThreadLocal<ActionContext> ACTIVE_ACTION = new ThreadLocal<>();

    private NeoForgeProjectileActionAuditBridge() {
    }

    public static Boundary begin(ServerPlayer player) {
        if (player == null
                || !player.server.isSameThread()
                || player.isRemoved()
                || player.serverLevel().getEntity(player.getUUID()) != player) {
            return Boundary.NOOP;
        }

        ActionContext previous = ACTIVE_ACTION.get();
        if (previous != null) {
            // Nested packet handling is not one unambiguous player operation.
            previous.valid = false;
            return Boundary.NOOP;
        }

        ActionContext context = new ActionContext(player);
        // N-1: the boundary is built before ACTIVE_ACTION is set, so a failure while building it leaves nothing open.
        Boundary boundary = new Boundary(context);
        ACTIVE_ACTION.set(context);
        // KL-60: armed only once the set has returned.
        context.armed = true;
        context.valid = true;
        return boundary;
    }

    public static void observeOwnerAssignment(Projectile projectile, Entity owner) {
        if (!(projectile instanceof ProjectileActionEvidenceCarrier carrier)) return;

        UUID launcherId = null;
        ActionContext context = ACTIVE_ACTION.get();
        if (context != null
                && context.valid
                && owner == context.player
                && context.player.server.isSameThread()
                && !context.player.isRemoved()
                && projectile.level() == context.player.level()
                && !projectile.isAddedToLevel()
                && !CommandCreditGuard.active()
                // GF-LAUNCH P2-K8: an owner set inside a victim's hit-back (a VICTIM frame or a being-hurt entry,
                // in an attack packet say) is never proven the packet player's own.
                && !RetaliationScope.hitBackOpen()) {
            launcherId = context.player.getUUID();
        } else if (context == null) {
            // G-LAUNCH-SCOPES: no packet context on this thread at all: his own use-tick or payload scope proves it.
            launcherId = NeoForgeLaunchEvidence.scopeLauncherFor(projectile, owner);
        }
        // Any unproven reassignment invalidates earlier action evidence.
        carrier.eventtrail$setActionLauncherId(launcherId);
        // A new owner (a deflection) is judged by the rules above again.
        carrier.eventtrail$setRealShooterId(null);
        // GF-LAUNCH: so does it for the launch mark (a deflection, a mod's later owner change).
        if (launcherId == null) NeoForgeLaunchEvidence.clear(projectile);
        UnprovenOwner.inherit(projectile, owner);
    }

    /**
     * GF-LAUNCH rule 1: the player of this thread's valid packet context (armed after its set, not invalidated by
     * nesting, on his own server thread, not removed), or null. Read only.
     */
    static ServerPlayer actingPlayer() {
        ActionContext context = ACTIVE_ACTION.get();
        if (context == null || !context.armed || !context.valid) return null;
        ServerPlayer player = context.player;
        if (!player.server.isSameThread() || player.isRemoved()) return null;
        return player;
    }

    /** G-LAUNCH-SCOPES: whether any packet context, valid or not, is stored on this thread. Read only. */
    static boolean actionContextPresent() {
        return ACTIVE_ACTION.get() != null;
    }

    public static boolean wasLaunchedByPlayerAction(Entity projectile, UUID playerId) {
        // Optional spell projectiles require their own accepted-cast and exact impact proof.
        if (io.github.betapetey.eventtrail.events.spells.IronsSpellAuditRuntime.isIronEntity(projectile)) return false;
        if (io.github.betapetey.eventtrail.events.spells.ArsSpellAuditRuntime.isArsEntity(projectile)) return false;
        if (projectile instanceof ProjectileActionEvidenceCarrier carrier
                && playerId != null
                && playerId.equals(carrier.eventtrail$getActionLauncherId())) {
            return true;
        }
        // GF-LAUNCH rule 2: a projectile child added during that player's proven projectile's own tick.
        return projectile instanceof Projectile && NeoForgeLaunchEvidence.markedBy(projectile, playerId);
    }

    /** Whether {@code projectile}'s owner is known not to be proof of who fired it, so the owner is not named. */
    static boolean ownerIsNoShooter(Entity projectile) {
        return projectile instanceof ProjectileActionEvidenceCarrier carrier
                && carrier.eventtrail$getRealShooterId() != null;
    }

    /** The online, listed player proven to have fired {@code projectile} although its owner is another, or null. */
    static ServerPlayer realShooter(Entity projectile) {
        if (!(projectile instanceof ProjectileActionEvidenceCarrier carrier)) return null;
        UUID shooterId = carrier.eventtrail$getRealShooterId();
        if (shooterId == null || !(projectile.level() instanceof ServerLevel level)) return null;
        return level.getServer().getPlayerList().getPlayer(shooterId);
    }

    public static final class Boundary implements AutoCloseable {
        private static final Boundary NOOP = new Boundary(null);
        private final ActionContext context;
        private boolean closed;

        private Boundary(ActionContext context) {
            this.context = context;
        }

        @Override
        public void close() {
            if (closed || context == null) return;
            closed = true;
            ActionContext active = ACTIVE_ACTION.get();
            if (active != context) {
                if (active != null) active.valid = false;
                ACTIVE_ACTION.remove();
                context.valid = false;
                return;
            }
            context.valid = false;
            ACTIVE_ACTION.remove();
        }
    }

    private static final class ActionContext {
        private final ServerPlayer player;
        /** Set once the context's own set returned (KL-60); an unarmed context is never valid. */
        private boolean armed;
        private boolean valid;

        private ActionContext(ServerPlayer player) {
            this.player = player;
        }
    }
}
