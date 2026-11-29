package io.github.betapetey.eventtrail.mixin;

import io.github.betapetey.eventtrail.events.platform.LaunchEvidenceCarrier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.UUID;

/**
 * GF-LAUNCH: the in-memory launch mark on every entity. It injects nothing; NeoForgeLaunchEvidence writes the mark when
 * a non-living entity joins inside a real player's own action, and never on any other path. Not saved.
 */
@Mixin(Entity.class)
abstract class LaunchEvidenceCarrierMixin implements LaunchEvidenceCarrier {
    @Unique
    private UUID eventtrail$launchPlayer;
    @Unique
    private long eventtrail$launchTime;
    @Unique
    private int eventtrail$launchInheritance;
    @Unique
    private Vec3 eventtrail$launchRestAt;

    @Override
    public UUID eventtrail$launchPlayerId() {
        return eventtrail$launchPlayer;
    }

    @Override
    public long eventtrail$launchGameTime() {
        return eventtrail$launchTime;
    }

    @Override
    public int eventtrail$launchDepth() {
        return eventtrail$launchInheritance;
    }

    @Override
    public void eventtrail$setLaunch(UUID playerId, long gameTime, int depth) {
        this.eventtrail$launchPlayer = playerId;
        this.eventtrail$launchTime = gameTime;
        this.eventtrail$launchInheritance = depth;
        this.eventtrail$launchRestAt = null;
    }

    @Override
    public Vec3 eventtrail$launchRest() {
        return eventtrail$launchRestAt;
    }

    @Override
    public void eventtrail$setLaunchRest(Vec3 position) {
        this.eventtrail$launchRestAt = position;
    }
}
