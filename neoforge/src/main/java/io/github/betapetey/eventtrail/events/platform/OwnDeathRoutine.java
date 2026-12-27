package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.evidence.CommittedEntityDeathEvidence;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;

/**
 * A mob killed by a hit whose class has its own {@code die()} that never reaches the game's, as Cataclysm's
 * {@code Animation_Monsters} has: the death hook ({@code LivingEntityDeathMixin}) does not run for it. This frame around the
 * game's one {@code die} call in {@code LivingEntity.hurt}, which every lethal hit takes whatever the mob's class, then takes
 * the same evidence at the same moment: when the game's death event was asked for this mob and this hit, and was not
 * cancelled. It is written when the call returns, on the death hook's own terms: the mob is marked dead, has no health left
 * and is in the dying pose. Who is credited is decided by the capture alone, as for every other death.
 *
 * <p>Nothing is written here when</p>
 * <ul>
 *   <li>the game's own {@code die()} ran for the mob inside the call: that death is the death hook's, whatever it decided,
 *       so there is never a second entry;</li>
 *   <li>the event was cancelled, was never asked, or was asked for another damage source than the hit's: with two sources
 *       it is not certain whose blow it was;</li>
 *   <li>the mob was already dead when the event answered, so this call did not kill it;</li>
 *   <li>the mob is not dead when the call returns: a phase change, or a death the mob puts off.</li>
 * </ul>
 *
 * <p>A player's death has its own hook ({@code ServerPlayerDeathMixin}) and is never watched here. Neither is a
 * {@code die()} that something calls outside {@code hurt}; {@link ItemFinish} covers the one known item that does.</p>
 *
 * <p>Server thread, one frame per call, gone when the call returns or throws. It never changes the call.</p>
 */
public final class OwnDeathRoutine {
    private static final ThreadLocal<OwnDeathRoutine> OPEN = new ThreadLocal<>();

    private final OwnDeathRoutine outer;
    private final LivingEntity victim;
    private final DamageSource source;
    private CommittedEntityDeathEvidence evidence;
    /** Set once this frame can no longer be certain, or is not the one to write: it then takes and writes nothing. */
    private boolean refused;

    private OwnDeathRoutine(OwnDeathRoutine outer, LivingEntity victim, DamageSource source) {
        this.outer = outer;
        this.victim = victim;
        this.source = source;
    }

    /** Runs {@code die}, the call of {@code victim.die(source)} for a lethal hit, and writes the kill if only this frame saw it. */
    public static void around(LivingEntity victim, DamageSource source, Runnable die) {
        if (victim instanceof Player) {
            die.run();
            return;
        }
        // Another lethal hit on the mob inside its first one's die(): only the inner one may still be certain.
        refuse(victim);
        OwnDeathRoutine outer = OPEN.get();
        OwnDeathRoutine own = new OwnDeathRoutine(outer, victim, source);
        OPEN.set(own);
        try {
            die.run();
        } finally {
            if (outer == null) {
                OPEN.remove();
            } else {
                OPEN.set(outer);
            }
        }
        if (own.refused || own.evidence == null || !HeldDeath.dead(victim)
                || victim.getHealth() > 0.0F || victim.getPose() != Pose.DYING) {
            return;
        }
        // One entry per death: neither an item's finish around this hit nor a death held earlier writes it again.
        ItemFinish.gameDieEntered(victim);
        HeldDeath.drop(victim);
        NeoForgeEntityDeathAuditBridge.persist(own.evidence);
    }

    /** Called at the head of the game's own {@code LivingEntity.die}. */
    public static void gameDieEntered(LivingEntity entity) {
        refuse(entity);
    }

    /** Called with the final answer of the game's death event, whoever asked for it. */
    public static void deathDecided(LivingEntity entity, DamageSource source, boolean canceled) {
        OwnDeathRoutine own = OPEN.get();
        while (own != null && own.victim != entity) own = own.outer;
        if (own == null || own.refused) return;
        if (canceled || source != own.source) {
            own.refused = true;
        } else if (own.evidence == null && !HeldDeath.recorded(entity)) {
            own.evidence = NeoForgeEntityDeathAuditBridge.capture(entity, source).orElse(null);
            // As at the head of the game's die(): a removal later in the player's own attack is this death's.
            if (own.evidence != null) EntityRemovalKills.dieEntered(entity);
        }
    }

    private static void refuse(LivingEntity victim) {
        for (OwnDeathRoutine own = OPEN.get(); own != null; own = own.outer) {
            if (own.victim == victim) own.refused = true;
        }
    }
}
