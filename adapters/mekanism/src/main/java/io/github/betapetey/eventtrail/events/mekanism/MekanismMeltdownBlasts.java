package io.github.betapetey.eventtrail.events.mekanism;

import io.github.betapetey.eventtrail.events.platform.ExplosionRemovalAudit;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;

/** Audits block removals from the meltdown's own loop. */
public final class MekanismMeltdownBlasts {
    private MekanismMeltdownBlasts() {
    }

    public static <T> T blast(Level level, ExplosionRemovalAudit.Body<T> createExplosion) {
        return ExplosionRemovalAudit.runDeferred(level, createExplosion);
    }

    public static <T> T hit(
            Level level, BlockPos position, Explosion explosion, ExplosionRemovalAudit.Body<T> onExplosionHit) {
        ExplosionRemovalAudit.Ticket ticket = ExplosionRemovalAudit.before(level, position, explosion);
        T result = onExplosionHit.run();
        ExplosionRemovalAudit.after(ticket);
        return result;
    }
}
