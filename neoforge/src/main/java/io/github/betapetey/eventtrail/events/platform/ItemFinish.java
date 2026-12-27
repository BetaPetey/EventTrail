package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * An item's own finish of a mob: it calls the mob's {@code die(source)} and discards the mob right after (Twilight
 * Forest's Lifedrain Scepter, {@code TwilightLifedrainFinishMixin}; that item never does so to a player). When the mob's
 * class has its own {@code die()} that never reaches the game's, as Cataclysm's and some of Mutant Monsters' mobs have,
 * EventTrail's death hook does not run. This frame around the item's one call then takes the same evidence, and
 * {@link HeldDeath} writes it only on its usual terms: the mob is removed inside the same action.
 *
 * <p>Nothing is taken here when</p>
 * <ul>
 *   <li>the mob was already dead before the call: a hit killed it, and that kill has its own entry
 *       ({@link OwnDeathRoutine});</li>
 *   <li>the game's own {@code die()} ran for the mob inside the call: that death is the death hook's, whatever it decided,
 *       so there is never a second entry;</li>
 *   <li>the game's death event was asked for the mob and answered cancelled;</li>
 *   <li>the call brought a living entity into the world that may be the mob's split or replacement, so that the mob may
 *       live on ({@link #mayCarryOn}). Any other arrival, a reward animal at a farm say, leaves the kill standing.</li>
 * </ul>
 *
 * <p>Server thread, one frame per call, gone when the call returns or throws. It never changes the call.</p>
 */
public final class ItemFinish {
    private static final ThreadLocal<ItemFinish> OPEN = new ThreadLocal<>();
    /**
     * How far apart, in blocks, the boxes of a dying mob and its split may be. A Void Worm piece puts the new worm at its own
     * position, and a slime's splits start inside its box and half a block up; the rest is margin for a doubt.
     */
    private static final double SPLIT_REACH = 2.0D;

    private final LivingEntity victim;
    /** Arrivals that looked unrelated: looked at again after the call, because a mod may place or link them late. */
    private final List<LivingEntity> joined = new ArrayList<>();
    private boolean gameDie;
    private boolean uncertain;
    private boolean capturing;

    private ItemFinish(LivingEntity victim) {
        this.victim = victim;
    }

    /** Runs {@code die}, the item's call of {@code victim.die(source)}, and holds the death if only this frame saw it. */
    public static void around(LivingEntity victim, DamageSource source, Runnable die) {
        if (HeldDeath.recorded(victim)) {
            // A hit just killed it (the item's own last hit, say): that kill has its entry, and this is no second one.
            die.run();
            return;
        }
        ItemFinish outer = OPEN.get();
        ItemFinish finish = new ItemFinish(victim);
        OPEN.set(finish);
        try {
            die.run();
            for (LivingEntity joined : finish.joined) finish.uncertain |= mayCarryOn(victim, joined, joined.level());
            if (finish.gameDie || finish.uncertain) return;
            finish.capturing = true;
            HeldDeath.hold(victim, source, NeoForgeEntityDeathAuditBridge.capture(victim, source).orElse(null));
        } finally {
            if (outer == null) {
                OPEN.remove();
            } else {
                OPEN.set(outer);
            }
        }
    }

    /** Called at the head of the game's own {@code LivingEntity.die}, and when {@link OwnDeathRoutine} writes the kill. */
    public static void gameDieEntered(LivingEntity entity) {
        ItemFinish finish = OPEN.get();
        if (finish != null && finish.victim == entity) finish.gameDie = true;
    }

    /** Called with the final answer of the game's death event, whoever asked for it. */
    public static void deathDecided(LivingEntity entity, boolean canceled) {
        if (canceled) CountedKills.cancelled(entity);
        ItemFinish finish = OPEN.get();
        if (canceled && finish != null && finish.victim == entity) finish.uncertain = true;
    }

    /** Called when {@code joining} joins {@code level}. */
    static void livingJoined(LivingEntity joining, Level level) {
        CountedKills.livingJoined(joining, level);
        ItemFinish finish = OPEN.get();
        if (finish == null) return;
        if (mayCarryOn(finish.victim, joining, level)) finish.uncertain = true;
        else finish.joined.add(joining);
    }

    /**
     * Whether {@code joining} may be the victim's split or replacement: it has the victim's own id or names it as its owner,
     * wherever it is, or it is in the victim's level with its box within {@link #SPLIT_REACH} of the victim's. A player and an
     * armor stand never are. What can't be read counts as a yes: no name on a doubt.
     */
    static boolean mayCarryOn(LivingEntity victim, LivingEntity joining, Level level) {
        if (joining instanceof Player || joining instanceof ArmorStand) return false;
        try {
            UUID id = victim.getUUID();
            if (id.equals(joining.getUUID())) return true;
            if (joining instanceof OwnableEntity owned && id.equals(owned.getOwnerUUID())) return true;
            return level == victim.level()
                    && joining.getBoundingBox().inflate(SPLIT_REACH).intersects(victim.getBoundingBox());
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            return true;
        }
    }

    /** Whether {@code victim}'s death is being taken by this frame now, after the item's call. */
    static boolean capturing(LivingEntity victim) {
        ItemFinish finish = OPEN.get();
        return finish != null && finish.capturing && finish.victim == victim;
    }
}
