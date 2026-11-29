package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * GF-LAUNCH: the launch mark every entity carries (mixed into {@code Entity} by LaunchEvidenceCarrierMixin). It holds
 * the real player whose own action added the entity, the game time of that add and the inheritance depth (0: added
 * inside the player's packet; 1: a child added during a proven projectile's tick), and the position at which a marked
 * projectile came to rest (null while it moves). It is a plain in-memory field: it is never saved, so it is gone after
 * a chunk reload or a restart. Only {@link NeoForgeLaunchEvidence} writes it.
 */
public interface LaunchEvidenceCarrier {
    UUID eventtrail$launchPlayerId();

    long eventtrail$launchGameTime();

    int eventtrail$launchDepth();

    /** Writes a mark (or clears it, with a null player) and always forgets the rest position. */
    void eventtrail$setLaunch(UUID playerId, long gameTime, int depth);

    /** Where the marked projectile came to rest (build plan :896), or null while it moves or has no mark. */
    Vec3 eventtrail$launchRest();

    void eventtrail$setLaunchRest(Vec3 position);
}
