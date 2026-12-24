package io.github.betapetey.eventtrail.inventory.adapters.transferlabels;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.ContainerLabelFallbacks;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.adapters.sophisticated.SophisticatedStorageNames;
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
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/** Records the stacks handed to the player by their own Transfer Labels removal. */
public final class TransferLabelsRemovals {
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Removal> REMOVAL = new ThreadLocal<>();
    private static final AtomicLong NEXT_REMOVAL = new AtomicLong();
    private static final String PROVIDER = "transfer_labels-removal-0.1.9";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private TransferLabelsRemovals() {}

    public static boolean isLabelDig(ServerboundPlayerActionPacket.Action action) {
        return action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK;
    }

    public static Packet beginPacket(ServerPlayer player) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player)) return null;
            Packet packet = new Packet(player);
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:TransferLabelsRemovals.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet) {
        if (packet == null) return;
        packet.valid = false;
        if (PACKET.get() == packet) PACKET.remove();
        Removal removal = REMOVAL.get();
        if (removal != null && removal.packet == packet) {
            removal.valid = false;
            REMOVAL.remove();
        }
    }

    public static Removal beginRemoval(Player player, ServerLevel level, BlockPos pos, Direction face) {
        Removal previous = REMOVAL.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            Packet packet = PACKET.get();
            if (packet == null || !packet.valid || player != packet.player || CommandPresence.inCommand()) return null;
            ServerPlayer owner = packet.player;
            if (!eligible(owner) || level != owner.serverLevel() || pos == null || face == null
                    || !level.hasChunkAt(pos) || !owner.canInteractWithBlock(pos, 1.0)) return null;
            var frame = AuditBlockLocations.capture(level, pos);
            if (frame.isEmpty() || !frame.get().isCurrent()
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_REMOVAL.incrementAndGet();
            if (id <= 0) return null;
            Removal removal = new Removal(packet, owner, level, pos.immutable(), face, frame.get(), id);
            REMOVAL.set(removal);
            return removal;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:TransferLabelsRemovals.beginRemoval", failure);
            return null;
        }
    }

    public static void handOver(Player player, ItemStack stack, Runnable call) {
        Removal removal = REMOVAL.get();
        if (removal == null || !removal.valid) {
            call.run();
            return;
        }
        try {
            removal.handOvers += 1;
            if (removal.handOvers > 3 || player != removal.player) {
                removal.valid = false;
            } else if (stack != null && !stack.isEmpty()) {
                // Delivery can shrink the original stack, including its dropped remainder.
                removal.stacks.add(stack.copy());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            removal.valid = false;
            failed("adapter:TransferLabelsRemovals.handOver", failure);
        }

        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            if (!completed) removal.valid = false;
        }
    }

    public static void finishRemoval(Removal removal, boolean normalReturn) {
        if (removal == null) return;
        try {
            ServerPlayer player = removal.player;
            if (REMOVAL.get() != removal || !normalReturn || !removal.valid || removal.stacks.isEmpty()
                    || PACKET.get() != removal.packet || !removal.packet.valid
                    || !AdapterFailSafe.active(AdapterKey.TRANSFER_LABELS)
                    || CommandPresence.inCommand() || !enabled(player)
                    || player.serverLevel() != removal.level
                    || player.gameMode.getGameModeForPlayer() != removal.openingMode
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)) return;
            var located = removal.frame.currentLocation();
            if (located.isEmpty()) return;
            var location = located.get();
            String dimension = location.dimensionId().toString();
            BlockPos pos = location.position();
            String context = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ()
                    + "|transfer_labels:" + removal.face.getSerializedName();
            ContainerTarget target = ContainerTarget.block(dimension, pos, removal.label,
                    BackingContextKind.WORLD_BLOCK, context);

            EventTrailManager manager = EventTrailManager.getInstance();
            ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                for (ItemStack stack : removal.stacks) {
                    var evidence = new InventoryTransactionEvidence(removal.when, player.getUUID(),
                            player.getGameProfile().getName(), false, removal.id, 1L, TransactionDirection.WITHDRAWAL,
                            InventoryItemIdentity.of(stack), stack.getCount(), target, PROVIDER,
                            EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            });
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            removal.valid = false;
            if (REMOVAL.get() == removal) REMOVAL.remove();
        }
    }

    private static String hostLabel(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return AdapterKey.TRANSFER_LABELS.displayName();
        BlockEntity host = state.hasBlockEntity() ? level.getBlockEntity(pos) : null;
        if (isSophisticatedStorage(host)) {
            try {
                Optional<String> name = SophisticatedStorageNames.forPlaced(host);
                if (name.isPresent()) return name.get();
            } catch (LinkageError otherVersion) {
                ContainerLabelFallbacks.fellBack(AdapterKey.TRANSFER_LABELS.displayName(), "TransferLabelsRemovals.hostLabel",
                        otherVersion);
            }
        }
        // A wooden storage's own block name still has open places ("%s%sBarrel"); no row may show them.
        String label = DisplayNameResolver.normalizeDisplayText(state.getBlock().getName().getString());
        return label == null ? AdapterKey.TRANSFER_LABELS.displayName() : label;
    }

    /** By name, so that nothing of Sophisticated Storage is loaded on a server without it. */
    private static boolean isSophisticatedStorage(BlockEntity host) {
        for (Class<?> type = host == null ? null : host.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("net.p3pp3rf1y.sophisticatedstorage.block.StorageBlockEntity")) return true;
        }
        return false;
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.TRANSFER_LABELS, site, failure);
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:TransferLabelsRemovals.finishRemoval", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Transfer Labels removal ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning must never affect the mod's interaction outcome.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private boolean valid = true;

        private Packet(ServerPlayer player) {
            this.player = player;
        }
    }

    public static final class Removal {
        private final Packet packet;
        private final ServerPlayer player;
        private final GameType openingMode;
        private final ServerLevel level;
        private final BlockPos pos;
        private final Direction face;
        private final AuditBlockLocations.Frame frame;
        private final long when = System.currentTimeMillis();
        private final long id;
        private final String label;
        private final List<ItemStack> stacks = new ArrayList<>(3);
        private int handOvers;
        private boolean valid = true;

        private Removal(Packet packet, ServerPlayer player, ServerLevel level, BlockPos pos, Direction face,
                        AuditBlockLocations.Frame frame, long id) {
            this.packet = packet;
            this.player = player;
            this.openingMode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
            this.face = face;
            this.frame = frame;
            this.id = id;
            this.label = hostLabel(level, this.pos);
        }
    }
}
