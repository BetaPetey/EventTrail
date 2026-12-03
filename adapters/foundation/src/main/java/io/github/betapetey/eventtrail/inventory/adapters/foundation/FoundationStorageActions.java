package io.github.betapetey.eventtrail.inventory.adapters.foundation;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Records the item moves made by the admitted Foundation and Vinery storage clicks. */
public final class FoundationStorageActions {
    private static final ThreadLocal<Action> ACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final Set<String> FOUNDATION_BLOCKS = Set.of(
            "net.satisfy.vinery.core.block.BottleStorageBlock",
            "net.satisfy.vinery.core.block.BigBottleStorageBlock",
            "net.satisfy.vinery.core.block.WineBoxBlock",
            "net.satisfy.foundation.storage.WallShelfBlock");

    private FoundationStorageActions() {}

    public enum Source {
        FOUNDATION(AdapterKey.FOUNDATION_STORAGE, "foundation-storage-1.0.7", "foundation"),
        VINERY_BOTTLE(AdapterKey.VINERY, "vinery-wine-bottle-1.5.6", "vinery");

        private final AdapterKey key;
        private final String provider;
        private final String tag;

        Source(AdapterKey key, String provider, String tag) {
            this.key = key;
            this.provider = provider;
            this.tag = tag;
        }

        public AdapterKey key() { return key; }
        public String provider() { return provider; }
        public String tag() { return tag; }
    }

    public static ItemInteractionResult use(Source source, ItemStack held, BlockState state, Level level,
                                            BlockPos pos, Player player, InteractionHand hand,
                                            Supplier<ItemInteractionResult> call) {
        Action action = null;
        try {
            action = open(source, held, state, level, pos, player, hand);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed(source, "adapter:FoundationStorageActions.open", failure);
        }
        if (action == null) return call.get();

        ACTION.set(action);
        try {
            return call.get();
        } finally {
            close(action);
        }
    }

    private static Action open(Source source, ItemStack held, BlockState state, Level level, BlockPos pos,
                               Player player, InteractionHand hand) {
        Action previous = ACTION.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        if (source == null || state == null || pos == null || hand == null
                || !(player instanceof ServerPlayer serverPlayer) || !eligible(serverPlayer)
                || !(level instanceof ServerLevel serverLevel) || serverPlayer.serverLevel() != serverLevel
                || !serverLevel.hasChunkAt(pos) || !serverPlayer.canInteractWithBlock(pos, 1.0)
                || serverLevel.getBlockState(pos).getBlock() != state.getBlock()
                || (source == Source.FOUNDATION
                    && !FOUNDATION_BLOCKS.contains(state.getBlock().getClass().getName()))) return null;

        BlockEntity blockEntity = serverLevel.getBlockEntity(pos);
        if (blockEntity == null || blockEntity.isRemoved() || !EventTrailManager.getInstance().admitCapture()) {
            return null;
        }
        long id = NEXT_ID.incrementAndGet();
        if (id <= 0) return null;

        BlockPos position = pos.immutable();
        String dimension = serverLevel.dimension().location().toString();
        String label = state.getBlock().getName().getString();
        if (label.isBlank()) label = source.key().displayName();
        ContainerTarget target = ContainerTarget.block(dimension, position, label, BackingContextKind.WORLD_BLOCK,
                dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ() + "|" + source.tag());
        var binding = PhysicalContainerLocationBinding.capture(serverLevel, target, List.of(blockEntity), () -> true)
                .orElse(null);
        if (binding == null) return null;
        return new Action(source, serverPlayer, serverLevel, position, hand, held, blockEntity, id, binding);
    }

    private static void close(Action action) {
        action.valid = false;
        if (ACTION.get() == action) ACTION.remove();
    }

    public static ItemStack deposit(ItemStack receiver, int count, Supplier<ItemStack> call) {
        Action action = ACTION.get();
        if (action == null) return call.get();
        if (!action.valid || action.recorded || action.pending != null
                || receiver == null || receiver != action.held || receiver != action.player.getItemInHand(action.hand)
                || count != 1 || receiver.isEmpty()) {
            action.valid = false;
            return call.get();
        }

        ItemStack split = call.get();
        if (split == null || split.isEmpty() || split.getCount() != 1) {
            action.valid = false;
        } else if (action.valid) {
            try {
                // Capture the item before the mod stores it or applies wine-aging components.
                record(action, TransactionDirection.DEPOSIT, split.copy());
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                action.valid = false;
                actionNotRecorded(action.source, failure);
            }
        }
        return split;
    }

    public static boolean give(Inventory receiver, ItemStack stack, BooleanSupplier call) {
        Action action = ACTION.get();
        if (action == null) return call.getAsBoolean();
        if (!action.valid || action.recorded || action.pending != null
                || receiver != action.player.getInventory() || stack == null || stack.isEmpty()) {
            action.valid = false;
            return call.getAsBoolean();
        }

        ItemStack given;
        try {
            given = stack.copy();
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            actionNotRecorded(action.source, failure);
            return call.getAsBoolean();
        }
        boolean added = call.getAsBoolean();
        if (!action.valid) return added;
        if (!added) {
            action.pending = given;
        } else if (stack.isEmpty()) {
            record(action, TransactionDirection.WITHDRAWAL, given);
        } else {
            action.valid = false;
        }
        return added;
    }

    public static ItemEntity drop(Player receiver, ItemStack stack, boolean flag, Supplier<ItemEntity> call) {
        Action action = ACTION.get();
        if (action == null) return call.get();
        ItemStack pending = action.pending;
        if (!action.valid || pending == null || action.recorded || receiver != action.player
                || stack == null || stack.isEmpty() || !ItemStack.isSameItemSameComponents(stack, pending)
                || stack.getCount() != pending.getCount() || flag) {
            action.valid = false;
            return call.get();
        }

        ItemEntity result = call.get();
        if (result != null && result.level() == action.level && result.isAddedToLevel() && !result.isRemoved()
                && action.level.getEntity(result.getUUID()) == result) {
            record(action, TransactionDirection.WITHDRAWAL, pending);
        } else {
            action.valid = false;
        }
        return result;
    }

    private static void record(Action action, TransactionDirection direction, ItemStack item) {
        try {
            if (!action.valid || action.recorded || !enabled(action.player)) return;
            if (action.mode != action.player.gameMode.getGameModeForPlayer()) {
                action.valid = false;
                return;
            }
            if (action.player.serverLevel() != action.level
                    || action.level.getBlockEntity(action.pos) != action.blockEntity || action.blockEntity.isRemoved()
                    || !ContainerTransactionRecordingPolicy.enabled(direction)) return;
            var target = action.binding.currentTarget();
            if (target.isEmpty()) return;

            // Publish while the block and the player's use scope are still present. The last bottle can break next.
            action.recorded = true;
            EventTrailManager manager = EventTrailManager.getInstance();
            ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                var evidence = new InventoryTransactionEvidence(action.when, action.player.getUUID(),
                        action.player.getGameProfile().getName(), false, action.id, 1L, direction,
                        InventoryItemIdentity.of(item), item.getCount(), target.orElseThrow(),
                        action.source.provider(), EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            actionNotRecorded(action.source, failure);
        }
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

    private static void actionNotRecorded(Source source, Throwable failure) {
        failed(source, "adapter:FoundationStorageActions.record", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a storage action for ({}). No row was written. "
                            + "Suppressed {} such failure(s) since the last warning.",
                    source.key().displayName() + ": " + EventTrailDiagnostics.safeFailureSummary(failure),
                    emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must never affect the mod's interaction.
        }
    }

    private static void failed(Source source, String site, Throwable failure) {
        try {
            AdapterFailSafe.report(source == null ? null : source.key(), site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // The guard also protects calls if the fail-safe cannot initialize.
        }
    }

    private static final class Action {
        private final Source source;
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final ItemStack held;
        private final BlockEntity blockEntity;
        private final GameType mode;
        private final long id;
        private final long when = System.currentTimeMillis();
        private final PhysicalContainerLocationBinding binding;
        private boolean valid = true;
        private boolean recorded;
        private ItemStack pending;

        private Action(Source source, ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand,
                       ItemStack held, BlockEntity blockEntity, long id, PhysicalContainerLocationBinding binding) {
            this.source = source;
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.hand = hand;
            this.held = held;
            this.blockEntity = blockEntity;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.id = id;
            this.binding = binding;
        }
    }
}
