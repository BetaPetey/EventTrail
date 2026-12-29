package io.github.betapetey.eventtrail.inventory.adapters.snowyspirit;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.PlacedBlockListener;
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
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.apache.logging.log4j.LogManager;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Records a wreath placed by a player's successful Snowy Spirit door interaction. */
public final class SnowySpiritWreathActions {
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "snowyspirit-wreath-3.1.17";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private SnowySpiritWreathActions() {}

    public static Interaction beginInteraction(Player player, Level level, ItemStack stack, BlockPos pos) {
        try {
            Interaction previous = INTERACTION.get();
            if (previous != null) {
                previous.valid = false;
                return null;
            }
            if (!(player instanceof ServerPlayer actor) || !eligible(actor)
                    || !(level instanceof ServerLevel serverLevel) || actor.serverLevel() != serverLevel
                    || stack == null || stack.isEmpty() || pos == null) return null;

            GameType mode = actor.gameMode.getGameModeForPlayer();
            if (mode == null) return null;
            InteractionHand hand = null;
            if (mode == GameType.CREATIVE) {
                boolean main = stack == actor.getItemInHand(InteractionHand.MAIN_HAND);
                boolean off = stack == actor.getItemInHand(InteractionHand.OFF_HAND);
                if (main == off) return null;
                hand = main ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
            }

            BlockPos door = pos.immutable();
            // The mod hangs the wreath on the door's upper half, also when the lower one is clicked.
            boolean lower = serverLevel.getBlockState(door).getOptionalValue(DoorBlock.HALF).orElse(null)
                    == DoubleBlockHalf.LOWER;
            var frame = AuditBlockLocations.capture(serverLevel, lower ? door.above() : door);
            if (frame.isEmpty() || !frame.get().isCurrent()
                    || !RecordingGate.get().admitCapture()) return null;

            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;
            Interaction interaction = new Interaction(actor, serverLevel, door, stack.copyWithCount(1),
                    stack.getCount(), stack, frame.get(), System.currentTimeMillis(), id, mode, hand,
                    hand == null ? null : stack.copy());
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:SnowySpiritWreathActions.beginInteraction", failure);
            return null;
        }
    }

    public static boolean placed(BlockPos pos, Level level, BooleanSupplier call) {
        Interaction interaction = INTERACTION.get();
        boolean returned = false;
        boolean result;
        try {
            result = call.getAsBoolean();
            returned = true;
        } finally {
            if (!returned && interaction != null) interaction.valid = false;
        }
        if (result && interaction != null && interaction.valid
                && interaction.level == level && interaction.pos.equals(pos)) {
            if (interaction.placed) interaction.valid = false;
            else interaction.placed = true;
        }
        return result;
    }

    public static void finishInteraction(Interaction interaction, boolean consumed) {
        if (interaction == null) return;
        try {
            if (INTERACTION.get() != interaction || !consumed || !interaction.placed || !interaction.valid
                    || interaction.player.gameMode.getGameModeForPlayer() != interaction.mode
                    || !interaction.handProvesPlacement()
                    || !enabled(interaction.player) || interaction.player.serverLevel() != interaction.level
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)) return;

            var currentLocation = interaction.frame.currentLocation();
            if (currentLocation.isEmpty() || !interaction.valid
                    || interaction.player.gameMode.getGameModeForPlayer() != interaction.mode) return;
            var location = currentLocation.get();
            BlockPos position = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, position, doorLabel(interaction),
                    BackingContextKind.WORLD_BLOCK,
                    dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ() + "|snowyspirit");

            RecordingGate manager = RecordingGate.get();
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                var evidence = new InventoryTransactionEvidence(interaction.when, interaction.player.getUUID(),
                        interaction.player.getGameProfile().getName(), false, interaction.id, 1L,
                        TransactionDirection.DEPOSIT, InventoryItemIdentity.of(interaction.held),
                        interaction.held.getCount(), target, PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                        InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
            if (!stored) actionNotRecorded(new IllegalStateException("Snowy Spirit wreath deposit was not admitted"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            interaction.valid = false;
            if (INTERACTION.get() == interaction) INTERACTION.remove();
        }
    }

    private static String doorLabel(Interaction interaction) {
        var state = interaction.level.getBlockState(interaction.pos);
        if (state.isAir()) return AdapterKey.SNOWY_SPIRIT.displayName();
        String name = state.getBlock().getName().getString();
        return name.isBlank() ? AdapterKey.SNOWY_SPIRIT.displayName() : name;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && RecordingGate.get().admitCapture();
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !PlacedBlockListener.isMachine(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:SnowySpiritWreathActions.finishInteraction", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Snowy Spirit wreath deposit ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must not affect the mod's interaction.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.SNOWY_SPIRIT, site, failure);
    }

    public static final class Interaction {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final ItemStack held;
        private final int countBefore;
        private final ItemStack stack;
        private final AuditBlockLocations.Frame frame;
        private final long when;
        private final long id;
        private final GameType mode;
        private final InteractionHand hand;
        private final ItemStack handBefore;
        private boolean placed;
        private boolean valid = true;

        private Interaction(ServerPlayer player, ServerLevel level, BlockPos pos, ItemStack held, int countBefore,
                            ItemStack stack, AuditBlockLocations.Frame frame, long when, long id, GameType mode,
                            InteractionHand hand, ItemStack handBefore) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.held = held;
            this.countBefore = countBefore;
            this.stack = stack;
            this.frame = frame;
            this.when = when;
            this.id = id;
            this.mode = mode;
            this.hand = hand;
            this.handBefore = handBefore;
        }

        private boolean handProvesPlacement() {
            if (mode != GameType.CREATIVE) return stack.getCount() == countBefore - 1;
            return ItemStack.matches(handBefore, player.getItemInHand(hand));
        }
    }
}
