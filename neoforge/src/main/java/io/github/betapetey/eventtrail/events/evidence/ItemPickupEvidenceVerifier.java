package io.github.betapetey.eventtrail.events.evidence;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Shared accountable-possession contract. Loader adapters supply immutable
 * before/after facts; this verifier never receives live players or inventories.
 */
public final class ItemPickupEvidenceVerifier {
    private ItemPickupEvidenceVerifier() {
    }

    public static Optional<CommittedItemPickupEvidence> verifyPlayerInventoryGain(
            long timestamp,
            UUID itemEntityId,
            ActorProvenance actor,
            ResourceLocation dimensionId,
            BlockPos position,
            ItemStack original,
            ItemStack remainder,
            long possessionBefore,
            long possessionAfter) {
        if (timestamp < 0L
                || itemEntityId == null
                || actor == null
                || actor.playerId() == null
                || actor.causality() != ActorProvenance.Causality.DIRECT
                || dimensionId == null
                || position == null
                || possessionBefore < 0L
                || possessionAfter < possessionBefore) {
            return Optional.empty();
        }

        ItemStack accepted = acceptedStack(original, remainder);
        if (accepted.isEmpty()
                || possessionAfter - possessionBefore != accepted.getCount()) {
            return Optional.empty();
        }

        return Optional.of(new CommittedItemPickupEvidence(
                timestamp,
                itemEntityId,
                actor,
                dimensionId,
                position,
                accepted,
                CommittedItemPickupEvidence.ProofKind.PLAYER_INVENTORY_NET_GAIN));
    }

    /**
     * Mints one receipt after the callback has matched a real store gain or
     * exact disposal, and reconciled all its receipts with the ground loss.
     */
    public static Optional<CommittedItemPickupEvidence> verifySackReceipt(
            long timestamp,
            UUID itemEntityId,
            ActorProvenance actor,
            ResourceLocation dimensionId,
            BlockPos position,
            ItemStack accepted,
            int receiptCount,
            boolean disposed) {
        if (timestamp < 0L || itemEntityId == null || actor == null
                || actor.playerId() == null || actor.causality() != ActorProvenance.Causality.DIRECT
                || dimensionId == null || position == null || accepted == null || accepted.isEmpty()
                || receiptCount <= 0 || receiptCount > accepted.getCount()) {
            return Optional.empty();
        }
        return Optional.of(new CommittedItemPickupEvidence(
                timestamp, itemEntityId, actor, dimensionId, position, accepted.copyWithCount(receiptCount),
                disposed ? CommittedItemPickupEvidence.ProofKind.SACK_FILTER_DISPOSAL
                        : CommittedItemPickupEvidence.ProofKind.SACK_STORAGE_GAIN));
    }

    /** Pairs a component-exact source decrement with one store write or a complete Void Sack disposal. */
    public static int sackTransferCount(
            ItemStack before, ItemStack after, int matchedStoreGain, boolean disposed) {
        int removed = acceptedStack(before, after).getCount();
        if (removed <= 0) return 0;
        if (disposed) return matchedStoreGain == 0 && after.isEmpty() ? removed : 0;
        return removed == matchedStoreGain ? removed : 0;
    }


    /** Returns an immutable accepted copy or empty when count/identity is unverifiable. */
    public static ItemStack acceptedStack(ItemStack original, ItemStack remainder) {
        if (original == null || original.isEmpty() || remainder == null) {
            return ItemStack.EMPTY;
        }

        int acceptedCount;
        if (remainder.isEmpty()) {
            acceptedCount = original.getCount();
        } else {
            if (!ItemStack.isSameItemSameComponents(original, remainder)) {
                return ItemStack.EMPTY;
            }
            acceptedCount = original.getCount() - remainder.getCount();
        }
        return acceptedCount <= 0
                ? ItemStack.EMPTY
                : original.copyWithCount(acceptedCount);
    }
}
