package io.github.betapetey.eventtrail.inventory.adapters.storageracks;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;

/** Correlates the controller's insert calls with custody loss during the player's click. */
public final class StorageRacksOperations {
    private static final int CUSTODY_SLOTS = 41;
    private static final ThreadLocal<Action> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> NESTED_CLICK = new ThreadLocal<>();

    private StorageRacksOperations() {}

    public static boolean isInsertMenu(AbstractContainerMenu menu) {
        return StorageRacksBinding.isInsertMenu(menu);
    }

    public static void click(AbstractContainerMenu menu, int slotId, int button, ClickType type, Player actor, Runnable original) {
        if (NESTED_CLICK.get() != null) {
            original.run();
            return;
        }
        Action previous = ACTIVE.get();
        if (previous != null) {
            previous.valid = false;
            ACTIVE.remove();
            NESTED_CLICK.set(true);
            try {
                original.run();
            } finally {
                NESTED_CLICK.remove();
                ACTIVE.set(previous);
            }
            return;
        }

        Action action = begin(menu, actor);
        if (action != null) ACTIVE.set(action);
        try {
            original.run();
            if (action != null) {
                finish(action);
                try {
                    unrecordedActionCounted(action.recorded, action.setterSeen, action.countedMark);
                } catch (RuntimeException | LinkageError failure) {
                    failed(action, "adapter:StorageRacksOperations.count", failure);
                }
            }
        } finally {
            if (action != null) {
                action.valid = false;
                ACTIVE.remove();
            }
        }
    }

    private static Action begin(AbstractContainerMenu menu, Player actor) {
        try {
            if (!(actor instanceof ServerPlayer player) || !human(player) || player.containerMenu != menu
                    || CommandPresence.inCommand()) return null;
            var binding = StorageRacksMenuAdapter.current(new MenuAdapterContext(menu, player, false)).orElse(null);
            return binding == null ? null : new Action(binding, custody(player.getInventory(), menu.getCarried()),
                    player.gameMode.getGameModeForPlayer());
        } catch (RuntimeException | LinkageError failure) {
            StorageRacksMenuAdapter.observationFailed("adapter:StorageRacksOperations.begin", failure);
            return null;
        }
    }

    public static void deposit(Object handler, int slot, ItemStack stack, Runnable original) {
        Action action = ACTIVE.get();
        if (action != null) action.setterSeen = true;
        if (action == null || !action.valid) {
            original.run();
            return;
        }

        ItemStack deposited = copyDeposit(action, handler, slot, stack);
        boolean completed = false;
        try {
            original.run();
            completed = true;
        } finally {
            if (!completed) action.valid = false;
        }
        if (deposited == null || !action.valid) return;
        try {
            action.deposits.merge(InventoryItemIdentity.of(deposited), (long) deposited.getCount(), Math::addExact);
        } catch (RuntimeException | LinkageError failure) {
            failed(action, "adapter:StorageRacksOperations.deposit", failure);
        }
    }

    private static ItemStack copyDeposit(Action action, Object handler, int slot, ItemStack stack) {
        try {
            if (StorageRacksBinding.isControllerInventory(handler) && handler == action.binding.handler()
                    && slot >= 0 && slot < StorageRacksBinding.INSERT_SLOTS && stack != null && !stack.isEmpty()
                    && !CommandPresence.inCommand()) return stack.copy();
            action.valid = false;
        } catch (RuntimeException | LinkageError failure) {
            failed(action, "adapter:StorageRacksOperations.deposit", failure);
        }
        return null;
    }

    private static void finish(Action action) {
        try {
            if (ACTIVE.get() != action || !action.valid || action.deposits.isEmpty() || CommandPresence.inCommand()
                    || !action.binding.current()) return;
            ServerPlayer player = action.binding.player();
            if (player.gameMode.getGameModeForPlayer() != action.openingMode) return;
            var after = custody(player.getInventory(), action.binding.menu().getCarried());
            if (!action.valid) return;
            if (!conserves(action.before, after, action.deposits)) {
                RecordingGaps.drop(AdapterKey.STORAGE_RACKS, RecordingGaps.Gap.CONSERVATION_FAILED, null);
                return;
            }

            // The packet's tracker token owns the batch and is closed by the core click bracket.
            boolean completed = false;
            try {
                for (var deposit : action.deposits.entrySet()) {
                    UniversalContainerTracker.recordAuthoritativeTransfer(player, deposit.getKey().stackWithCount(1),
                            TransactionDirection.DEPOSIT, deposit.getValue());
                    if (!action.valid) return;
                }
                completed = true;
                action.recorded = true;
            } finally {
                if (!completed) UniversalContainerTracker.abortCurrentAuthoritativeAction();
            }
        } catch (RuntimeException | LinkageError failure) {
            failed(action, "adapter:StorageRacksOperations.finish", failure);
        }
    }

    /**
     * Counts an unrecorded action that saw a setter call, without writing a row.
     * The starting mark prevents counting an action whose failure was already counted on this thread.
     */
    static boolean unrecordedActionCounted(boolean recorded, boolean setterSeen, long countedMark) {
        if (recorded || !setterSeen
                || AdapterFailSafe.countedOnThisThread(AdapterKey.STORAGE_RACKS) != countedMark) return false;
        RecordingGaps.drop(AdapterKey.STORAGE_RACKS, RecordingGaps.Gap.MENU_ACTION_FAILED, null);
        return true;
    }

    static boolean human(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player) && !player.isSpectator()
                && !player.isRemoved() && player.getServer() != null
                && player.getServer().isSameThread() && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    static Map<InventoryItemIdentity, Long> custody(Inventory inventory, ItemStack cursor) {
        if (inventory == null || inventory.getContainerSize() != CUSTODY_SLOTS) {
            throw new IllegalArgumentException("Unbounded player custody");
        }
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (int i = 0; i < CUSTODY_SLOTS; i++) add(totals, inventory.getItem(i));
        add(totals, cursor);
        return Map.copyOf(totals);
    }

    private static void add(Map<InventoryItemIdentity, Long> totals, ItemStack stack) {
        if (stack == null || stack.getCount() < 0) throw new IllegalArgumentException("Invalid player custody");
        if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
    }

    static boolean conserves(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after,
                             Map<InventoryItemIdentity, Long> deposits) {
        var expected = new HashMap<>(before);
        for (var deposit : deposits.entrySet()) {
            long quantity = deposit.getValue();
            long held = expected.getOrDefault(deposit.getKey(), 0L);
            if (quantity <= 0 || quantity > held) return false;
            if (quantity == held) expected.remove(deposit.getKey());
            else expected.put(deposit.getKey(), held - quantity);
        }
        return expected.equals(after);
    }

    private static void failed(Action action, String site, Throwable failure) {
        action.valid = false;
        StorageRacksMenuAdapter.observationFailed(site, failure);
    }

    private static final class Action {
        final StorageRacksBinding binding;
        final Map<InventoryItemIdentity, Long> before;
        final GameType openingMode;
        final Map<InventoryItemIdentity, Long> deposits = new LinkedHashMap<>();
        final long countedMark = AdapterFailSafe.countedOnThisThread(AdapterKey.STORAGE_RACKS);
        boolean valid = true;
        boolean setterSeen;
        boolean recorded;

        Action(StorageRacksBinding binding, Map<InventoryItemIdentity, Long> before, GameType openingMode) {
            this.binding = binding;
            this.before = before;
            this.openingMode = openingMode;
        }
    }
}
