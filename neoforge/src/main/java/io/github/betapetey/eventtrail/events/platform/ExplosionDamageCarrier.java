package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.damagesource.DamageSource;

/**
 * The damage source an {@code Explosion} hurts its victims with, read through ExplosionMixin. Minecraft hands that very
 * object to each {@code Entity#hurt} of {@code Explosion#explode}, so a death by the same object is that blast's own;
 * another blast in the same moment has another object, whatever its damage type.
 */
public interface ExplosionDamageCarrier {
    DamageSource eventtrail$blastDamage();
}
