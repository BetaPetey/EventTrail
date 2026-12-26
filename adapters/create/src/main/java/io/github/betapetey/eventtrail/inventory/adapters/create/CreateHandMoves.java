package io.github.betapetey.eventtrail.inventory.adapters.create;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.ReceivingStore;
import io.github.betapetey.eventtrail.events.platform.UnprovenOwner;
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
import io.github.betapetey.eventtrail.inventory.core.WholeMenuPhysicalTargetResolver;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The rows of one click that moves items between a player's hand and a Create block no store rule can read. The caller
 * proves each move from Create's own result; this decides only whether the click may be credited, and where.
 */
final class CreateHandMoves {
    private static final AtomicLong NEXT_ID = new AtomicLong();

    private CreateHandMoves() {}

    /** Before the native click on a block in the world. Null when nothing can be credited to this player here. */
    static Click atBlock(Level level, BlockPos clicked, Player player, String provider) {
        try {
            if (!(level instanceof ServerLevel server) || !(player instanceof ServerPlayer real)
                    || real.level() != server || !CreateOpeningScope.human(real)
                    || UnprovenOwner.names(real)) return null; // a shot of theirs that they did not fire is ticking
            BlockPos pos = clicked.immutable();
            BlockEntity owner = server.getBlockEntity(pos);
            if (owner == null) return null;
            String label = DisplayNameResolver.blockDisplayName(server.getBlockState(pos).getBlock());
            if (label == null || label.isBlank()) label = AdapterKey.CREATE.displayName();
            var target = ContainerTarget.block(server.dimension().location().toString(), pos, label,
                    BackingContextKind.WORLD_BLOCK, WholeMenuPhysicalTargetResolver.blockKey(server, pos));
            return PhysicalContainerLocationBinding.capture(server, target, List.of(owner), () -> true)
                    .map(binding -> open(real, provider, binding::currentTarget,
                            () -> DirectStoreClaims.claimForAction(server, pos))).orElse(null);
        } catch (RuntimeException | LinkageError failure) {
            failed("atBlock", failure);
            return null;
        }
    }

    /** {@code target} is read again when the rows are written; {@code claim} keeps every general rule off this click. */
    private static Click open(ServerPlayer player, String provider, Supplier<Optional<ContainerTarget>> target,
            Runnable claim) {
        return EventTrailManager.getInstance().admitCapture() ? new Click(player, provider, target, claim) : null;
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE, "adapter:CreateHandMoves." + site, failure);
    }

    static final class Click {
        private final ServerPlayer player;
        private final String provider;
        private final Supplier<Optional<ContainerTarget>> target;
        private final Runnable claim;
        private final long when = System.currentTimeMillis();
        private final boolean commandAtEntry = CommandPresence.inCommand();
        private final long commandCount = CommandEntryCount.count();
        private final Map<InventoryItemIdentity, Long> put = new LinkedHashMap<>();
        private final Map<InventoryItemIdentity, Long> taken = new LinkedHashMap<>();
        private ReceivingStore receiver;
        private boolean unclear;

        private Click(ServerPlayer player, String provider, Supplier<Optional<ContainerTarget>> target, Runnable claim) {
            this.player = player;
            this.provider = provider;
            this.target = target;
            this.claim = claim;
        }

        /** The same click with its rows at the block as it is now, for a click that also breaks that block. */
        Click breaking() {
            var now = target.get();
            return new Click(player, provider, () -> now, claim);
        }

        void put(ItemStack stack, int count) {
            if (!stack.isEmpty() && count > 0) put.merge(InventoryItemIdentity.of(stack), (long) count, Long::sum);
        }

        void take(ItemStack stack, int count) {
            if (!stack.isEmpty() && count > 0) taken.merge(InventoryItemIdentity.of(stack), (long) count, Long::sum);
        }

        /** The rows name this store instead of the clicked block when it proves that it took in all that was put. */
        void behind(ReceivingStore store) {
            receiver = store;
        }

        /** Something moved and what it was cannot be said: the click becomes one counted gap. */
        void unclear() {
            unclear = true;
        }

        /** After the native step, still inside the click. Takes come first, as in every other swap at a block. */
        void write() {
            try {
                if (put.isEmpty() && taken.isEmpty() && !unclear) return;
                claim.run();
                if (unclear || commandAtEntry || CommandPresence.inCommand() || commandCount != CommandEntryCount.count()) {
                    RecordingGaps.drop(AdapterKey.CREATE, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                            (unclear ? "unclear-" : "command-during-") + provider);
                    return;
                }
                ContainerTarget where = Optional.ofNullable(receiver).flatMap(store -> store.received(put))
                        .or(target).orElse(null);
                EventTrailManager manager = EventTrailManager.getInstance();
                long id = NEXT_ID.incrementAndGet();
                if (where == null || id <= 0 || !manager.admitCapture()) return;
                var rows = new ArrayList<AuditRecord>();
                add(rows, TransactionDirection.WITHDRAWAL, taken, where, id, manager);
                add(rows, TransactionDirection.DEPOSIT, put, where, id, manager);
                if (!rows.isEmpty() && !ActionRecordBatch.collect(manager::tryLogAll, batch -> batch.addAll(rows))) {
                    failed("write", new IllegalStateException("Create hand move batch was refused"));
                }
            } catch (RuntimeException | LinkageError failure) {
                failed("write", failure);
            }
        }

        private void add(List<AuditRecord> rows, TransactionDirection direction, Map<InventoryItemIdentity, Long> moves,
                ContainerTarget where, long id, EventTrailManager manager) {
            if (!ContainerTransactionRecordingPolicy.enabled(direction)) return;
            for (var move : moves.entrySet()) {
                var evidence = new InventoryTransactionEvidence(when, player.getUUID(),
                        player.getGameProfile().getName(), false, id, rows.size() + 1L, direction, move.getKey(),
                        move.getValue(), where, provider, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                        InventorySlotRole.STORAGE);
                rows.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            }
        }
    }
}
