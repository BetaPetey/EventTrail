package io.github.betapetey.eventtrail.inventory.adapters.mantle;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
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
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.apache.logging.log4j.LogManager;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Records a proved withdrawal from Mantle's lectern take-book packet. */
public final class MantleLecternActions {
    private static final ThreadLocal<Action> ACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final String PROVIDER = "mantle-lectern-book-1.12.35";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private MantleLecternActions() {}

    public static void take(IPayloadContext context, BlockPos pos, Runnable call) {
        if (context == null || context.flow() != PacketFlow.SERVERBOUND
                || !(context.player() instanceof ServerPlayer player)) {
            call.run();
            return;
        }
        takeAs(player, pos, call);
    }

    public static void takeAs(ServerPlayer player, BlockPos pos, Runnable call) {
        Action action = null;
        try {
            action = open(player, pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:MantleLecternActions.open", failure);
        }
        if (action == null) {
            call.run();
            return;
        }

        ACTION.set(action);
        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            finish(action, completed);
        }
    }

    private static Action open(ServerPlayer player, BlockPos pos) {
        Action previous = ACTION.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        if (!eligible(player) || pos == null) return null;
        ServerLevel level = player.serverLevel();
        if (player.level() != level || !level.hasChunkAt(pos)) return null;
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof LecternBlock) || !state.getValue(LecternBlock.HAS_BOOK)
                || !(level.getBlockEntity(pos) instanceof LecternBlockEntity lectern)) return null;
        ItemStack book = lectern.getBook();
        if (book.isEmpty() || book.getCount() < 1 || book.getCount() > 64
                || !EventTrailManager.getInstance().admitCapture()) return null;

        long id = NEXT_ID.incrementAndGet();
        if (id <= 0) return null;
        BlockPos location = pos.immutable();
        String dimension = level.dimension().location().toString();
        String label = state.getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.MANTLE.displayName();
        ContainerTarget target = ContainerTarget.block(dimension, location, label, BackingContextKind.WORLD_BLOCK,
                dimension + "|" + location.getX() + "," + location.getY() + "," + location.getZ() + "|mantle");
        PhysicalContainerLocationBinding binding =
                PhysicalContainerLocationBinding.capture(level, target, List.of(lectern), () -> true).orElse(null);
        return binding == null ? null : new Action(player, level, location, lectern, book.copy(), id, binding);
    }

    public static boolean give(Player player, ItemStack stack, BooleanSupplier call) {
        Action action = ACTION.get();
        if (action == null) return call.getAsBoolean();
        if (!action.valid || player != action.player || action.pending != null || action.handed != null
                || !matches(stack, action.before)) {
            action.valid = false;
            return call.getAsBoolean();
        }

        ItemStack held = stack.copy();
        boolean added = call.getAsBoolean();
        if (!added) {
            action.pending = held;
        } else if (stack.isEmpty()) {
            action.handed = held;
        } else {
            action.valid = false;
        }
        return added;
    }

    public static ItemEntity drop(Player player, ItemStack stack, boolean flag1, boolean flag2,
                                  Supplier<ItemEntity> call) {
        Action action = ACTION.get();
        if (action == null) return call.get();
        if (!action.valid || action.pending == null || action.handed != null
                || player != action.player || !matches(stack, action.pending)) {
            action.valid = false;
            return call.get();
        }

        ItemEntity entity = dropWithWindow(action.player, stack, call);
        if (entity != null && !entity.isRemoved() && action.level.getEntity(entity.getUUID()) == entity) {
            action.handed = action.pending;
        } else {
            action.valid = false;
        }
        return entity;
    }

    private static ItemEntity dropWithWindow(ServerPlayer player, ItemStack stack, Supplier<ItemEntity> call) {
        NeoForgeItemDropAuditBridge.Boundary window = null;
        try {
            window = NeoForgeItemDropAuditBridge.beginForcedCloseDrop(player);
        } catch (RuntimeException | LinkageError failure) {
            failed("adapter:MantleLecternActions.dropWindow", failure);
        }
        if (window == null) return call.get();

        boolean completedNormally = false;
        try {
            try {
                NeoForgeItemDropAuditBridge.observeTossCandidate(player, stack);
            } catch (RuntimeException | LinkageError failure) {
                failed("adapter:MantleLecternActions.dropWindow", failure);
            }
            ItemEntity entity = call.get();
            try {
                NeoForgeItemDropAuditBridge.observeTossResult(player, entity);
            } catch (RuntimeException | LinkageError failure) {
                failed("adapter:MantleLecternActions.dropWindow", failure);
            }
            completedNormally = true;
            return entity;
        } finally {
            try {
                if (completedNormally) {
                    NeoForgeItemDropAuditBridge.finish(window);
                } else {
                    NeoForgeItemDropAuditBridge.abort(window);
                }
            } catch (RuntimeException | LinkageError failure) {
                failed("adapter:MantleLecternActions.dropWindow", failure);
            }
        }
    }

    private static boolean matches(ItemStack actual, ItemStack expected) {
        return actual != null && !actual.isEmpty() && actual.getCount() == expected.getCount()
                && ItemStack.isSameItemSameComponents(actual, expected);
    }

    private static void finish(Action action, boolean completed) {
        try {
            if (ACTION.get() != action || !completed || !action.valid || action.handed == null
                    || !enabled(action.player) || action.player.serverLevel() != action.level
                    || action.player.gameMode.getGameModeForPlayer() != action.openingMode
                    || action.level.getBlockEntity(action.pos) != action.lectern
                    || action.lectern.isRemoved() || !action.lectern.getBook().isEmpty()) return;
            BlockState state = action.level.getBlockState(action.pos);
            if (!(state.getBlock() instanceof LecternBlock) || state.getValue(LecternBlock.HAS_BOOK)
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)) return;
            ContainerTarget target = action.binding.currentTarget().orElse(null);
            if (target == null) return;

            EventTrailManager manager = EventTrailManager.getInstance();
            ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                var evidence = new InventoryTransactionEvidence(action.when, action.player.getUUID(),
                        action.player.getGameProfile().getName(), false, action.id, 1L, TransactionDirection.WITHDRAWAL,
                        InventoryItemIdentity.of(action.handed), action.handed.getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            action.valid = false;
            if (ACTION.get() == action) ACTION.remove();
        }
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator() && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.MANTLE, site, failure);
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:MantleLecternActions.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Mantle lectern take ({}); no withdrawal row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning cannot change the packet outcome.
        }
    }

    private static final class Action {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos pos;
        final LecternBlockEntity lectern;
        final ItemStack before;
        final long id;
        final long when = System.currentTimeMillis();
        final GameType openingMode;
        final PhysicalContainerLocationBinding binding;
        boolean valid = true;
        ItemStack pending;
        ItemStack handed;

        Action(ServerPlayer player, ServerLevel level, BlockPos pos, LecternBlockEntity lectern, ItemStack before,
               long id, PhysicalContainerLocationBinding binding) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.lectern = lectern;
            this.before = before;
            this.id = id;
            this.openingMode = player.gameMode.getGameModeForPlayer();
            this.binding = binding;
        }
    }
}
