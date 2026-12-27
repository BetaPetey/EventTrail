package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ExplosionActorProvenance;
import io.github.betapetey.eventtrail.util.ActorTexts;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Objects;
import java.util.Optional;

/**
 * Decides whose name the entries of one explosion carry: a player's, the exploding thing's, or none.
 *
 * <p>The being that the game calls responsible is only a claim, because owners are kept for a long time and passed on
 * by dispensers, cannons and mods. A player is named only when {@link ExplosionProofs} says so. Whatever can't be read
 * counts as not proven: leaving a name out is a small loss, a wrong name can get somebody banned. Only when it can't be
 * ruled out that a machine did it, there are no entries at all.</p>
 *
 * <p>Server thread only. Asking doesn't change the answer, so asking twice about the same moment gives the same one.
 * All that's remembered is which failures the server's log has been told about.</p>
 */
public final class ExplosionCause {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final ExplosionFailureLog FAILURES = new ExplosionFailureLog(LOGGER::warn, System::nanoTime);

    private ExplosionCause() {
    }

    /** As {@link #of(Level, Explosion)}, for a caller that doesn't know the level. */
    public static Optional<ActorProvenance> of(Explosion explosion) {
        return of(null, explosion);
    }

    /**
     * Who the entries of this explosion name.
     *
     * @param level where it happens, or null when the caller doesn't know
     * @return a player, or an environment actor for "nobody by name"; empty when a machine did it, or may have done it,
     *         and no entry may be written at all
     */
    public static Optional<ActorProvenance> of(Level level, Explosion explosion) {
        return of(level, explosion, ExplosionProofs.LIVE, FAILURES);
    }

    static Optional<ActorProvenance> of(
            Level level, Explosion explosion, ExplosionProofs proofs, ExplosionFailureLog failures) {
        Objects.requireNonNull(explosion, "explosion");
        Entity source;
        LivingEntity claimed;
        try {
            source = explosion.getDirectSourceEntity();
            claimed = explosion.getIndirectSourceEntity();
            // First of all, or a mining machine's blast would be written as if nobody had done it.
            if (byMachine(source, claimed, proofs)) return Optional.empty();
        } catch (Exception | LinkageError unreadable) {
            // It may well be a machine's blast, so it must not be written as one that nobody did either.
            failures.note(ExplosionFailureLog.Trouble.MACHINE_OR_NOT, unreadable);
            return Optional.empty();
        }
        try {
            Player culprit = culprit(level, explosion, source, claimed, proofs);
            if (culprit != null) {
                // The proofs name people only. Should one ever not, a machine still gets no entry.
                return proofs.isMadeUp(culprit) ? Optional.empty() : named(culprit, source);
            }
        } catch (Exception | LinkageError unreadable) {
            // The explosion has to go on, and what can't be read proves nothing against anyone.
            failures.note(ExplosionFailureLog.Trouble.WHO, unreadable);
        }
        return Optional.of(nobody(source, failures));
    }

    /**
     * Whether a machine that acts through a made-up player set this off. The source must be the server's own object of
     * a player. The claimed one only mustn't be made up: somebody may have lit a TNT and logged out since.
     */
    static boolean byMachine(Entity source, Entity claimed, ExplosionProofs proofs) {
        return source instanceof Player blower && !proofs.isServersOwn(blower)
                || claimed instanceof Player owner && proofs.isMadeUp(owner);
    }

    /** The one player whose own deed this explosion provably is, or null. */
    private static Player culprit(
            Level level, Explosion explosion, Entity source, LivingEntity claimed, ExplosionProofs proofs) {
        // These come before every row that could name somebody, also before a player who is acting.
        if (proofs.commandRuns()) return null;
        if (proofs.ironsSpellNamesNobody(explosion) || proofs.arsSpellNamesNobody(explosion)) return null;

        if (source instanceof Player blower) return proofs.isActing(blower) ? blower : null;

        if (claimed != null) {
            // Once the game names somebody, nobody else is looked for, proven or not.
            return source != null && claimed instanceof Player owner && didIt(owner, source, proofs) ? owner : null;
        }

        if (source != null) {
            Player launcher = proofs.launcherOf(source);
            return launcher != null ? launcher : proofs.hitterOf(source);
        }

        Player doer = proofs.doerRightNow();
        if (doer != null || level == null) return doer;
        return proofs.removerAtCentre(level, explosion);
    }

    /** Whether this very thing went off because of an action of the player that the game calls responsible. */
    private static boolean didIt(Player owner, Entity source, ExplosionProofs proofs) {
        if (source instanceof PrimedTnt tnt) {
            return proofs.litBy(tnt, owner) && (tnt.getType() == EntityType.TNT || proofs.lightingWasSeen(tnt));
        }
        if (source instanceof Projectile shot) return proofs.shotBy(shot, owner);
        return proofs.setOffBy(source, owner);
    }

    private static Optional<ActorProvenance> named(Player culprit, Entity source) {
        boolean direct = source instanceof Player;
        String note = direct ? ActorTexts.BLAST_BY_PLAYER_DIRECTLY
                : source instanceof PrimedTnt ? ActorTexts.BLAST_BY_PLAYERS_TNT
                : source instanceof Projectile ? ActorTexts.BLAST_BY_PLAYERS_SHOT
                : ActorTexts.BLAST_BY_PLAYER;
        return ExplosionActorProvenance.playerIdentity(
                culprit.getUUID(),
                culprit.getName().getString(),
                false,
                direct ? ActorProvenance.Causality.DIRECT : ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                note);
    }

    private static ActorProvenance nobody(Entity source, ExplosionFailureLog failures) {
        if (source == null) return ActorProvenance.environment(ActorTexts.UNKNOWN_CAUSE, ActorTexts.BLAST_WITHOUT_SOURCE);
        try {
            // The name of its kind, never its own one: a creeper with the name tag "Bea" would read as the player Bea.
            String kind = source.getType().getDescription().getString();
            return ActorProvenance.environment(kind, ActorTexts.BLAST_BY_THING + kind);
        } catch (Exception | LinkageError | StackOverflowError | AssertionError nameless) {
            // A mod's code answers here, and it can also ask itself without an end.
            failures.note(ExplosionFailureLog.Trouble.NAME_OF_THING, nameless);
            return ActorProvenance.environment(ActorTexts.UNKNOWN_THING, ActorTexts.BLAST_BY_UNKNOWN_THING);
        }
    }
}
