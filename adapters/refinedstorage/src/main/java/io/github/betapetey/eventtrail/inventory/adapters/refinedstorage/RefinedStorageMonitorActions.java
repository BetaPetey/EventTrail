package io.github.betapetey.eventtrail.inventory.adapters.refinedstorage;

import com.refinedmods.refinedstorage.api.resource.ResourceKey;
import com.refinedmods.refinedstorage.api.storage.Actor;
import com.refinedmods.refinedstorage.common.support.resource.ItemResource;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Items a player puts into, or takes out of, a Refined Storage network by clicking a Storage Monitor. The Monitor
 * holds nothing itself, so its block shows no change: the row carries what the network said it took or gave. A take
 * that falls at the player's feet for lack of room is part of that same take.
 */
public final class RefinedStorageMonitorActions {
    static final String MONITOR = "com.refinedmods.refinedstorage.common.storagemonitor.StorageMonitorBlockEntity";
    private static final String PROVIDER = "refinedstorage-monitor-2.0.9";
    private static final ThreadLocal<Click> ACTIVE = new ThreadLocal<>();
    private static final AtomicLong NEXT_CLICK = new AtomicLong();

    private RefinedStorageMonitorActions() {
    }

    /** Starts one click at this Monitor; null when nothing of it may be logged. */
    public static Click begin(Object monitor, Player actor, TransactionDirection direction) {
        Click open = ACTIVE.get();
        if (open != null) {
            // A Monitor click inside another one: neither can be told apart from the other.
            open.invalid = true;
            return null;
        }
        if (!(actor instanceof ServerPlayer player) || !(monitor instanceof BlockEntity block)
                || !block.getClass().getName().equals(MONITOR)
                || !(block.getLevel() instanceof ServerLevel level)) return null;
        BlockPos pos = block.getBlockPos().immutable();
        if (!eligible(player, level) || !level.hasChunkAt(pos) || level.getBlockEntity(pos) != block
                || !EventTrailManager.getInstance().admitCapture()) return null;
        var frame = AuditBlockLocations.capture(level, pos);
        if (frame.isEmpty() || !frame.get().isCurrent()) return null;
        Click click = new Click(player, level, pos, block, frame.get(), direction);
        ACTIVE.set(click);
        return click;
    }

    /** What the network took or gave in one call of the open click. A refusal moved nothing and is not remembered. */
    public static void moved(ResourceKey resource, long requested, Actor actor, long quantity,
                             TransactionDirection direction) {
        Click click = ACTIVE.get();
        if (click == null || quantity <= 0L || !(resource instanceof ItemResource item)) return;
        try {
            if (quantity > requested || direction != click.direction || !RefinedStorageTransactionBridge
                    .actorMatchesPlayer(actor, click.player.getGameProfile().getName())) {
                click.invalid = true;
            }
            click.moved.merge(InventoryItemIdentity.of(item.toItemStack(1L)), quantity, Math::addExact);
        } catch (RuntimeException | LinkageError failure) {
            click.invalid = true;
            throw failure;
        }
    }

    /** Ends the click: one row for each kind of item, or one gap when items moved but the click is not proven. */
    public static void finish(Click click, boolean completed) {
        if (click == null) return;
        if (ACTIVE.get() == click) ACTIVE.remove();
        if (click.moved.isEmpty()) return;
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!ContainerTransactionRecordingPolicy.enabled(click.direction) || !manager.admitCapture()) return;

        var location = click.frame.currentLocation();
        String refusal = click.commandRan() ? "Storage Monitor click during command"
                : !completed || click.invalid ? "Storage Monitor click not proven"
                : location.isEmpty() || !eligible(click.player, click.level)
                        || click.level.getBlockEntity(click.pos) != click.block ? "Storage Monitor or player changed" : null;
        if (refusal != null) {
            RecordingGaps.drop(AdapterKey.REFINED_STORAGE, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, refusal);
            return;
        }

        var at = location.orElseThrow();
        String label = DisplayNameResolver.blockDisplayName(click.block.getBlockState().getBlock());
        String dimension = click.level.dimension().location().toString();
        var target = ContainerTarget.block(at.dimensionId().toString(), at.position(),
                label == null || label.isBlank() ? "Storage Monitor" : label, BackingContextKind.NETWORK,
                "refinedstorage:storage_monitor:" + dimension + '@' + click.pos.getX() + ',' + click.pos.getY() + ','
                        + click.pos.getZ());
        long id = NEXT_CLICK.incrementAndGet();
        boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            long sequence = 0L;
            for (var item : click.moved.entrySet()) {
                var evidence = new InventoryTransactionEvidence(click.when, click.player.getUUID(),
                        click.player.getGameProfile().getName(), false, id, ++sequence, click.direction, item.getKey(),
                        item.getValue(), target, PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                        InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            }
        });
        if (!stored) throw new IllegalStateException("Storage Monitor rows were refused");
        DirectStoreClaims.claimForAction(click.level, click.pos);
    }

    private static boolean eligible(ServerPlayer player, ServerLevel level) {
        return player.server != null && player.server.isSameThread() && player.serverLevel() == level
                && !player.isRemoved() && !player.isSpectator() && EventTrailEventHandler.isAdmittedPlayer(player)
                && level.getEntity(player.getUUID()) == player;
    }

    public static final class Click {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final BlockEntity block;
        private final AuditBlockLocations.Frame frame;
        private final TransactionDirection direction;
        private final Map<InventoryItemIdentity, Long> moved = new LinkedHashMap<>();
        private final long when = System.currentTimeMillis();
        private final long commandsBefore = CommandEntryCount.count();
        private final boolean commandAtStart = CommandPresence.inCommand();
        private boolean invalid;

        private Click(ServerPlayer player, ServerLevel level, BlockPos pos, BlockEntity block,
                      AuditBlockLocations.Frame frame, TransactionDirection direction) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.block = block;
            this.frame = frame;
            this.direction = direction;
        }

        private boolean commandRan() {
            return commandAtStart || CommandPresence.inCommand() || CommandEntryCount.count() != commandsBefore;
        }
    }
}
