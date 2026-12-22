package io.github.betapetey.eventtrail.events.evidence;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;

/**
 * Immutable proof that a player's own action used one kind of item, and how many of it the use took: what the
 * player's slots or a readable carried holder lost, or, for a stack a mod handed over, what the game charged for,
 * which does not prove that the player lost it. It is zero when nothing was taken (creative, Infinity).
 */
public record CommittedItemUseEvidence(
        long timestamp,
        ActorProvenance actor,
        ResourceLocation dimensionId,
        BlockPos position,
        ItemStack kind,
        int taken) {

    public CommittedItemUseEvidence {
        if (timestamp < 0L) throw new IllegalArgumentException("timestamp must not be negative");
        actor = Objects.requireNonNull(actor, "actor");
        if (actor.playerId() == null || actor.causality() != ActorProvenance.Causality.DIRECT) {
            throw new IllegalArgumentException("item-use evidence requires a direct player actor");
        }
        dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
        position = Objects.requireNonNull(position, "position").immutable();
        if (kind == null || kind.isEmpty()) {
            throw new IllegalArgumentException("item-use evidence requires the used item");
        }
        if (taken < 0) throw new IllegalArgumentException("taken must not be negative");
        kind = kind.copyWithCount(1);
    }

    /** One of the used item; never the evidence object's retained mutable instance. */
    @Override
    public ItemStack kind() {
        return kind.copy();
    }
}
