package io.github.betapetey.eventtrail.events.platform;

import java.util.UUID;

/** Runtime-only evidence attached to a projectile by the exact player packet boundary. */
public interface ProjectileActionEvidenceCarrier {
    UUID eventtrail$getActionLauncherId();

    void eventtrail$setActionLauncherId(UUID launcherId);

    /**
     * Set only on a projectile whose owner is known not to be proof of who fired it (a cannonball: the mod names
     * whoever is steering): the player proven to have fired it, or an id no player has when nobody is proven. Null for
     * every other projectile.
     */
    default UUID eventtrail$getRealShooterId() {
        return null;
    }

    default void eventtrail$setRealShooterId(UUID shooterId) {
    }
}
