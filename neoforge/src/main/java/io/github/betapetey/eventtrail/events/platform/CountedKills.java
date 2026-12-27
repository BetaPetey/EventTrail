package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.bossesrise.BossesRiseLethalHits;
import io.github.betapetey.eventtrail.events.evidence.CommittedEntityDeathEvidence;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A boss whose own code ends it without the game's {@code die()}: the Yeti of Bosses'Rise. Its {@code hurt} counts the last
 * blow as a kill itself, drops everything, and leaves a frozen body with 0.1 health that the next hit, anybody's, makes
 * disappear. The death hooks never run, and whoever broke the body would be named.
 *
 * <p>Only a mob that its mod's own part names is asked about here ({@link BossesRiseLethalHits#endedItself}: the Yeti, from
 * its last blow on). For every other mob nothing changes.</p>
 *
 * <p>What proves the kill is what the game itself does in {@code die()}, here done by the mob: the killer gets the kill
 * score ({@link #scored}) and the mob drops its death loot ({@link #lootPaid}), both for the very same damage. The entry is
 * taken at that moment by the usual death rules, and stands only if they credit the very player that got the score. It is
 * written at the end of the tick ({@link #tick}), once the mob is gone or has less than half a heart left.</p>
 *
 * <p>The game's lightning names no entity, so the mob finds no killer and gives no score for it. Then, and only then, a player
 * takes the place of the score's ({@link #killer}): the one out of whose own projectile's flight the striking bolt came, as
 * Channeling calls it. Any other loot without its score is nobody's.</p>
 *
 * <p>One entry per kill, and it names the item of that blow:</p>
 * <ul>
 *   <li>loot that drops inside the game's {@code die()}, or a mob's copy of it, is that death's: the mob is marked dead
 *       before it drops;</li>
 *   <li>such a mob pays once: a second score and loot for it, in a later tick, after a reload or in another dimension, is
 *       ignored ({@link BossesRiseLethalHits#paysFirst});</li>
 *   <li>nothing else that happens to such a mob is a kill ({@link #counted}): no {@code die()} and no removal, whoever does
 *       it, the killer too, in the same tick or later, and also when nobody was credited for the last blow. What says so is
 *       the mod's own state, set before the score and the loot, never left again, and saved and copied with the mob. So it
 *       holds after a restart, in another dimension, and for a body from before EventTrail was there; EventTrail saves
 *       nothing of its own.</li>
 * </ul>
 *
 * <p>Any doubt names nobody and is counted: a second damage source that also makes the mob pay, a death that another mod
 * cancelled, a living entity that joins at its place and may be its next phase ({@link ItemFinish#mayCarryOn}), or half a
 * heart or more left at the end of the tick. The mob itself, going on in another dimension, is no doubt ({@link #goesOnAs}).
 * A player's death has its own hook and never comes here. Nothing is thrown into the game short of a
 * {@link VirtualMachineError}.</p>
 */
public final class CountedKills {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    /** Half a heart: a mob that paid for its death and has less than this left does not live on. */
    private static final float SPENT = 1.0F;

    private static final ThreadLocal<Score> LAST_SCORE = new ThreadLocal<>();
    private static final ThreadLocal<List<Paid>> PAID = ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<LivingEntity> CAPTURING = new ThreadLocal<>();

    /** The last kill score for such a mob on this thread: who got it, for which mob and which damage. */
    private record Score(UUID killer, Entity killed, DamageSource source) {
    }

    /** A mob that dropped its death loot in this tick outside {@code die()}. */
    private static final class Paid {
        private final LivingEntity victim;
        private final DamageSource source;
        /** Null when no player is certain. */
        private final CommittedEntityDeathEvidence evidence;
        private boolean uncertain;

        private Paid(LivingEntity victim, DamageSource source, CommittedEntityDeathEvidence evidence) {
            this.victim = victim;
            this.source = source;
            this.evidence = evidence;
        }
    }

    private CountedKills() {
    }

    /** Called at the head of {@code Entity.awardKillScore}: the game counts {@code killed} as {@code killer}'s kill. */
    public static void scored(Entity killer, Entity killed, DamageSource source) {
        if (killer == null || source == null || !(killed instanceof LivingEntity mob)) return;
        if (!BossesRiseLethalHits.endedItself(mob)) return;
        LAST_SCORE.set(new Score(killer.getUUID(), killed, source));
    }

    /** Called at the head of {@code LivingEntity.dropAllDeathLoot}. */
    public static void lootPaid(LivingEntity victim, DamageSource source) {
        if (victim instanceof Player || source == null || HeldDeath.dead(victim)) return;
        try {
            if (!BossesRiseLethalHits.endedItself(victim)) return;
            if (!(victim.level() instanceof ServerLevel level) || !level.getServer().isSameThread()) return;
            Paid before = find(victim);
            if (before != null) {
                if (before.source != source) before.uncertain = true;
                return;
            }
            if (!BossesRiseLethalHits.paysFirst(victim)) return;
            PAID.get().add(new Paid(victim, source, evidence(victim, source).orElse(null)));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            report("take", failure);
        }
    }

    /** The usual death entry of {@code victim} by {@code source}, if it names the very player whose kill it is ({@link #killer}). */
    private static Optional<CommittedEntityDeathEvidence> evidence(LivingEntity victim, DamageSource source) {
        UUID killer = killer(victim, source);
        if (killer == null) return Optional.empty();
        LivingEntity outer = CAPTURING.get();
        CAPTURING.set(victim);
        try {
            return NeoForgeEntityDeathAuditBridge.capture(victim, source).filter(taken -> {
                EntityKillAttribution attribution = taken.attribution();
                return attribution.provenance().accountable()
                        && killer.equals(attribution.accountablePlayer().playerId());
            }).map(taken -> taken.withProof(CommittedEntityDeathEvidence.ProofKind.COUNTED_AND_PAID_OUTSIDE_DIE));
        } finally {
            if (outer == null) {
                CAPTURING.remove();
            } else {
                CAPTURING.set(outer);
            }
        }
    }

    /**
     * Who got the kill score for this very blow. If nobody got one for {@code victim} at all: the player whose own projectile
     * called the lightning that strikes in this moment. Null for anything else, also when the score was for another blow.
     */
    private static UUID killer(LivingEntity victim, DamageSource source) {
        Score score = LAST_SCORE.get();
        if (score != null && score.killed == victim) return score.source == source ? score.killer : null;
        return NeoForgeLaunchEvidence.strikingNow(source);
    }

    /** Whether {@code victim}'s entry is being taken here now: the one capture that a mob that ended itself still has. */
    static boolean capturing(LivingEntity victim) {
        return CAPTURING.get() == victim;
    }

    /** Whether {@code victim} has ended itself: only the entry that waits here is ever written for it, no die() and no removal. */
    static boolean counted(LivingEntity victim) {
        return BossesRiseLethalHits.endedItself(victim);
    }

    /** The death of {@code victim} was cancelled: whether it is a kill is not certain any more. */
    static void cancelled(LivingEntity victim) {
        Paid paid = find(victim);
        if (paid != null) paid.uncertain = true;
    }

    /** Called when {@code joining} joins {@code level}. */
    static void livingJoined(LivingEntity joining, Level level) {
        BossesRiseLethalHits.joined(joining);
        for (Paid paid : PAID.get()) {
            if (paid.victim == joining || goesOnAs(paid.victim, joining)) continue;
            if (ItemFinish.mayCarryOn(paid.victim, joining, level)) paid.uncertain = true;
        }
    }

    /**
     * Whether {@code joining} is {@code victim} itself, ended as it is: the game makes a new object from its saved data when
     * it goes to another dimension or is loaded again. The old one has left without being destroyed, before the new one joins.
     */
    private static boolean goesOnAs(LivingEntity victim, LivingEntity joining) {
        Entity.RemovalReason reason = victim.getRemovalReason();
        return reason != null && !reason.shouldDestroy() && victim.getUUID().equals(joining.getUUID())
                && BossesRiseLethalHits.endedItself(joining);
    }

    /** The end of every server tick: writes what is certain now and keeps nothing. */
    public static void tick() {
        LAST_SCORE.remove();
        List<Paid> waiting = PAID.get();
        if (waiting.isEmpty()) return;
        List<Paid> due = List.copyOf(waiting);
        waiting.clear();
        for (Paid paid : due) {
            try {
                settle(paid);
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                report("write", failure);
            }
        }
    }

    private static void settle(Paid paid) {
        if (paid.evidence == null) return;
        LivingEntity victim = paid.victim;
        Entity.RemovalReason reason = victim.getRemovalReason();
        boolean healthLeft = reason != Entity.RemovalReason.KILLED && reason != Entity.RemovalReason.DISCARDED
                && !(victim.getHealth() < SPENT);
        if (healthLeft || paid.uncertain) {
            OwnActionCreditGuard.count(OwnActionCreditGuard.Reason.PROOF_FAILURE);
            return;
        }
        NeoForgeEntityDeathAuditBridge.persist(paid.evidence);
    }

    private static Paid find(LivingEntity victim) {
        for (Paid paid : PAID.get()) {
            if (paid.victim == victim) return paid;
        }
        return null;
    }

    /** Test seam: forgets everything that waits on this thread. */
    static void clearForTests() {
        LAST_SCORE.remove();
        PAID.get().clear();
    }

    private static void report(String site, Throwable failure) {
        try {
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_COUNTED_KILL] Could not {} the kill of a mob that ended without dying ({}); not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // A logging failure must not reach the game.
        }
    }
}
