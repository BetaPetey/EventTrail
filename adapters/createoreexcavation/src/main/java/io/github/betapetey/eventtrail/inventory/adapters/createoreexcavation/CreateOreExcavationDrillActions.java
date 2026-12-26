package io.github.betapetey.eventtrail.inventory.adapters.createoreexcavation;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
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
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Records a single verified drill bit move after its player packet returns normally. */
public final class CreateOreExcavationDrillActions {
    /** The classes whose blocks this adapter records itself; finishInteraction claims the block of each move. */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(
            "com.tom.createores.block.entity.ExcavatingBlockEntity",
            "com.tom.createores.block.entity.ExcavatingBlockEntityImpl",
            "com.tom.createores.block.entity.DrillBlockEntity",
            "com.tom.createores.block.entity.ExtractorBlockEntity");

    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "createoreexcavation-drill-1.6.8";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private CreateOreExcavationDrillActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null
                    || !player.serverLevel().hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)) return null;
            // The clicked block can be a ghost part. Admit capture only when its controller is observed.
            Packet packet = new Packet(player, player.serverLevel(), hand);
            PACKET.set(packet);
            return packet;
        } catch (Throwable failure) {
            failed("adapter:CreateOreExcavationDrillActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        // The claimed move still has no entry, and nothing else has counted it.
        boolean owed = false;
        try {
            Interaction action = packet.finished;
            owed = PACKET.get() == packet && action != null
                    && ContainerTransactionRecordingPolicy.enabled(action.move.direction());
            if (!owed || !completed || !packet.valid || INTERACTION.get() != null || !eligible(packet.player)
                    || packet.player.serverLevel() != packet.level
                    || packet.mode != packet.player.gameMode.getGameModeForPlayer()) return;
            if (!EventTrailManager.getInstance().admitCapture()) {
                owed = false; // counted there
                return;
            }
            AuditLocation location = action.frame.currentLocation().orElse(null);
            if (location == null || !packet.valid) return;

            BlockPos pos = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, pos, action.label, BackingContextKind.WORLD_BLOCK,
                    dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|createoreexcavation");
            EventTrailManager manager = EventTrailManager.getInstance();
            boolean recorded = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                Move move = action.move;
                var evidence = new InventoryTransactionEvidence(action.when, packet.player.getUUID(),
                        packet.player.getGameProfile().getName(), false, action.id, 1L, move.direction(),
                        InventoryItemIdentity.of(move.stack()), move.stack().getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
            owed = false;
            if (!recorded) {
                actionNotRecorded(new IllegalStateException("Audit storage declined the drill bit move"));
            }
        } catch (Throwable failure) {
            owed = false; // counted there
            actionNotRecorded(failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) PACKET.remove();
            if (owed) RecordingGaps.drop(AdapterKey.CREATE_ORE_EXCAVATION, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                    "Drill bit click that was not one finished move");
        }
    }

    private static Interaction beginInteraction(Level level, BlockPos controllerPos, Player player) {
        Interaction previous = INTERACTION.get();
        if (previous != null) {
            previous.valid = false;
            previous.packet.valid = false;
            return null;
        }
        Packet packet = PACKET.get();
        if (packet == null || !packet.valid) return null;
        try {
            if (!(level instanceof ServerLevel serverLevel) || packet.player != player || packet.level != serverLevel
                    || packet.player.serverLevel() != serverLevel || !eligible(packet.player)
                    || packet.mode != packet.player.gameMode.getGameModeForPlayer()) return null;
            if (packet.finished != null) {
                packet.valid = false;
                return null;
            }
            BlockPos pos = controllerPos.immutable();
            AuditBlockLocations.Frame frame = AuditBlockLocations.capture(level, pos).orElse(null);
            if (frame == null || !frame.isCurrent()) return null;
            var state = level.getBlockState(pos);
            String name = state.isAir() ? "" : state.getBlock().getName().getString();
            String label = name.isBlank() ? AdapterKey.CREATE_ORE_EXCAVATION.displayName() : name;
            if (!EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;

            Interaction action = new Interaction(packet, pos, frame, System.currentTimeMillis(), id, label);
            INTERACTION.set(action);
            return action;
        } catch (Throwable failure) {
            failed("adapter:CreateOreExcavationDrillActions.beginInteraction", failure);
            return null;
        }
    }

    public static ItemInteractionResult insertClick(Level level, BlockPos controllerPos, Player player,
                                                    InteractionHand hand, Supplier<ItemStack> drill,
                                                    Supplier<ItemInteractionResult> call) {
        Interaction action = beginInteraction(level, controllerPos, player);
        if (action == null) return call.get();
        boolean consumed = false;
        try {
            if (action.packet.hand != hand) return call.get();

            ItemStack held;
            int heldBefore;
            ItemStack heldCopy;
            ItemStack drillBefore;
            try {
                held = player.getItemInHand(hand);
                heldBefore = held.getCount();
                heldCopy = held.copyWithCount(1);
                drillBefore = drill.get().copy();
            } catch (Throwable failure) {
                action.valid = false;
                failed("adapter:CreateOreExcavationDrillActions.insertClick", failure);
                return call.get();
            }

            ItemInteractionResult result = call.get();
            try {
                consumed = result != null && result.consumesAction();
                ItemStack drillAfter = drill.get();
                if (consumed && drillBefore.isEmpty() && !drillAfter.isEmpty() && drillAfter.getCount() == 1
                        && ItemStack.isSameItemSameComponents(drillAfter, heldCopy)
                        && held.getCount() == heldBefore - 1) {
                    action.move = new Move(TransactionDirection.DEPOSIT, drillAfter.copy());
                } else {
                    action.valid = false;
                }
            } catch (Throwable failure) {
                action.valid = false;
                failed("adapter:CreateOreExcavationDrillActions.insertClick", failure);
            }
            return result;
        } finally {
            finishInteraction(action, consumed);
        }
    }

    public static InteractionResult takeClick(Level level, BlockPos controllerPos, Player player,
                                              Supplier<ItemStack> drill, Supplier<InteractionResult> call) {
        Interaction action = beginInteraction(level, controllerPos, player);
        if (action == null) return call.get();
        boolean consumed = false;
        try {
            ItemStack drillBefore;
            try {
                // Inventory.add can empty the same stack that the controller passed in.
                drillBefore = drill.get().copy();
            } catch (Throwable failure) {
                action.valid = false;
                failed("adapter:CreateOreExcavationDrillActions.takeClick", failure);
                return call.get();
            }

            InteractionResult result = call.get();
            try {
                consumed = result != null && result.consumesAction();
                ItemStack drillAfter = drill.get();
                if (consumed && !drillBefore.isEmpty() && drillBefore.getCount() == 1 && drillAfter.isEmpty()) {
                    action.move = new Move(TransactionDirection.WITHDRAWAL, drillBefore);
                } else {
                    action.valid = false;
                }
            } catch (Throwable failure) {
                action.valid = false;
                failed("adapter:CreateOreExcavationDrillActions.takeClick", failure);
            }
            return result;
        } finally {
            finishInteraction(action, consumed);
        }
    }

    private static void finishInteraction(Interaction action, boolean consumed) {
        try {
            Packet packet = action.packet;
            if (INTERACTION.get() == action && consumed && action.valid && action.move != null
                    && PACKET.get() == packet && packet.valid) {
                // Commit only when the enclosing packet also returns normally.
                packet.finished = action;
                // From here on this adapter speaks for the click: the general direct-store rule closes before it.
                DirectStoreClaims.claimForAction(packet.level, action.pos);
            }
        } finally {
            action.valid = false;
            if (INTERACTION.get() == action) INTERACTION.remove();
        }
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE_ORE_EXCAVATION, site, failure);
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:CreateOreExcavationDrillActions.finishPacket", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create Ore Excavation drill bit move ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A diagnostic must leave the interaction's outcome intact.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final InteractionHand hand;
        private final GameType mode;
        private boolean valid = true;
        private Interaction finished;

        private Packet(ServerPlayer player, ServerLevel level, InteractionHand hand) {
            this.player = player;
            this.level = level;
            this.hand = hand;
            this.mode = player.gameMode.getGameModeForPlayer();
        }
    }

    private static final class Interaction {
        private final Packet packet;
        private final BlockPos pos;
        private final AuditBlockLocations.Frame frame;
        private final long when;
        private final long id;
        private final String label;
        private boolean valid = true;
        private Move move;

        private Interaction(Packet packet, BlockPos pos, AuditBlockLocations.Frame frame, long when, long id,
                            String label) {
            this.packet = packet;
            this.pos = pos;
            this.frame = frame;
            this.when = when;
            this.id = id;
            this.label = label;
        }
    }

    private record Move(TransactionDirection direction, ItemStack stack) {}
}
