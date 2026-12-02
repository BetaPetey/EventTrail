package io.github.betapetey.eventtrail.inventory.adapters.electroenergetics;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.CreativeStoreMoves;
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
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Records the items consumed or handed back by the player's own panel and fuse holder operations. */
public final class ElectroenergeticsDirectActions {
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_PACKET = new AtomicLong();
    private static final String PROVIDER = "electroenergetics-1.1.4";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final String PANEL_BLOCK = "com.george_vi.electroenergetics.content.electrical_panel.ElectricalPanelBlock";
    private static final String PANEL_ENTITY =
            "com.george_vi.electroenergetics.content.electrical_panel.ElectricalPanelBlockEntity";
    private static final String ATTACHMENT_PACKAGE =
            "com.george_vi.electroenergetics.content.electrical_panel.attachments.";
    private static final Set<String> PANEL_DROP_OWNERS = Set.of(
            ATTACHMENT_PACKAGE + "PanelAttachment",
            ATTACHMENT_PACKAGE + "BaseEnergyMeterAttachment",
            ATTACHMENT_PACKAGE + "MCBPanelAttachment");
    private static final String FUSE_HOLDER_BLOCK = "com.george_vi.electroenergetics.content.fuse.FuseHolderBlock";
    private static final int MAX_MOVES = 4;

    /** The classes whose block positions this adapter records itself; GF-DIRECTSTORE, when it lands, refuses these positions. */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(PANEL_BLOCK, FUSE_HOLDER_BLOCK,
            "com.george_vi.electroenergetics.content.electrical_panel.ElectricalPanelBlockEntity",
            "com.george_vi.electroenergetics.content.fuse.FuseHolderBlockEntity");

    private ElectroenergeticsDirectActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null) return null;
            ServerLevel level = player.serverLevel();
            if (!level.hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)
                    || !supported(level.getBlockState(pos).getBlock().getClass().getName())
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_PACKET.incrementAndGet();
            if (id <= 0L) return null;

            Packet packet = new Packet(player, level, pos.immutable(), hand, System.currentTimeMillis(), id);
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:ElectroenergeticsDirectActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        String site = "adapter:ElectroenergeticsDirectActions.finishPacket";
        try {
            if (PACKET.get() != packet || !completed || !packet.valid || INTERACTION.get() != null
                    || packet.moves.isEmpty() || !enabled(packet.player) || packet.player.serverLevel() != packet.level) {
                return;
            }

            List<ContainerTarget> targets = new ArrayList<>(packet.moves.size());
            for (Move move : packet.moves) {
                if (!ContainerTransactionRecordingPolicy.enabled(move.direction)) return;
                var current = move.frame.currentLocation();
                if (current.isEmpty()) return;

                var location = current.orElseThrow();
                BlockPos pos = location.position();
                String dimension = location.dimensionId().toString();
                String context = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|electroenergetics";
                targets.add(ContainerTarget.block(dimension, pos, move.label, BackingContextKind.WORLD_BLOCK, context));
            }

            if (!packet.modeUnchanged()) return;
            EventTrailManager manager = EventTrailManager.getInstance();
            // All locations and policies passed before the writer sees any row.
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                for (int index = 0; index < packet.moves.size(); index++) {
                    Move move = packet.moves.get(index);
                    var evidence = new InventoryTransactionEvidence(packet.when, packet.player.getUUID(),
                            packet.player.getGameProfile().getName(), false, packet.id, 1L, move.direction,
                            InventoryItemIdentity.of(move.stack), move.quantity, targets.get(index), PROVIDER,
                            EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            });
            if (!stored) actionNotRecorded(site, new IllegalStateException("Electro Energetics batch was refused"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(site, failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) {
                Interaction active = INTERACTION.get();
                if (active != null) active.valid = false;
                INTERACTION.remove();
                PACKET.remove();
            }
        }
    }

    public static ItemInteractionResult use(String blockClassName, ItemStack stack, Level level, BlockPos pos,
                                            Player player, InteractionHand hand, Supplier<ItemInteractionResult> call) {
        Packet packet = null;
        Interaction interaction = null;
        try {
            packet = packetForInteraction();
            if (packet != null) {
                interaction = beginInteraction(packet, Kind.USE, blockClassName, stack, level, pos, player, hand);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            if (packet != null) packet.valid = false;
            failed("adapter:ElectroenergeticsDirectActions.use", failure);
        }
        return runInteraction(interaction, snapshotCreativePanel(interaction), ItemInteractionResult.SUCCESS, call);
    }

    public static InteractionResult wrench(String blockClassName, UseOnContext context, Supplier<InteractionResult> call) {
        Packet packet = null;
        Interaction interaction = null;
        try {
            packet = packetForInteraction();
            if (packet != null && context != null) {
                interaction = beginInteraction(packet, Kind.WRENCH, blockClassName, null, context.getLevel(),
                        context.getClickedPos(), context.getPlayer(), context.getHand());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            if (packet != null) packet.valid = false;
            failed("adapter:ElectroenergeticsDirectActions.wrench", failure);
        }
        return runInteraction(interaction, snapshotCreativePanel(interaction), InteractionResult.SUCCESS, call);
    }

    private static Packet packetForInteraction() {
        Interaction previous = INTERACTION.get();
        if (previous != null) {
            invalidate(previous);
            return null;
        }
        Packet packet = PACKET.get();
        return packet != null && packet.valid ? packet : null;
    }

    private static Interaction beginInteraction(Packet packet, Kind kind, String blockClassName, ItemStack stack,
                                                Level level, BlockPos pos, Player player, InteractionHand hand) {
        if (!supported(blockClassName) || (kind == Kind.WRENCH && !PANEL_BLOCK.equals(blockClassName))
                || level != packet.level || player != packet.player || !packet.pos.equals(pos)
                || hand != packet.hand || !packet.modeUnchanged() || !eligible(packet.player)) return null;
        if (kind == Kind.USE && (stack == null || stack != player.getItemInHand(hand))) return null;

        var state = level.getBlockState(pos);
        if (!blockClassName.equals(state.getBlock().getClass().getName())) return null;
        var capture = AuditBlockLocations.capture(level, pos);
        if (capture.isEmpty() || !capture.orElseThrow().isCurrent()) return null;
        String label = state.isAir() ? "" : state.getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.ELECTROENERGETICS.displayName();
        if (!packet.valid || !EventTrailManager.getInstance().admitCapture()) return null;

        Interaction interaction = new Interaction(packet, kind, blockClassName, stack, capture.orElseThrow(), label);
        INTERACTION.set(interaction);
        return interaction;
    }

    private static <T> T runInteraction(Interaction interaction, PanelSnapshot snapshot, T success, Supplier<T> call) {
        if (interaction == null) return call.get();
        boolean returned = false;
        boolean consumed = false;
        try {
            T result = call.get();
            returned = true;
            consumed = result == success;
            if (consumed && isCreativePanel(interaction)) stageCreativePanelMove(interaction, snapshot);
            return result;
        } finally {
            if (!returned) invalidate(interaction);
            finishInteraction(interaction, consumed);
        }
    }

    private static boolean isCreativePanel(Interaction interaction) {
        return interaction != null && interaction.packet.mode == GameType.CREATIVE
                && PANEL_BLOCK.equals(interaction.blockClassName);
    }

    private static PanelSnapshot snapshotCreativePanel(Interaction interaction) {
        if (!isCreativePanel(interaction)) return null;
        Packet packet = interaction.packet;
        try {
            if (CommandPresence.inCommand()) return null;
            long commandCount = CommandEntryCount.count();
            BlockEntity panel = packet.level.getBlockEntity(packet.pos);
            if (panel == null || panel.isRemoved() || !PANEL_ENTITY.equals(panel.getClass().getName())) return null;
            Object[] attachments = readPanelAttachments(panel);
            if (attachments == null) return null;
            ItemStack hand = interaction.kind == Kind.USE ? interaction.held : packet.player.getItemInHand(packet.hand);
            return new PanelSnapshot(panel, attachments, attachments.clone(), hand, hand.getCount(), hand.copy(),
                    commandCount);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded("adapter:ElectroenergeticsDirectActions.snapshotCreativePanel", failure);
            return null;
        }
    }

    private static void stageCreativePanelMove(Interaction interaction, PanelSnapshot snapshot) {
        Packet packet = interaction.packet;
        try {
            if (!interaction.valid || !packet.valid || !packet.modeUnchanged()) return;
            // A creative panel move must be proven from the array alone. A native hook firing is contradictory.
            if (!interaction.moves.isEmpty()) {
                invalidate(interaction);
                return;
            }
            if (snapshot == null || CommandPresence.inCommand()
                    || packet.level.getBlockEntity(packet.pos) != snapshot.panel || snapshot.panel.isRemoved()) return;
            Object[] after = readPanelAttachments(snapshot.panel);
            if (after != snapshot.attachments || after.length != snapshot.before.length) return;

            boolean put = interaction.kind == Kind.USE;
            Object changedAttachment = null;
            for (int slot = 0; slot < after.length; slot++) {
                Object previous = snapshot.before[slot];
                Object current = after[slot];
                if (previous == current) continue;
                if (changedAttachment != null || (put ? previous != null || current == null
                        : previous == null || current != null)) return;
                changedAttachment = put ? current : previous;
            }
            if (changedAttachment == null) return;

            ItemStack handAfter = packet.player.getItemInHand(packet.hand);
            if (handAfter != snapshot.hand || handAfter.getCount() != snapshot.handCount
                    || !ItemStack.isSameItemSameComponents(handAfter, snapshot.handBefore)) return;
            ItemStack drop = readPanelDrop(changedAttachment);
            if (drop == null || (put && (snapshot.handBefore.isEmpty()
                    || drop.getItem() != snapshot.handBefore.getItem()))) return;

            boolean otherActionOpen = CommandPresence.inCommand() || CommandEntryCount.count() != snapshot.commandCount;
            var actor = CreativeStoreMoves.actor(packet.player, otherActionOpen);
            ItemStack moved = put ? snapshot.handBefore.copyWithCount(1) : drop.copy();
            TransactionDirection direction = put ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
            var proof = CreativeStoreMoves.proveSlot(actor, snapshot.handBefore, handAfter.copy(),
                    put ? ItemStack.EMPTY : moved, put ? moved : ItemStack.EMPTY, item -> !put);
            if (proof.proven() && proof.transfer().direction() == direction && proof.transfer().quantity() == 1
                    && proof.transfer().item().equals(InventoryItemIdentity.of(moved))) {
                appendMove(interaction, direction, moved);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded("adapter:ElectroenergeticsDirectActions.stageCreativePanelMove", failure);
        }
    }

    private static Object[] readPanelAttachments(BlockEntity panel) throws ReflectiveOperationException {
        var method = panel.getClass().getMethod("getAttachments");
        if (Modifier.isStatic(method.getModifiers())) return null;
        return method.invoke(panel) instanceof Object[] attachments ? attachments : null;
    }

    private static ItemStack readPanelDrop(Object attachment) throws ReflectiveOperationException {
        var method = attachment.getClass().getMethod("getDrops");
        if (Modifier.isStatic(method.getModifiers()) || !PANEL_DROP_OWNERS.contains(method.getDeclaringClass().getName())) {
            return null;
        }
        if (method.invoke(attachment) instanceof List<?> drops && drops.size() == 1
                && drops.getFirst() instanceof ItemStack stack && !stack.isEmpty() && stack.getCount() == 1) {
            return stack;
        }
        return null;
    }

    public static void shrink(ItemStack stack, int count, Runnable call) {
        Interaction interaction = active(Kind.USE);
        String site = "adapter:ElectroenergeticsDirectActions.shrink";
        ItemStack held = null;
        int countBefore = 0;
        try {
            if (interaction != null && stack == interaction.held && count == 1 && !stack.isEmpty()
                    && interaction.moves.isEmpty()) {
                held = stack.copyWithCount(1);
                countBefore = stack.getCount();
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }

        if (held == null) {
            call.run();
            return;
        }
        runObservedCall(interaction, call);
        try {
            if (stack.getCount() == countBefore - 1) appendMove(interaction, TransactionDirection.DEPOSIT, held);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }
    }

    public static void takeBack(Inventory inventory, ItemStack stack, Runnable call) {
        Interaction interaction = active(Kind.USE);
        String site = "adapter:ElectroenergeticsDirectActions.takeBack";
        ItemStack handed = null;
        try {
            if (interaction != null && FUSE_HOLDER_BLOCK.equals(interaction.blockClassName)
                    && inventory == interaction.packet.player.getInventory() && stack != null && !stack.isEmpty()) {
                handed = stack.copy();
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }

        if (handed == null) {
            call.run();
            return;
        }
        runObservedCall(interaction, call);
        try {
            appendMove(interaction, TransactionDirection.WITHDRAWAL, handed);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }
    }

    public static void handBack(List<ItemStack> drops, Consumer<ItemStack> consumer, Runnable call) {
        Interaction interaction = active(Kind.WRENCH);
        if (interaction == null || !interaction.moves.isEmpty() || drops == null) {
            call.run();
            return;
        }

        String site = "adapter:ElectroenergeticsDirectActions.handBack";
        List<ItemStack> copies = new ArrayList<>();
        try {
            for (ItemStack stack : drops) {
                if (stack == null || stack.isEmpty()) continue;
                if (copies.size() == MAX_MOVES) {
                    invalidate(interaction);
                    break;
                }
                copies.add(stack.copy());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }

        if (copies.isEmpty() || !interaction.valid) {
            call.run();
            return;
        }
        runObservedCall(interaction, call);
        try {
            for (ItemStack stack : copies) appendMove(interaction, TransactionDirection.WITHDRAWAL, stack);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            invalidate(interaction);
            actionNotRecorded(site, failure);
        }
    }

    private static void runObservedCall(Interaction interaction, Runnable call) {
        boolean returned = false;
        try {
            call.run();
            returned = true;
        } finally {
            if (!returned) invalidate(interaction);
        }
    }

    private static Interaction active(Kind kind) {
        Interaction interaction = INTERACTION.get();
        return interaction != null && interaction.kind == kind && interaction.valid
                && PACKET.get() == interaction.packet && interaction.packet.valid ? interaction : null;
    }

    private static void appendMove(Interaction interaction, TransactionDirection direction, ItemStack stack) {
        if (!interaction.valid || !interaction.packet.valid) return;
        if (interaction.moves.size() == MAX_MOVES || otherDirection(interaction.moves, direction)) {
            invalidate(interaction);
            return;
        }
        int quantity = stack.getCount();
        if (quantity > 0) interaction.moves.add(new Move(direction, stack, quantity, interaction.frame, interaction.label));
    }

    private static void finishInteraction(Interaction interaction, boolean consumed) {
        if (INTERACTION.get() != interaction) return;
        Packet packet = interaction.packet;
        try {
            if (PACKET.get() != packet || !packet.valid || !packet.modeUnchanged()
                    || !interaction.valid || interaction.moves.isEmpty()) return;
            TransactionDirection direction = interaction.moves.getFirst().direction;
            if (!consumed || packet.moves.size() + interaction.moves.size() > MAX_MOVES
                    || otherDirection(packet.moves, direction) || !enabled(packet.player)
                    || packet.player.serverLevel() != packet.level || !ContainerTransactionRecordingPolicy.enabled(direction)
                    || interaction.frame.currentLocation().isEmpty()) {
                packet.valid = false;
                return;
            }
            packet.moves.addAll(interaction.moves);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("adapter:ElectroenergeticsDirectActions.finishInteraction", failure);
        } finally {
            interaction.valid = false;
            INTERACTION.remove();
        }
    }

    private static boolean otherDirection(List<Move> moves, TransactionDirection direction) {
        return !moves.isEmpty() && moves.getFirst().direction != direction;
    }

    private static boolean supported(String blockClassName) {
        return PANEL_BLOCK.equals(blockClassName) || FUSE_HOLDER_BLOCK.equals(blockClassName);
    }

    private static void invalidate(Interaction interaction) {
        interaction.valid = false;
        interaction.packet.valid = false;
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

    private static void actionNotRecorded(String site, Throwable failure) {
        failed(site, failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create: Electro Energetics action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // The diagnostic must preserve the original interaction's outcome.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.ELECTROENERGETICS, site, failure);
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final GameType mode;
        private final ServerLevel level;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final long when;
        private final long id;
        private final List<Move> moves = new ArrayList<>();
        private boolean valid = true;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand, long when, long id) {
            this.player = player;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
            this.hand = hand;
            this.when = when;
            this.id = id;
        }

        private boolean modeUnchanged() {
            if (player.gameMode.getGameModeForPlayer() == mode) return true;
            // A later switch back must not make this packet's evidence publishable.
            valid = false;
            return false;
        }
    }

    private enum Kind { USE, WRENCH }

    private static final class Interaction {
        // The player, level, position and hand are the packet's immutable context.
        private final Packet packet;
        private final Kind kind;
        private final String blockClassName;
        private final ItemStack held;
        private final AuditBlockLocations.Frame frame;
        private final String label;
        private final List<Move> moves = new ArrayList<>();
        private boolean valid = true;

        private Interaction(Packet packet, Kind kind, String blockClassName, ItemStack held,
                            AuditBlockLocations.Frame frame, String label) {
            this.packet = packet;
            this.kind = kind;
            this.blockClassName = blockClassName;
            this.held = held;
            this.frame = frame;
            this.label = label;
        }
    }

    private record Move(TransactionDirection direction, ItemStack stack, int quantity, AuditBlockLocations.Frame frame,
                        String label) {}

    private record PanelSnapshot(BlockEntity panel, Object[] attachments, Object[] before, ItemStack hand, int handCount,
                                 ItemStack handBefore, long commandCount) {}
}
