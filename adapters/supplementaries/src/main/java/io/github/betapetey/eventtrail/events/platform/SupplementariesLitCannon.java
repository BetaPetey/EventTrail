package io.github.betapetey.eventtrail.events.platform;

import java.util.UUID;

/** What EventTrail reads from a cannon block entity, and what it keeps on it about its burning fuse (in memory only). */
public interface SupplementariesLitCannon {
    /** The ticks left on the fuse; 0 when it is not lit. */
    int eventtrail$fuse();

    /** The igniter the mod itself saves, or null. Never proof by itself. */
    UUID eventtrail$ignitedBy();

    /** The entity at the controls, or null. The mod names it as the shooter before the igniter. */
    UUID eventtrail$steeredBy();

    SupplementariesCannonAuditBridge.FuseProof eventtrail$fuseProof();

    void eventtrail$setFuseProof(SupplementariesCannonAuditBridge.FuseProof proof);
}
