package io.github.betapetey.eventtrail.inventory.adapters.createconfection;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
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
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Records the vanilla hand and inventory operations inside a player's food tray interaction. */
public final class CreateConfectionTrayActions {
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "createmechanicalconfection-tray-0.3.0";
    private static final String FOOD_TRAY_ENTITY =
            "com.upo.createmechanicalconfection.content.blocks.foodtray.FoodTrayBlockEntity";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final boolean DROPPED_COUNTS_AS_WITHDRAWN = true; // Owner Q515 for this job; false = only what entered the inventory counts

    private CreateConfectionTrayActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null) return null;
            ServerLevel level = player.serverLevel();
            if (!level.hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)) return null;
            Packet packet = new Packet(player, level, pos.immutable());
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CreateConfectionTrayActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        List<PendingCreativePut> pending = packet.pendingCreativePuts;
        packet.pendingCreativePuts = null;
        try {
            if (!completed || pending == null || INTERACTION.get() != null) return;
            for (PendingCreativePut put : pending) {
                if (PACKET.get() != packet || !packet.valid || !packet.modeUnchanged()
                        || !enabled(packet.player) || packet.player.serverLevel() != packet.level
                        || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)) return;
                if (commandSince(put.interaction().creativePut)
                        || !put.interaction().frame.currentLocation().filter(put.location()::equals).isPresent()) continue;
                publish(put.interaction(), put.move(), put.location());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            // Hooked moves publish at the inner return. Any scope still open here is incomplete.
            packet.valid = false;
            Interaction interaction = INTERACTION.get();
            if (interaction != null && interaction.packet == packet) {
                interaction.valid = false;
                INTERACTION.remove();
            }
            if (PACKET.get() == packet) PACKET.remove();
        }
    }

    public static Interaction beginInteraction(Level level, BlockPos pos, Player player) {
        Interaction previous = INTERACTION.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        Packet packet = PACKET.get();
        if (packet == null || !packet.valid || packet.interactions >= 2) return null;
        try {
            if (!(level instanceof ServerLevel serverLevel) || serverLevel != packet.level
                    || player != packet.player || serverLevel != packet.player.serverLevel()
                    || !packet.pos.equals(pos) || !packet.modeUnchanged() || !eligible(packet.player)) return null;
            var frame = AuditBlockLocations.capture(serverLevel, pos);
            if (frame.isEmpty() || !frame.get().isCurrent()) return null;
            String label = trayLabel(serverLevel, pos);
            if (!EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;
            Interaction interaction = new Interaction(packet, frame.get(), label, id);
            packet.interactions++;
            INTERACTION.set(interaction);
            if (packet.mode == GameType.CREATIVE) interaction.creativePut = snapshotCreativePut(packet);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CreateConfectionTrayActions.beginInteraction", failure);
            return null;
        }
    }

    public static void deposit(ItemStack stack, int amount, Runnable call) {
        Interaction interaction = INTERACTION.get();
        ItemStack copy = ItemStack.EMPTY;
        int countBefore = 0;
        if (canCaptureMove(interaction) && amount == 1) {
            try {
                if (stack != null && !stack.isEmpty()) {
                    countBefore = stack.getCount();
                    copy = stack.copyWithCount(1);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                interaction.valid = false;
                failed("adapter:CreateConfectionTrayActions.depositBefore", failure);
            }
        }

        runMove(interaction, call);

        if (copy == ItemStack.EMPTY || !canCaptureMove(interaction)) return;
        try {
            if (stack.getCount() == countBefore - 1) {
                interaction.move = new Move(TransactionDirection.DEPOSIT, copy);
            } else {
                interaction.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.valid = false;
            failed("adapter:CreateConfectionTrayActions.depositAfter", failure);
        }
    }

    public static void withdraw(Inventory inventory, ItemStack stack, Runnable call) {
        Interaction interaction = INTERACTION.get();
        ItemStack copy = ItemStack.EMPTY;
        int inBefore = 0;
        if (canCaptureMove(interaction) && inventory != null && inventory.player == interaction.packet.player) {
            try {
                if (stack != null && !stack.isEmpty()) {
                    copy = stack.copy();
                    inBefore = count(inventory.player, copy);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                interaction.valid = false;
                failed("adapter:CreateConfectionTrayActions.withdrawBefore", failure);
            }
        }

        runMove(interaction, call);

        if (copy == ItemStack.EMPTY || !canCaptureMove(interaction)) return;
        try {
            int entered = Math.min(copy.getCount(), Math.max(0, count(inventory.player, copy) - inBefore));
            int amount = DROPPED_COUNTS_AS_WITHDRAWN ? copy.getCount() : entered;
            if (amount > 0) {
                interaction.move = new Move(TransactionDirection.WITHDRAWAL, copy.copyWithCount(amount));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.valid = false;
            failed("adapter:CreateConfectionTrayActions.withdrawAfter", failure);
        }
    }

    private static boolean canCaptureMove(Interaction interaction) {
        if (interaction == null || !interaction.valid || PACKET.get() != interaction.packet
                || !interaction.packet.valid) return false;
        if (interaction.move == null) return true;
        interaction.valid = false;
        return false;
    }

    private static void runMove(Interaction interaction, Runnable call) {
        boolean returned = false;
        try {
            call.run();
            returned = true;
        } finally {
            if (!returned && interaction != null) interaction.valid = false;
        }
    }

    private static int count(Player player, ItemStack item) {
        Container slots = player.getInventory();
        int total = 0;
        for (int slot = 0; slot < slots.getContainerSize(); slot++) {
            ItemStack stack = slots.getItem(slot);
            if (ItemStack.isSameItemSameComponents(item, stack)) total += stack.getCount();
        }
        return total;
    }

    private static CreativePutSnapshot snapshotCreativePut(Packet packet) {
        try {
            long commandEntries = CommandEntryCount.count();
            if (CommandPresence.inCommand()) return null;
            ItemStack held = packet.player.getItemInHand(InteractionHand.MAIN_HAND);
            if (held.isEmpty()) return null;
            int heldCount = held.getCount();
            ItemStack heldCopy = held.copy();
            BlockEntity entity = packet.level.getBlockEntity(packet.pos);
            if (!isFoodTray(entity)) return null;
            TrayContents contents = readTray(entity);
            if (contents.count() < 0) return null;
            return new CreativePutSnapshot(held, heldCount, heldCopy, entity, contents, commandEntries);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CreateConfectionTrayActions.snapshotCreativePut", failure);
            return null;
        }
    }

    private static boolean isFoodTray(BlockEntity entity) {
        return entity != null && FOOD_TRAY_ENTITY.equals(entity.getClass().getName());
    }

    private static TrayContents readTray(BlockEntity entity) throws ReflectiveOperationException {
        Class<?> owner = entity.getClass();
        var type = owner.getMethod("getStoredItemType");
        var count = owner.getMethod("getStoredCount");
        if (Modifier.isStatic(type.getModifiers()) || type.getReturnType().isPrimitive()
                || Modifier.isStatic(count.getModifiers()) || count.getReturnType() != int.class) {
            throw new NoSuchMethodException("Unexpected food tray getter signature");
        }
        return new TrayContents(type.invoke(entity), (int) count.invoke(entity));
    }

    private static boolean commandSince(CreativePutSnapshot before) {
        return CommandPresence.inCommand() || CommandEntryCount.count() != before.commandEntries();
    }

    private static Move proveCreativePut(Packet packet, CreativePutSnapshot before) throws ReflectiveOperationException {
        if (CommandPresence.inCommand()) return null;
        BlockEntity entity = packet.level.getBlockEntity(packet.pos);
        if (entity != before.entity() || !isFoodTray(entity)) return null;
        TrayContents after = readTray(entity);
        TrayContents contents = before.contents();
        if (after.count() != (long) contents.count() + 1 || after.type() == null
                || (contents.count() > 0 && after.type() != contents.type())) return null;

        ItemStack held = packet.player.getItemInHand(InteractionHand.MAIN_HAND);
        if (held != before.held() || held.getCount() != before.heldCount()
                || !ItemStack.isSameItemSameComponents(held, before.heldCopy())) return null;
        ItemStack deposited = before.heldCopy().copyWithCount(1);
        var actor = CreativeStoreMoves.actor(packet.player, commandSince(before));
        var proof = CreativeStoreMoves.proveSlot(actor, before.heldCopy(), held.copy(), ItemStack.EMPTY, deposited,
                item -> false);
        if (!proof.proven() || proof.transfer().direction() != TransactionDirection.DEPOSIT
                || proof.transfer().quantity() != 1
                || !InventoryItemIdentity.of(deposited).equals(proof.transfer().item())) return null;
        return new Move(TransactionDirection.DEPOSIT, deposited);
    }

    public static void finishInteraction(Interaction interaction, boolean consumed) {
        if (interaction == null) return;
        try {
            Packet packet = interaction.packet;
            Move move = interaction.move;
            boolean creativePut = move == null && packet.mode == GameType.CREATIVE && interaction.creativePut != null;
            if (INTERACTION.get() != interaction || PACKET.get() != packet || !packet.valid
                    || !packet.modeUnchanged() || !consumed || !interaction.valid || (move == null && !creativePut)
                    || !enabled(packet.player) || packet.player.serverLevel() != packet.level) return;
            if (creativePut) {
                move = proveCreativePut(packet, interaction.creativePut);
                if (move == null || !interaction.valid || !packet.valid || !packet.modeUnchanged()) return;
                interaction.move = move;
            }
            if (!ContainerTransactionRecordingPolicy.enabled(move.direction())) return;
            var currentLocation = interaction.frame.currentLocation();
            if (currentLocation.isEmpty()) return;
            var location = currentLocation.get();
            if (creativePut) {
                // Keep the proof from the mod call; only the new row waits for the packet's last mode check.
                if (packet.pendingCreativePuts == null) packet.pendingCreativePuts = new ArrayList<>(2);
                packet.pendingCreativePuts.add(new PendingCreativePut(interaction, move, location));
            } else {
                publish(interaction, move, location);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            if (interaction.move == null && interaction.creativePut != null) interaction.valid = false;
            actionNotRecorded(failure);
        } finally {
            interaction.valid = false;
            if (INTERACTION.get() == interaction) INTERACTION.remove();
        }
    }

    private static void publish(Interaction interaction, Move move, AuditLocation location) {
        Packet packet = interaction.packet;
        BlockPos position = location.position();
        String dimension = location.dimensionId().toString();
        ContainerTarget target = ContainerTarget.block(dimension, position, interaction.label,
                BackingContextKind.WORLD_BLOCK, dimension + "|" + position.getX() + "," + position.getY()
                        + "," + position.getZ() + "|createmechanicalconfection");
        EventTrailManager manager = EventTrailManager.getInstance();
        boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            var evidence = new InventoryTransactionEvidence(interaction.when, packet.player.getUUID(),
                    packet.player.getGameProfile().getName(), false, interaction.id, 1L, move.direction(),
                    InventoryItemIdentity.of(move.stack()), move.stack().getCount(), target, PROVIDER,
                    EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
            batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
        });
        if (!stored) actionNotRecorded(new IllegalStateException("Food tray action was refused by the audit batch"));
    }

    private static String trayLabel(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        if (state.isAir()) return AdapterKey.CREATE_MECHANICAL_CONFECTION.displayName();
        String name = state.getBlock().getName().getString();
        return name.isBlank() ? AdapterKey.CREATE_MECHANICAL_CONFECTION.displayName() : name;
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
        failed("adapter:CreateConfectionTrayActions.finishInteraction", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create:Mechanical Confection food tray action ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A diagnostic failure must not affect the interaction.
        }
    }

    private static void failed(String site, Throwable failure) {
        try {
            AdapterFailSafe.report(AdapterKey.CREATE_MECHANICAL_CONFECTION, site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // The mod's operation must still run if the fail-safe itself is unavailable.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final GameType mode;
        private final ServerLevel level;
        private final BlockPos pos;
        private boolean valid = true;
        private int interactions;
        private List<PendingCreativePut> pendingCreativePuts;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos) {
            this.player = player;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
        }

        private boolean modeUnchanged() {
            if (player.gameMode.getGameModeForPlayer() == mode) return true;
            // A later switch back must not make this packet's evidence publishable.
            valid = false;
            return false;
        }
    }

    public static final class Interaction {
        private final Packet packet;
        private final AuditBlockLocations.Frame frame;
        private final String label;
        private final long id;
        private final long when = System.currentTimeMillis();
        private boolean valid = true;
        private Move move;
        private CreativePutSnapshot creativePut;

        private Interaction(Packet packet, AuditBlockLocations.Frame frame, String label, long id) {
            this.packet = packet;
            this.frame = frame;
            this.label = label;
            this.id = id;
        }
    }

    private record TrayContents(Object type, int count) {}

    private record CreativePutSnapshot(ItemStack held, int heldCount, ItemStack heldCopy, BlockEntity entity,
                                       TrayContents contents, long commandEntries) {}

    private record PendingCreativePut(Interaction interaction, Move move, AuditLocation location) {}

    private record Move(TransactionDirection direction, ItemStack stack) {}
}
