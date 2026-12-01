package io.github.betapetey.eventtrail.inventory.adapters.translocators;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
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
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Item transfers performed by one Translocators crafting grid button click. */
public final class TranslocatorsGridActions {
    private static final ThreadLocal<Action> ACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final String PROVIDER = "translocators-crafting-grid-2.8.0.89";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final int GRID_SLOTS = 9;

    private TranslocatorsGridActions() {}

    public static void activate(BlockEntity grid, ItemStack[] items, int slot, Player player, Runnable call) {
        Action action = null;
        try {
            action = open(grid, items, slot, player);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:TranslocatorsGridActions.open", failure);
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

    private static Action open(BlockEntity grid, ItemStack[] items, int slot, Player player) {
        Action previous = ACTION.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        if (CommandPresence.inCommand() || !(player instanceof ServerPlayer serverPlayer) || !eligible(serverPlayer)
                || grid == null || items == null || items.length != GRID_SLOTS || slot < 0 || slot >= GRID_SLOTS || items[slot] == null
                || grid.isRemoved() || !(grid.getLevel() instanceof ServerLevel level)
                || serverPlayer.serverLevel() != level) return null;

        BlockPos pos = grid.getBlockPos().immutable();
        if (!level.hasChunkAt(pos) || !serverPlayer.canInteractWithBlock(pos, 1.0)
                || level.getBlockEntity(pos) != grid || !EventTrailManager.getInstance().admitCapture()) return null;
        long id = NEXT_ID.incrementAndGet();
        if (id <= 0) return null;

        // This build allocates a separate array in each grid constructor and loads saved items into that array.
        String dimension = level.dimension().location().toString();
        String label = level.getBlockState(pos).getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.TRANSLOCATORS.displayName();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|translocators-grid";
        ContainerTarget target = ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
        PhysicalContainerLocationBinding binding =
                PhysicalContainerLocationBinding.capture(level, target, List.of(grid), () -> true).orElse(null);
        if (binding == null) return null;

        return new Action(serverPlayer, level, pos, grid, items, slot, id, binding);
    }

    public static ItemStack removeOne(Inventory receiver, int slot, int count, Supplier<ItemStack> call) {
        Action action = ACTION.get();
        if (action == null) return call.get();

        try {
            ItemStack placed = action.items[action.slot];
            if (!action.valid || !action.rows.isEmpty() || receiver != action.player.getInventory()
                    || slot != receiver.selected || count != 1 || placed == null || placed == action.before || placed.isEmpty()) {
                action.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            failed("adapter:TranslocatorsGridActions.removeOne", failure);
        }

        ItemStack removed = call.get();
        if (action.valid) {
            try {
                if (action.rows.isEmpty() && removed != null && !removed.isEmpty() && removed.getCount() == 1
                        && ItemStack.isSameItemSameComponents(removed, action.items[action.slot])) {
                    action.rows.add(new PendingRow(TransactionDirection.DEPOSIT, removed.copy()));
                } else {
                    action.valid = false;
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                action.valid = false;
                failed("adapter:TranslocatorsGridActions.removeOne", failure);
            }
        }
        return removed;
    }

    public static void giveOrDrop(ItemStack stack, Player player, Runnable call) {
        Action action = ACTION.get();
        if (action == null) {
            call.run();
            return;
        }

        ItemStack held = null;
        try {
            if (!action.valid || player != action.player || stack == null || stack.isEmpty()
                    || stack != action.before || action.giving != null
                    || (!action.rows.isEmpty() && action.rows.getLast().direction() == TransactionDirection.WITHDRAWAL)) {
                action.valid = false;
            } else {
                held = stack.copy();
                action.giving = held;
                action.addResult = null;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            failed("adapter:TranslocatorsGridActions.giveOrDrop", failure);
        }

        if (held == null) {
            call.run();
            return;
        }
        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            action.giving = null;
            if (!completed) action.valid = false;
        }
        if (action.valid) {
            try {
                if (action.addResult == null || (action.addResult && !stack.isEmpty())) {
                    action.valid = false;
                } else {
                    // A false add result takes the mod's spill branch. Its normal return completes the take.
                    action.rows.add(new PendingRow(TransactionDirection.WITHDRAWAL, held));
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                action.valid = false;
                failed("adapter:TranslocatorsGridActions.giveOrDrop", failure);
            }
        }
    }

    public static boolean give(Inventory receiver, ItemStack stack, BooleanSupplier call) {
        Action action = ACTION.get();
        if (action == null) return call.getAsBoolean();

        try {
            if (!action.valid || action.giving == null || action.addResult != null
                    || receiver != action.player.getInventory() || stack != action.before) {
                action.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            failed("adapter:TranslocatorsGridActions.give", failure);
        }

        boolean added = call.getAsBoolean();
        if (action.valid) {
            try {
                if (action.addResult != null || (added && !stack.isEmpty())
                        || (!added && !ItemStack.matches(stack, action.giving))) {
                    action.valid = false;
                } else {
                    action.addResult = Boolean.valueOf(added);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                action.valid = false;
                failed("adapter:TranslocatorsGridActions.give", failure);
            }
        }
        return added;
    }

    private static void finish(Action action, boolean completed) {
        try {
            if (ACTION.get() != action || !completed || !action.valid || action.rows.isEmpty()
                    || CommandPresence.inCommand() || !enabled(action.player) || action.player.serverLevel() != action.level
                    || !action.level.hasChunkAt(action.pos) || action.grid.isRemoved()
                    || action.level.getBlockEntity(action.pos) != action.grid || !matchesGrid(action)) return;

            ContainerTarget target = action.binding.currentTarget().orElse(null);
            if (target == null || action.player.gameMode.getGameModeForPlayer() != action.openingMode) return;

            EventTrailManager manager = EventTrailManager.getInstance();
            ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                for (PendingRow row : action.rows) {
                    if (!ContainerTransactionRecordingPolicy.enabled(row.direction())) continue;
                    var evidence = new InventoryTransactionEvidence(action.when, action.player.getUUID(),
                            action.player.getGameProfile().getName(), false, action.id, 1L, row.direction(),
                            InventoryItemIdentity.of(row.item()), row.item().getCount(), target, PROVIDER,
                            EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            });
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            action.valid = false;
            if (ACTION.get() == action) ACTION.remove();
        }
    }

    private static boolean matchesGrid(Action action) {
        PendingRow first = action.rows.getFirst();
        boolean hasDeposit = first.direction() == TransactionDirection.DEPOSIT;
        if (action.rows.size() == 2) {
            PendingRow last = action.rows.getLast();
            if (!hasDeposit || last.direction() != TransactionDirection.WITHDRAWAL
                    || (last.item().getCount() == 1 && ItemStack.isSameItemSameComponents(last.item(), first.item()))) {
                return false;
            }
        } else if (action.rows.size() != 1 || (hasDeposit && action.occupiedAtOpen)) {
            return false;
        }

        ItemStack current = action.items[action.slot];
        return hasDeposit
                ? !current.isEmpty() && current.getCount() == 1 && ItemStack.isSameItemSameComponents(current, first.item())
                : current.isEmpty();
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
        failed("adapter:TranslocatorsGridActions.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Translocators crafting grid action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics may not interrupt the click.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.TRANSLOCATORS, site, failure);
    }

    private record PendingRow(TransactionDirection direction, ItemStack item) {}

    private static final class Action {
        private final ServerPlayer player;
        private final GameType openingMode;
        private final ServerLevel level;
        private final BlockPos pos;
        private final BlockEntity grid;
        private final ItemStack[] items;
        private final int slot;
        private final ItemStack before;
        private final boolean occupiedAtOpen;
        private final long id;
        private final long when;
        private final PhysicalContainerLocationBinding binding;
        private final List<PendingRow> rows = new ArrayList<>(2);
        private boolean valid = true;
        private ItemStack giving;
        private Boolean addResult;

        private Action(ServerPlayer player, ServerLevel level, BlockPos pos, BlockEntity grid, ItemStack[] items,
                       int slot, long id, PhysicalContainerLocationBinding binding) {
            this.player = player;
            this.openingMode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
            this.grid = grid;
            this.items = items;
            this.slot = slot;
            this.before = items[slot];
            this.occupiedAtOpen = !before.isEmpty();
            this.id = id;
            this.when = System.currentTimeMillis();
            this.binding = binding;
        }
    }
}
