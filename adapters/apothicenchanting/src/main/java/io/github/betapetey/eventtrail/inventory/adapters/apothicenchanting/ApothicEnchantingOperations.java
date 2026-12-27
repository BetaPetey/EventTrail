package io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Proves library item transfers against one player's inventory and cursor. */
public final class ApothicEnchantingOperations {
    private static final ThreadLocal<Action> ACTIVE = new ThreadLocal<>();

    private ApothicEnchantingOperations() {}

    public static boolean isLibraryMenu(AbstractContainerMenu menu) {
        return ApothicEnchantingBinding.isLibraryMenu(menu);
    }

    public static void click(AbstractContainerMenu menu, int slotId, int button, ClickType type,
                             Player actor, Runnable original) {
        runAction(menu, actor, false, original);
    }

    public static void close(AbstractContainerMenu menu, Player actor, Runnable original) {
        runAction(menu, actor, true, original);
    }

    private static void runAction(AbstractContainerMenu menu, Player actor, boolean close, Runnable original) {
        Action previous = ACTIVE.get();
        if (previous != null) {
            previous.valid = false;
            original.run();
            return;
        }

        // Keep a marker during preparation and the original call, including when admission fails.
        Action action = new Action(close);
        ACTIVE.set(action);
        boolean normal = false;
        try {
            try {
                begin(action, menu, actor);
            } catch (RuntimeException | LinkageError failure) {
                failed(action, "adapter:ApothicEnchantingOperations.begin", failure);
            }
            original.run();
            normal = true;
            finish(action);
        } finally {
            try {
                if (!normal) action.valid = false;
                if (!action.finished && action.token != null) abort(action);
            } finally {
                ACTIVE.remove();
            }
        }
    }

    private static void begin(Action action, AbstractContainerMenu menu, Player actor) {
        if (CommandPresence.inCommand() || !(actor instanceof ServerPlayer player)
                || (action.close && !canTakeCloseReturn(player))) return;
        var binding = ApothicEnchantingMenuAdapter.current(new MenuAdapterContext(menu, player, false)).orElse(null);
        if (binding == null || !binding.io().getItem(0).isEmpty()) return;

        Snapshot before = snapshot(binding);
        if (!action.valid) return;
        if (action.close) {
            action.token = UniversalContainerTracker.beforeAuthoritativeMenuAction(player, menu);
            if (action.token == null) return;
        }
        action.binding = binding;
        action.before = before;
    }

    public static void deposit(Object tile, ItemStack stack, Runnable original) {
        Action action = ACTIVE.get();
        ItemStack supplied = null;
        if (action != null && action.valid && action.binding != null) {
            try {
                if (action.close || CommandPresence.inCommand() || tile != action.binding.tile() || stack == null
                        || stack.isEmpty() || !stack.is(Items.ENCHANTED_BOOK)
                        || action.binding.io().getItem(0) != stack) {
                    action.valid = false;
                } else {
                    supplied = stack.copy();
                }
            } catch (RuntimeException | LinkageError failure) {
                failed(action, "adapter:ApothicEnchantingOperations.deposit", failure);
            }
        }

        boolean normal = false;
        try {
            original.run();
            normal = true;
        } finally {
            if (!normal && action != null) action.valid = false;
        }

        if (supplied != null && action.valid) {
            try {
                add(action.deposits, supplied);
            } catch (RuntimeException | LinkageError failure) {
                failed(action, "adapter:ApothicEnchantingOperations.deposit", failure);
            }
        }
    }

    private static void finish(Action action) {
        String site = action.close ? "adapter:ApothicEnchantingOperations.finishClose"
                : "adapter:ApothicEnchantingOperations.finish";
        try {
            var binding = action.binding;
            if (ACTIVE.get() != action || !action.valid || binding == null || CommandPresence.inCommand()
                    || (action.close && !canTakeCloseReturn(binding.player()))
                    || !binding.current() || !binding.io().getItem(0).isEmpty()) return;

            Snapshot after = snapshot(binding);
            List<Transfer> transfers = action.close ? closeTransfers(action.before, after)
                    : clickTransfers(action.before, after, action.deposits);
            if (!action.valid) return;
            if (transfers == null) {
                RecordingGaps.drop(AdapterKey.APOTHIC_ENCHANTING, RecordingGaps.Gap.CONSERVATION_FAILED, null);
            } else {
                for (Transfer transfer : transfers) {
                    UniversalContainerTracker.recordAuthoritativeTransfer(
                            binding.player(), transfer.stack(), transfer.direction(), transfer.quantity());
                }
            }
            if (action.token != null) {
                UniversalContainerTracker.afterSuccessfulMenuAction(binding.player(), binding.menu(), action.token);
            }
            action.finished = true;
        } catch (RuntimeException | LinkageError failure) {
            failed(action, site, failure);
        }
    }

    private static boolean canTakeCloseReturn(ServerPlayer player) {
        return player.isAlive() && !player.hasDisconnected();
    }

    private static List<Transfer> clickTransfers(Snapshot before, Snapshot after,
                                                 Map<InventoryItemIdentity, Long> deposits) {
        if (deposits.isEmpty() && before.output().equals(after.output())
                && before.scratch().equals(after.scratch())) return List.of();

        Set<InventoryItemIdentity> identities = identities(before, after);
        identities.addAll(deposits.keySet());
        for (InventoryItemIdentity item : identities) {
            long playerDelta = delta(before.custody(), after.custody(), item);
            long outputDelta = delta(before.output(), after.output(), item);
            long scratchDelta = delta(before.scratch(), after.scratch(), item);
            if (Math.addExact(playerDelta + outputDelta + scratchDelta, deposits.getOrDefault(item, 0L)) != 0) {
                return null;
            }
        }

        List<Transfer> transfers = new ArrayList<>();
        deposits.forEach((item, count) -> addTransfer(transfers, item, TransactionDirection.DEPOSIT, count));
        for (InventoryItemIdentity item : before.output().keySet()) {
            long leftOutput = -delta(before.output(), after.output(), item);
            long gainedByPlayer = delta(before.custody(), after.custody(), item);
            addTransfer(transfers, item, TransactionDirection.WITHDRAWAL, Math.min(leftOutput, gainedByPlayer));
        }
        for (InventoryItemIdentity item : after.output().keySet()) {
            long gainedByOutput = delta(before.output(), after.output(), item);
            long leftPlayer = -delta(before.custody(), after.custody(), item);
            addTransfer(transfers, item, TransactionDirection.DEPOSIT, Math.min(gainedByOutput, leftPlayer));
        }
        return transfers;
    }

    private static List<Transfer> closeTransfers(Snapshot before, Snapshot after) {
        for (InventoryItemIdentity item : identities(before, after)) {
            long gainedByPlayer = delta(before.custody(), after.custody(), item);
            long leftOutput = -delta(before.output(), after.output(), item);
            long leftScratch = -delta(before.scratch(), after.scratch(), item);
            if (leftOutput < 0 || leftScratch < 0 || gainedByPlayer < 0 || gainedByPlayer > leftOutput + leftScratch) {
                return null;
            }
        }

        List<Transfer> transfers = new ArrayList<>();
        for (InventoryItemIdentity item : before.output().keySet()) {
            // Vanilla clearContainer can return part of the output at the player's feet.
            addTransfer(transfers, item, TransactionDirection.WITHDRAWAL, -delta(before.output(), after.output(), item));
        }
        return transfers;
    }

    private static void addTransfer(List<Transfer> transfers, InventoryItemIdentity item,
                                    TransactionDirection direction, long quantity) {
        if (quantity > 0) transfers.add(new Transfer(item.stackWithCount(1), direction, quantity));
    }

    private static Set<InventoryItemIdentity> identities(Snapshot before, Snapshot after) {
        Set<InventoryItemIdentity> identities = new HashSet<>(before.custody().keySet());
        identities.addAll(after.custody().keySet());
        identities.addAll(before.output().keySet());
        identities.addAll(after.output().keySet());
        identities.addAll(before.scratch().keySet());
        identities.addAll(after.scratch().keySet());
        return identities;
    }

    private static long delta(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after,
                              InventoryItemIdentity item) {
        return after.getOrDefault(item, 0L) - before.getOrDefault(item, 0L);
    }

    private static Snapshot snapshot(ApothicEnchantingBinding binding) {
        return new Snapshot(custody(binding.player().getInventory(), binding.menu().getCarried()),
                slotContents(binding.io().getItem(1)), slotContents(binding.io().getItem(2)));
    }

    static Map<InventoryItemIdentity, Long> custody(Inventory inventory, ItemStack cursor) {
        if (inventory == null || inventory.getContainerSize() != 41) {
            throw new IllegalArgumentException("Unbounded player custody");
        }
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (int index = 0; index < 41; index++) add(totals, inventory.getItem(index));
        add(totals, cursor);
        return Map.copyOf(totals);
    }

    private static Map<InventoryItemIdentity, Long> slotContents(ItemStack stack) {
        checkStack(stack);
        return stack.isEmpty() ? Map.of() : Map.of(InventoryItemIdentity.of(stack), (long) stack.getCount());
    }

    private static void add(Map<InventoryItemIdentity, Long> totals, ItemStack stack) {
        checkStack(stack);
        if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
    }

    private static void checkStack(ItemStack stack) {
        if (stack == null || stack.getCount() < 0) throw new IllegalArgumentException("Invalid item count");
    }

    private static void failed(Action action, String site, Throwable failure) {
        if (action != null) action.valid = false;
        ApothicEnchantingMenuAdapter.observationFailed(site, failure);
    }

    private static void abort(Action action) {
        try {
            UniversalContainerTracker.menuActionFailed(action.token);
        } catch (RuntimeException | LinkageError failure) {
            failed(action, "adapter:ApothicEnchantingOperations.abort", failure);
        }
    }

    private record Transfer(ItemStack stack, TransactionDirection direction, long quantity) {}

    private record Snapshot(Map<InventoryItemIdentity, Long> custody, Map<InventoryItemIdentity, Long> output,
                            Map<InventoryItemIdentity, Long> scratch) {}

    private static final class Action {
        final boolean close;
        final Map<InventoryItemIdentity, Long> deposits = new LinkedHashMap<>();
        ApothicEnchantingBinding binding;
        Snapshot before;
        UniversalContainerTracker.ActionToken token;
        boolean valid = true;
        boolean finished;

        Action(boolean close) {
            this.close = close;
        }
    }
}
