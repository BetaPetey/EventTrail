package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.inventory.access.TrashTargets;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/** The destroyed part of a direct take, represented by the existing loss pair at the store block. */
public final class DestroyedTakes {
    public static final String LOSS_SUFFIX = ".loss";

    private DestroyedTakes() {
    }

    /** Builds the loss pair for the action's batch. Writes no rows itself. */
    public static Optional<TrashMoveWriter.Records> lossPair(AdapterKey key, String site, ServerPlayer player,
            String providerId, Level level, BlockPos storePosition, ContainerTarget store, String family,
            String blockId, String blockName, String blockTranslationKey, InventoryItemIdentity item, long destroyed) {
        if (destroyed <= 0) return Optional.empty();
        return lossPair(TrashTargets.perBlock(key, site, family, level, storePosition, blockId, blockName,
                blockTranslationKey), store, providerId, item, destroyed,
                (provider, moves) -> TrashMoveWriter.recordsFor(key, site, player, provider, moves, null));
    }

    static Optional<TrashMoveWriter.Records> lossPair(Optional<TrashTargets.TrashTarget> trash, ContainerTarget store,
            String providerId, InventoryItemIdentity item, long destroyed,
            BiFunction<String, List<TrashMoveWriter.Move>, TrashMoveWriter.Records> buildRecords) {
        if (destroyed <= 0 || trash.isEmpty()) return Optional.empty();
        TrashMoveWriter.Records pair = buildRecords.apply(providerId + LOSS_SUFFIX,
                moves(trash.get(), store, item, destroyed));
        return pair.outcome() == TrashMoveWriter.Outcome.WRITTEN ? Optional.of(pair) : Optional.empty();
    }

    static List<TrashMoveWriter.Move> moves(TrashTargets.TrashTarget trash, ContainerTarget store,
            InventoryItemIdentity item, long destroyed) {
        return List.of(TrashMoveWriter.Move.outOfContainer(store, item, destroyed),
                TrashMoveWriter.Move.intoTrash(trash, item, destroyed));
    }
}
