package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.evidence.CommittedEntityDeathEvidence;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.neoforge.common.Tags;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.util.Optional;
import java.util.UUID;

/**
 * A mob's accepted {@code die()} that began and ended with health left. An item or ability may finish a mob by calling
 * {@code die(source)} itself and discarding the mob right after (a life-draining staff's last use tick, say). The game
 * drops the loot and counts the kill, but the health never reaches 0, so the die operation alone does not prove that
 * the mob is gone. Its evidence is held on the mob until the mob is removed. For a mob whose class has its own
 * {@code die()} that never reaches the game's, {@link ItemFinish} takes the evidence around the item's call instead.
 *
 * <p>The held death is written once, and only when all of this is true at the removal: the mob is removed as killed or
 * discarded, in the same game tick, outside every command, while the credited player's own action is running
 * ({@link ActedProof}) and inside the same action scope as the death ({@link PlayerActionScopes}). A despawn, an unload, a
 * dimension change, a {@code /kill} or a later removal by anything else fails one of these and writes nothing. So does a
 * credit that is not a direct player's: such a removal has no running action to bind it to.</p>
 *
 * <p>What that proves: ActedProof says that the player is inside an action of their own, not which one, and a lagging
 * server may handle several of a player's packets in one tick. The scope object tells those actions apart: a mob that
 * outlives Alex's one use and is captured by the next is no kill. An action that opens no scope (a plain attack, a menu
 * click, a marked ability hit) has no such object, so the death and the removal must then both be outside every scope;
 * two such actions of one player in one tick are not told apart.</p>
 *
 * <p>A boss ({@code c:bosses}) gets a mark with no evidence instead: a phase change may end one body of a boss that lives
 * on, so with health left its kill is not certain. Its removal writes nothing.</p>
 *
 * <p>One entry per death: while a held death or a mark is unwritten the mob counts as not yet recorded, so an ordinary
 * death that follows is recorded by its own final blow and the held one is dropped ({@link #drop}).</p>
 *
 * <p>The held value lives on the mob object alone ({@link Carrier}): never saved, never copied, gone with the mob or the
 * server. It holds the player and the scope weakly. Nothing is thrown into the game short of a
 * {@link VirtualMachineError}.</p>
 */
public final class HeldDeath {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);

    /** A living entity that can carry one held death; implemented by {@code LivingEntityDeathMixin}. */
    public interface Carrier {
        /** Whether the mob is inside a die operation that began with health left. */
        boolean eventtrail$dyingWithHealthLeft();

        HeldDeath eventtrail$heldDeath();

        void eventtrail$setHeldDeath(HeldDeath held);

        /** The game's own dead flag. */
        boolean eventtrail$dead();
    }

    /** Null for a boss's mark: that death is never written. */
    private final CommittedEntityDeathEvidence evidence;
    private final WeakReference<Entity> killer;
    private final long gameTime;
    /** The action scope the death happened in; null when none was open (never confused with one since forgotten). */
    private final WeakReference<Object> scope;

    private HeldDeath(CommittedEntityDeathEvidence evidence, Entity killer, long gameTime, Object scope) {
        this.evidence = evidence;
        this.killer = new WeakReference<>(killer);
        this.gameTime = gameTime;
        this.scope = scope == null ? null : new WeakReference<>(scope);
    }

    /**
     * Whether the death being captured may leave {@code victim} some health: inside a die operation that began so, or
     * while an item's finish is taken ({@link ItemFinish}). Such evidence is only ever held. The third case is a mob
     * that the game counted as killed without die(): {@link CountedKills} holds that evidence to the end of the tick.
     */
    static boolean diesWithHealthLeft(LivingEntity victim) {
        return (victim instanceof Carrier carrier && carrier.eventtrail$dyingWithHealthLeft())
                || ItemFinish.capturing(victim)
                || CountedKills.capturing(victim);
    }

    /** Whether {@code victim} carries a death that was accepted but not written: its next death is still unrecorded. */
    public static boolean outstanding(LivingEntity victim) {
        return victim instanceof Carrier carrier && carrier.eventtrail$heldDeath() != null;
    }

    /** Whether {@code victim} is marked dead by the game's own flag. */
    static boolean dead(LivingEntity victim) {
        return victim instanceof Carrier carrier && carrier.eventtrail$dead();
    }

    /** Whether {@code victim} already died and nothing of that death is left to write: no later {@code die()} is a new one. */
    static boolean recorded(LivingEntity victim) {
        return dead(victim) && !outstanding(victim);
    }

    /**
     * Holds {@code evidence}, the accepted death of {@code victim} by {@code source}, replacing one held before. A null
     * evidence (a cancelled or unreadable death) changes nothing. When the mob was already removed inside its own
     * {@code die()}, that removal is judged at once. A boss is only marked (see the class text). Never throws.
     */
    public static void hold(LivingEntity victim, DamageSource source, CommittedEntityDeathEvidence evidence) {
        if (evidence == null || !(victim instanceof Carrier carrier)) return;
        try {
            boolean boss = victim.getType().is(Tags.EntityTypes.BOSSES);
            carrier.eventtrail$setHeldDeath(new HeldDeath(boss ? null : evidence, source.getEntity(),
                    victim.level().getGameTime(), PlayerActionScopes.openScopeIdentity()));
            if (victim.isRemoved()) afterRemoval(victim);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            carrier.eventtrail$setHeldDeath(null);
            report("hold", failure);
        }
    }

    /** An ordinary death of {@code victim} was recorded: its own final blow stands, a held one never does. */
    public static void drop(LivingEntity victim) {
        if (victim instanceof Carrier carrier) carrier.eventtrail$setHeldDeath(null);
    }

    /** Called at the end of every {@code Entity.setRemoved}: writes the held death if the removal completes it. */
    public static void afterRemoval(Entity entity) {
        if (!(entity instanceof Carrier carrier) || carrier.eventtrail$heldDeath() == null) return;
        try {
            take(entity).ifPresent(NeoForgeEntityDeathAuditBridge::persist);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            report("write", failure);
        }
    }

    /**
     * Takes the held death off the removed {@code entity} for good and returns it when the removal completes it (see the
     * class text), else empty. Package-private for the tests.
     */
    static Optional<CommittedEntityDeathEvidence> take(Entity entity) {
        if (!(entity instanceof Carrier carrier)) return Optional.empty();
        HeldDeath held = carrier.eventtrail$heldDeath();
        if (held == null) return Optional.empty();
        carrier.eventtrail$setHeldDeath(null);
        if (held.evidence == null) return Optional.empty();
        // The mob ended itself after this death was accepted, still inside it: its own entry waits (CountedKills).
        if (entity instanceof LivingEntity victim && CountedKills.counted(victim)) return Optional.empty();

        Entity.RemovalReason reason = entity.getRemovalReason();
        if (reason != Entity.RemovalReason.KILLED && reason != Entity.RemovalReason.DISCARDED) return Optional.empty();
        if (entity.level().getGameTime() != held.gameTime) return Optional.empty();
        if (CommandCreditGuard.active()) return Optional.empty();
        if (!held.inScope(PlayerActionScopes.openScopeIdentity())) return Optional.empty();
        EntityKillAttribution attribution = held.evidence.attribution();
        if (attribution.provenance() != EntityKillAttribution.ProvenanceKind.DIRECT_PLAYER
                || attribution.accountablePlayer() == null) {
            return Optional.empty();
        }
        UUID playerId = attribution.accountablePlayer().playerId();
        return ActedProof.proves(held.killer.get(), playerId) ? Optional.of(held.evidence) : Optional.empty();
    }

    /** Whether {@code open}, the scope open now or null, is the very one the death happened in. */
    private boolean inScope(Object open) {
        return scope == null ? open == null : open != null && scope.get() == open;
    }

    private static void report(String site, Throwable failure) {
        try {
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_HELD_DEATH] Could not {} a mob's death that began with health left ({}); not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // A logging failure must not reach the game.
        }
    }
}
