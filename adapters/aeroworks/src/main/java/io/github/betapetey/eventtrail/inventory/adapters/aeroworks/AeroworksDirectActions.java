package io.github.betapetey.eventtrail.inventory.adapters.aeroworks;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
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
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Records a player's console deposit, its head spills, or the item returned by a wrench click.
 * Claims the console position only after storage accepts a non-empty batch for the click.
 */
public final class AeroworksDirectActions {
    private static final String PROVIDER = "aeroworks-direct-1.5.0";
    private static final String CONSOLE_ENTITY =
            "com.mred231.aeroworks.content.controls.console.ConsoleBlockEntity";
    private static final int MAX_SPILLS = 16;
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final ThreadLocal<Action> ACTION = new ThreadLocal<>();

    private AeroworksDirectActions() {}

    public static boolean mount(BlockEntity self, ItemStack stack, Supplier<Boolean> call) {
        return deposit(self, stack, call, "mount");
    }

    public static boolean attachHead(BlockEntity self, ItemStack stack, Supplier<Boolean> call) {
        return deposit(self, stack, call, "attachHead");
    }

    private static boolean deposit(BlockEntity self, ItemStack stack, Supplier<Boolean> call, String site) {
        Action action = null;
        try {
            action = beginDeposit(self, stack, site);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:AeroworksDirectActions.open", failure);
        }
        if (action == null) return Boolean.TRUE.equals(call.get());

        boolean completed = false;
        boolean mounted = false;
        try {
            mounted = Boolean.TRUE.equals(call.get());
            completed = true;
            return mounted;
        } finally {
            finish(action, completed && mounted);
        }
    }

    private static Action beginDeposit(BlockEntity self, ItemStack stack, String site) {
        if (nested() || !(self.getLevel() instanceof ServerLevel level) || !console(self)) return null;
        BlockPos pos = self.getBlockPos().immutable();
        if (stack == null || stack.isEmpty()) return null;
        ServerPlayer player = PlayerActionScopes.useOnPlayerAt(level, pos);
        if (!enabled(player)) return null;

        ItemStack deposit = stack.copyWithCount(1);
        if (deposit.isEmpty() || deposit.getCount() != 1) {
            throw new IllegalStateException(site + " did not produce a one-item deposit copy");
        }
        return open(player, level, pos, self, deposit);
    }

    public static void spilled(Level level, BlockPos pos, ItemStack stack, Runnable call) {
        Action action = ACTION.get();
        if (action != null) {
            try {
                if (action.valid && action.deposit != null && level == action.level
                        && action.pos.above().equals(pos) && stack != null && !stack.isEmpty()) {
                    ItemStack copy = stack.copy();
                    if (action.spills.size() >= MAX_SPILLS) throw new IllegalStateException("too many spills");
                    action.spills.add(copy);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                action.valid = false;
                failed("adapter:AeroworksDirectActions.spilled", failure);
            }
        }
        call.run();
    }

    public static InteractionResult wrenched(UseOnContext context, Supplier<InteractionResult> call) {
        Action action = null;
        try {
            action = beginWrench(context);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:AeroworksDirectActions.open", failure);
        }
        if (action == null) return call.get();

        boolean completed = false;
        try {
            InteractionResult result = call.get();
            completed = true;
            return result;
        } finally {
            finish(action, completed);
        }
    }

    private static Action beginWrench(UseOnContext context) {
        if (nested() || context == null || !(context.getPlayer() instanceof ServerPlayer player) || !eligible(player)
                || !(context.getLevel() instanceof ServerLevel level) || player.serverLevel() != level) return null;
        BlockPos pos = context.getClickedPos().immutable();
        BlockEntity block = level.getBlockEntity(pos);
        if (!console(block) || PlayerActionScopes.useOnPlayerAt(level, pos) != player
                || !EventTrailManager.getInstance().admitCapture()) return null;
        return open(player, level, pos, block, null);
    }

    public static void given(Player player, ItemStack stack, Runnable call) {
        Action action = ACTION.get();
        if (action == null) {
            call.run();
            return;
        }

        ItemStack copy = null;
        try {
            if (action.valid && action.deposit == null && player == action.player && stack != null && !stack.isEmpty()) {
                if (action.taken != null) throw new IllegalStateException("second hand-back");
                copy = stack.copy();
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            failed("adapter:AeroworksDirectActions.given", failure);
        }
        call.run();
        try {
            if (action.valid && copy != null && !copy.isEmpty()) {
                if (action.taken != null) throw new IllegalStateException("second hand-back");
                action.taken = copy;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            action.valid = false;
            failed("adapter:AeroworksDirectActions.given", failure);
        }
    }

    private static boolean nested() {
        Action previous = ACTION.get();
        if (previous == null) return false;
        previous.valid = false;
        return true;
    }

    private static Action open(ServerPlayer player, ServerLevel level, BlockPos pos, BlockEntity block,
                               ItemStack deposit) {
        long id = NEXT_ID.incrementAndGet();
        if (id <= 0) return null;
        long when = System.currentTimeMillis();
        String dimension = level.dimension().location().toString();
        String label = level.getBlockState(pos).getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.AEROWORKS.displayName();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|aeroworks-console";
        ContainerTarget target = ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
        var binding = PhysicalContainerLocationBinding.capture(level, target, List.of(block), () -> true).orElse(null);
        if (binding == null) return null;

        Action action = new Action(player, level, pos, block, id, when, binding, deposit);
        ACTION.set(action);
        return action;
    }

    private static void finish(Action action, boolean completed) {
        try {
            if (ACTION.get() != action || !completed || !action.valid
                    || (action.deposit == null && (action.taken == null || action.taken.isEmpty()))
                    || action.player.serverLevel() != action.level
                    || action.block.isRemoved() || action.level.getBlockEntity(action.pos) != action.block
                    || PlayerActionScopes.useOnPlayerAt(action.level, action.pos) != action.player
                    || !enabled(action.player)) return;
            var target = action.binding.currentTarget().orElse(null);
            if (target == null) return;

            EventTrailManager manager = EventTrailManager.getInstance();
            int[] rowCount = {0};
            boolean rowsWritten = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                if (action.deposit != null) {
                    addRow(batch, manager, action, target, TransactionDirection.DEPOSIT, action.deposit);
                    for (ItemStack spill : action.spills) {
                        addRow(batch, manager, action, target, TransactionDirection.WITHDRAWAL, spill);
                    }
                } else {
                    addRow(batch, manager, action, target, TransactionDirection.WITHDRAWAL, action.taken);
                }
                rowCount[0] = batch.size();
            });
            if (shouldClaim(true, rowCount[0], rowsWritten)) {
                DirectStoreClaims.claimForAction(action.level, action.pos);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            action.valid = false;
            if (ACTION.get() == action) ACTION.remove();
        }
    }

    private static void addRow(ActionRecordBatch batch, EventTrailManager manager, Action action, ContainerTarget target,
                               TransactionDirection direction, ItemStack stack) {
        if (!ContainerTransactionRecordingPolicy.enabled(direction)) return;
        var evidence = new InventoryTransactionEvidence(action.when, action.player.getUUID(),
                action.player.getGameProfile().getName(), false, action.id, 1, direction,
                InventoryItemIdentity.of(stack), stack.getCount(), target, PROVIDER,
                EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
        batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
    }

    static boolean shouldClaim(boolean opened, int rows, boolean rowsWritten) {
        return opened && rows > 0 && rowsWritten;
    }

    private static boolean console(BlockEntity block) {
        if (block == null || block.isRemoved()) return false;
        for (Class<?> type = block.getClass(); type != null; type = type.getSuperclass()) {
            if (CONSOLE_ENTITY.equals(type.getName())) return true;
        }
        return false;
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
        failed("adapter:AeroworksDirectActions.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create: Aeroworks console action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must not affect the mod's interaction.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.AEROWORKS, site, failure);
    }

    private static final class Action {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos pos;
        final BlockEntity block;
        final long id;
        final long when;
        final PhysicalContainerLocationBinding binding;
        final ItemStack deposit;
        final ArrayList<ItemStack> spills = new ArrayList<>();
        ItemStack taken;
        boolean valid = true;

        Action(ServerPlayer player, ServerLevel level, BlockPos pos, BlockEntity block, long id, long when,
               PhysicalContainerLocationBinding binding, ItemStack deposit) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.block = block;
            this.id = id;
            this.when = when;
            this.binding = binding;
            this.deposit = deposit;
        }
    }
}
