package io.github.betapetey.eventtrail.inventory.adapters.easypiglins;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Records the piglin removed by a player's own shift-click on an Easy Piglins barterer.
 * Claims the barterer's position only after the audit writer accepts that click's withdrawal row.
 */
public final class EasyPiglinsDirectActions {
    private static final String PROVIDER = "easypiglins-direct-1.0.14";
    private static final String BARTERER_CLASS = "de.maxhenkel.easypiglins.blocks.tileentity.BartererTileentity";
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private EasyPiglinsDirectActions() {}

    public static ItemStack removed(BlockEntity self, Supplier<ItemStack> call) {
        ItemStack result = call.get();
        try {
            if (result == null || result.isEmpty() || self == null || !(self.getLevel() instanceof ServerLevel level)
                    || self.isRemoved() || !isBarterer(self)) return result;

            BlockPos pos = self.getBlockPos().immutable();
            ServerPlayer player = PlayerActionScopes.useOnPlayerAt(level, pos);
            if (!eligible(player) || !player.isShiftKeyDown()
                    || !EventTrailManager.getInstance().admitCapture()) return result;

            long id = NEXT_ID.incrementAndGet();
            if (id <= 0) return result;
            long when = System.currentTimeMillis();
            ItemStack item = result.copy();

            String dimension = level.dimension().location().toString();
            String label = level.getBlockState(pos).getBlock().getName().getString();
            if (label.isBlank()) label = AdapterKey.EASY_PIGLINS.displayName();
            String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|easypiglins-barterer";
            ContainerTarget target = ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
            var binding = PhysicalContainerLocationBinding.capture(level, target, List.of(self), () -> true)
                    .orElse(null);
            if (binding != null) {
                write(new PendingWithdrawal(player, level, pos, self, binding, id, when, item));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:EasyPiglinsDirectActions.removed", failure);
        }
        return result;
    }

    private static void write(PendingWithdrawal pending) {
        try {
            ServerPlayer player = pending.player();
            ServerLevel level = pending.level();
            BlockPos pos = pending.pos();
            BlockEntity barterer = pending.barterer();
            TransactionDirection direction = TransactionDirection.WITHDRAWAL;
            if (!enabled(player) || player.serverLevel() != level || level.getBlockEntity(pos) != barterer
                    || barterer.isRemoved() || !ContainerTransactionRecordingPolicy.enabled(direction)) return;

            ContainerTarget target = pending.binding().currentTarget().orElse(null);
            if (target == null) return;

            ItemStack item = pending.item();
            EventTrailManager manager = EventTrailManager.getInstance();
            var evidence = new InventoryTransactionEvidence(pending.when(), player.getUUID(),
                    player.getGameProfile().getName(), false, pending.id(), 1L, direction,
                    InventoryItemIdentity.of(item), item.getCount(), target, PROVIDER,
                    EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
            var rows = InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite());
            // An empty batch succeeds without sending anything to the writer.
            if (rows.size() != 1) return;

            boolean rowsWritten = ActionRecordBatch.collect(manager::tryLogAll, batch -> batch.addAll(rows));
            if (!rowsWritten) {
                actionNotRecorded(new IllegalStateException("Easy Piglins withdrawal batch was refused"));
            }
            if (shouldClaim(true, rows.size(), rowsWritten)) {
                DirectStoreClaims.claimForAction(level, pos);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        }
    }

    static boolean shouldClaim(boolean opened, int rows, boolean rowsWritten) {
        return opened && rows > 0 && rowsWritten;
    }

    private static boolean isBarterer(BlockEntity self) {
        for (Class<?> type = self.getClass(); type != null; type = type.getSuperclass()) {
            if (BARTERER_CLASS.equals(type.getName())) return true;
        }
        return false;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:EasyPiglinsDirectActions.write", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record an Easy Piglins barterer withdrawal ({}). No row was written. "
                            + "Suppressed {} such failure(s) since the last warning.",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must preserve the gameplay result.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.EASY_PIGLINS, site, failure);
    }

    private record PendingWithdrawal(ServerPlayer player, ServerLevel level, BlockPos pos, BlockEntity barterer,
                                     PhysicalContainerLocationBinding binding, long id, long when, ItemStack item) {}
}
