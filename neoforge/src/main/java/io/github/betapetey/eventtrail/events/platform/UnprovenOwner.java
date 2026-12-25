package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;

import java.util.UUID;

/**
 * A projectile whose owner is not proven to have fired it (a cannon names whoever steers it, also when somebody else or
 * redstone lit it). What it places, breaks or kills while it ticks is not that player's, even when the mod does it
 * through them: nothing is logged under that player's name then.
 *
 * <p>It only takes a name away, and gives none. It holds only on the server thread, only while the marked projectile's
 * own tick runs, and only for the one player the mark stands for: any other player, also one who hit the projectile away
 * and owns it now, and that player's own clicks before and after the tick, are untouched. What the player picks up in it
 * is still theirs ({@link NeoForgePlayerProvenance#captureTaker}).</p>
 *
 * <p>The mark is one of the entity's own tags, so it is saved with the projectile and goes through a portal with it, and
 * no later owner change takes it off.</p>
 */
public final class UnprovenOwner {
    /** The tag starts like this; the id of the player it stands for follows. */
    static final String TAG = "eventtrail.not_fired_by.";
    /** Whom the marked projectile ticking on this thread must not name. */
    private static final ThreadLocal<UUID> TICKING = new ThreadLocal<>();
    private static final Tick NOT_MARKED = () -> { };

    private UnprovenOwner() {
    }

    /** One tick of a projectile; closing it puts back what was there before. */
    public interface Tick extends AutoCloseable {
        @Override
        void close();
    }

    /** {@code named}: whom the mod names as the one who fired it. */
    static void mark(Projectile shot, Player named) {
        shot.addTag(TAG + named.getUUID());
    }

    /** Called around every entity's tick: does nothing for one that is not marked, and never throws. */
    public static Tick openTick(Entity entity) {
        UUID named = entity instanceof Projectile shot ? heldBack(shot) : null;
        if (named == null) return NOT_MARKED;
        UUID previous = TICKING.get();
        TICKING.set(named);
        return () -> {
            if (previous == null) TICKING.remove();
            else TICKING.set(previous);
        };
    }

    /** The player {@code shot}'s mark stands for, or null when it has none. */
    private static UUID heldBack(Projectile shot) {
        try {
            for (String tag : shot.getTags()) {
                if (tag.startsWith(TAG)) return UUID.fromString(tag.substring(TAG.length()));
            }
            return null;
        } catch (RuntimeException | LinkageError unreadable) {
            return ownerNow(shot); // it may be marked: no name rather than a wrong one
        }
    }

    private static UUID ownerNow(Projectile shot) {
        try {
            return shot.getOwner() instanceof Player owner ? owner.getUUID() : null;
        } catch (RuntimeException | LinkageError unreadable) {
            return null; // a mod's own projectile must tick, whatever it answers
        }
    }

    /** Whether the projectile ticking now is marked as not fired by {@code player}, whoever owns it by now. */
    public static boolean names(Player player) {
        UUID named = TICKING.get();
        return named != null && player != null && named.equals(player.getUUID());
    }

    /** A projectile that a marked one makes in its tick for the same player is marked as well. */
    static void inherit(Projectile made, Entity owner) {
        if (owner instanceof Player player && names(player) && !made.isAddedToLevel()) mark(made, player);
    }
}
