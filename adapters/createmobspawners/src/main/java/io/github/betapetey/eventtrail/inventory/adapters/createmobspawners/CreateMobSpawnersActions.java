package io.github.betapetey.eventtrail.inventory.adapters.createmobspawners;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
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
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Records the exact Soul Catcher move made by an admitted mechanical spawner interaction. */
public final class CreateMobSpawnersActions {
    /** The classes whose block positions this adapter records itself; GF-DIRECTSTORE, when it lands, refuses these positions. */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(
            "dev.kvnmtz.createmobspawners.common.block.MechanicalSpawnerBlock",
            "dev.kvnmtz.createmobspawners.common.block.entity.MechanicalSpawnerBlockEntity");

    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "create_mob_spawners-mechanical-spawner-1.1.0";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private CreateMobSpawnersActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null || !player.serverLevel().hasChunkAt(pos)
                    || !player.canInteractWithBlock(pos, 1.0)) return null;
            Packet packet = new Packet(player, pos.immutable());
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CreateMobSpawnersActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        // A packet exit closes its scope on both normal and exceptional returns.
        packet.valid = false;
        Interaction open = INTERACTION.get();
        if (open != null && open.packet == packet) {
            open.valid = false;
            INTERACTION.remove();
        }
        if (PACKET.get() == packet) PACKET.remove();
    }

    public static Interaction beginInteraction(Level level, BlockPos pos, Player player) {
        try {
            Interaction previous = INTERACTION.get();
            if (previous != null) {
                previous.valid = false;
                return null;
            }
            Packet packet = PACKET.get();
            if (packet == null || !packet.valid || !(level instanceof ServerLevel serverLevel)
                    || player != packet.player || serverLevel != packet.player.serverLevel()
                    || !packet.pos.equals(pos) || !eligible(packet.player) || packet.interactions >= 2
                    || packet.mode != packet.player.gameMode.getGameModeForPlayer()) return null;

            AuditBlockLocations.Frame frame = AuditBlockLocations.capture(level, pos).orElse(null);
            if (frame == null || !frame.isCurrent() || !EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;

            var state = level.getBlockState(pos);
            String label = state.isAir() ? "" : state.getBlock().getName().getString();
            if (label.isBlank()) label = AdapterKey.CREATE_MOB_SPAWNERS.displayName();
            Interaction interaction = new Interaction(packet, serverLevel, pos.immutable(), frame,
                    System.currentTimeMillis(), id, label);
            packet.interactions++;
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CreateMobSpawnersActions.beginInteraction", failure);
            return null;
        }
    }

    public static void deposit(ItemStack stack, int amount, Runnable call) {
        Interaction interaction = activeInteraction();
        if (interaction == null || alreadyMoved(interaction) || amount != 1 || stack == null || stack.isEmpty()) {
            call.run();
            return;
        }

        ItemStack copy;
        int countBefore;
        try {
            copy = stack.copyWithCount(1);
            countBefore = stack.getCount();
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.valid = false;
            failed("adapter:CreateMobSpawnersActions.deposit", failure);
            copy = null;
            countBefore = 0;
        }
        if (copy == null) {
            call.run();
            return;
        }

        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            if (!completed) interaction.valid = false;
        }
        if (activeInteraction() != interaction || alreadyMoved(interaction)) return;
        if (stack.getCount() == countBefore - 1) {
            interaction.move = new Move(TransactionDirection.DEPOSIT, copy);
        } else {
            interaction.valid = false;
        }
    }

    public static void eject(BlockPos entityPos, Level entityLevel, ServerPlayer who, Runnable call) {
        Interaction interaction = activeInteraction();
        if (interaction == null) {
            call.run();
            return;
        }

        // A nested eject must not borrow the enclosing eject's permission to record its drop.
        boolean wasEjecting = interaction.ejecting;
        interaction.ejecting = !wasEjecting && who == interaction.packet.player
                && entityLevel == interaction.level && interaction.pos.equals(entityPos);
        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            interaction.ejecting = wasEjecting;
            if (!completed) interaction.valid = false;
        }
    }

    @SuppressWarnings("rawtypes") // The wrapped method's erased return type is Set.
    public static Set withdraw(ItemStack stack, Supplier<Set> call) {
        Interaction interaction = activeInteraction();
        if (interaction == null || !interaction.ejecting || alreadyMoved(interaction)
                || stack == null || stack.isEmpty()) return call.get();

        ItemStack copy;
        try {
            // The mod splits the argument while spawning the drop.
            copy = stack.copy();
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.valid = false;
            failed("adapter:CreateMobSpawnersActions.withdraw", failure);
            copy = null;
        }
        if (copy == null) return call.get();

        Set result;
        boolean completed = false;
        try {
            result = call.get();
            completed = true;
        } finally {
            if (!completed) interaction.valid = false;
        }
        if (activeInteraction() == interaction && !alreadyMoved(interaction)) {
            interaction.move = new Move(TransactionDirection.WITHDRAWAL, copy);
        }
        return result;
    }

    public static void finishInteraction(Interaction interaction, boolean consumed) {
        if (interaction == null) return;
        try {
            if (!consumed || activeInteraction() != interaction || interaction.move == null) return;
            ServerPlayer player = interaction.packet.player;
            Move move = interaction.move;
            if (!enabled(player) || player.serverLevel() != interaction.level
                    || interaction.packet.mode != player.gameMode.getGameModeForPlayer()
                    || !ContainerTransactionRecordingPolicy.enabled(move.direction())) return;
            var location = interaction.frame.currentLocation().orElse(null);
            if (location == null) return;

            BlockPos position = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, position, interaction.label,
                    BackingContextKind.WORLD_BLOCK, dimension + "|" + position.getX() + "," + position.getY()
                            + "," + position.getZ() + "|create_mob_spawners");
            EventTrailManager manager = EventTrailManager.getInstance();
            boolean recorded = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                ItemStack stack = move.stack();
                var evidence = new InventoryTransactionEvidence(interaction.when, player.getUUID(),
                        player.getGameProfile().getName(), false, interaction.id, 1L, move.direction(),
                        InventoryItemIdentity.of(stack), stack.getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
            if (!recorded) actionNotRecorded(new IllegalStateException("Spawner action batch was refused"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            interaction.valid = false;
            if (INTERACTION.get() == interaction) INTERACTION.remove();
        }
    }

    private static Interaction activeInteraction() {
        Interaction interaction = INTERACTION.get();
        return interaction != null && interaction.valid && interaction.packet.valid && PACKET.get() == interaction.packet
                ? interaction : null;
    }

    private static boolean alreadyMoved(Interaction interaction) {
        if (interaction.move == null) return false;
        interaction.valid = false;
        return true;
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
        try {
            AdapterFailSafe.report(AdapterKey.CREATE_MOB_SPAWNERS, site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Reporting must not interfere with the spawner's interaction.
        }
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:CreateMobSpawnersActions.finishInteraction", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create: Mob Spawners action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Warning failures must not affect the mod.
        }
    }

    private record Move(TransactionDirection direction, ItemStack stack) {}

    public static final class Packet {
        private final ServerPlayer player;
        private final BlockPos pos;
        private final GameType mode;
        private boolean valid = true;
        private int interactions;

        private Packet(ServerPlayer player, BlockPos pos) {
            this.player = player;
            this.pos = pos;
            this.mode = player.gameMode.getGameModeForPlayer();
        }
    }

    public static final class Interaction {
        private final Packet packet;
        private final ServerLevel level;
        private final BlockPos pos;
        private final AuditBlockLocations.Frame frame;
        private final long when;
        private final long id;
        private final String label;
        private boolean valid = true;
        private boolean ejecting;
        private Move move;

        private Interaction(Packet packet, ServerLevel level, BlockPos pos, AuditBlockLocations.Frame frame,
                            long when, long id, String label) {
            this.packet = packet;
            this.level = level;
            this.pos = pos;
            this.frame = frame;
            this.when = when;
            this.id = id;
            this.label = label;
        }
    }
}
