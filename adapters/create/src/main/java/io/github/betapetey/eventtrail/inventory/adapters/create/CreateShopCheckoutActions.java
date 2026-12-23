package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.logistics.stockTicker.PackageOrder;
import com.simibubi.create.content.logistics.stockTicker.StockTickerBlockEntity;
import com.simibubi.create.content.logistics.tableCloth.ShoppingListItem;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.BalancedTransferWriter;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A player paying a shop with a Shopping List at the Stock Keeper. One native call takes the currency out of the
 * buyer's inventory, puts it in the Stock Ticker's register and asks for the goods: the payment is the buyer's put at
 * the ticker, and the goods leaving the shop's storage are the buyer's order, recorded like any stock order.
 *
 * <p>The goods' rows are held until the whole call has passed these checks, then written with the payment in one
 * action. No row of either and one gap when what left the buyer is not what reached the register, goods left unpaid,
 * a command ran in the call, or the buyer, the register or a shelf is no longer the one read.</p>
 */
public final class CreateShopCheckoutActions {
    private static final String PROVIDER = "create-shop-checkout";
    private static final String SITE = "adapter:CreateShopCheckoutActions";
    private static final ThreadLocal<Reading> CURRENT = new ThreadLocal<>();

    // Package-private for the test: Create's list item is only registered in a running game.
    static Predicate<ItemStack> shoppingList = stack -> stack.getItem() instanceof ShoppingListItem;

    private CreateShopCheckoutActions() {
    }

    /** One checkout's readings, taken before Create's call. */
    private static final class Reading {
        ServerPlayer player;
        ServerLevel level;
        StockTickerBlockEntity ticker;
        /** The buyer's inventory without the shopping list, then the register. */
        List<Map<InventoryItemIdentity, Long>> totals;
        final long when = System.currentTimeMillis();
        long commandMark;
        boolean commandAtStart;
        boolean reentered;
        /** The goods' rows, held back until the checkout has passed. */
        Supplier<List<InventoryTransactionEvidence>> goods;
    }

    /** Around the checkout. Runs {@code original} exactly once, whatever happens here. */
    public static void checkout(Player actor, Level level, BlockPos position, Runnable original) {
        Reading outer = CURRENT.get();
        if (outer != null) {
            // A checkout inside a checkout: neither one's movement can be told apart.
            outer.reentered = true;
            original.run();
            return;
        }
        Reading before = null;
        try {
            before = before(actor, level, position);
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.CREATE, SITE + ".before", failure);
        }
        if (before == null) {
            original.run();
            return;
        }
        CURRENT.set(before);
        try (DirectStoreClaims.Claim claim = DirectStoreClaims.claim(before.level, before.ticker.getBlockPos())) {
            original.run();
            try {
                after(before);
            } catch (RuntimeException | LinkageError failure) {
                AdapterFailSafe.report(AdapterKey.CREATE, SITE + ".after", failure);
                gap("the checkout could not be read back");
            }
        } finally {
            CURRENT.remove();
        }
    }

    /** Around the checkout's own stock request: the goods it takes from storage are the buyer's order. */
    public static void dispatch(PackageOrder order, Runnable original) {
        Reading checkout = CURRENT.get();
        if (checkout == null || checkout.reentered || checkout.commandAtStart
                || CommandEntryCount.count() != checkout.commandMark) {
            original.run();
            return;
        }
        CreateLogisticsActions.order(checkout.player, false,
                () -> order == null ? List.of() : order.stacks().stream().map(entry -> entry.stack).toList(),
                original, goods -> checkout.goods = goods);
    }

    private static Reading before(Player actor, Level level, BlockPos position) {
        if (!(actor instanceof ServerPlayer player) || !(level instanceof ServerLevel world)
                || !CreateOpeningScope.human(player) || !EventTrailManager.getInstance().admitCapture()
                || !(world.getBlockEntity(position) instanceof StockTickerBlockEntity ticker)) return null;
        Reading reading = new Reading();
        reading.commandMark = CommandEntryCount.count();
        reading.commandAtStart = CommandPresence.inCommand();
        reading.player = player;
        reading.level = world;
        reading.ticker = ticker;
        reading.totals = read(reading);
        return reading;
    }

    private static List<Map<InventoryItemIdentity, Long>> read(Reading reading) {
        return List.of(carried(reading.player.getInventory()),
                BalancedTransferWriter.totals(reading.ticker.getReceivedPaymentsHandler()));
    }

    /** The buyer's inventory without shopping lists: Create uses the list up, and it is not currency. */
    private static Map<InventoryItemIdentity, Long> carried(Inventory inventory) {
        Map<InventoryItemIdentity, Long> totals = new LinkedHashMap<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty() || shoppingList.test(stack)) continue;
            totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
        }
        return totals;
    }

    private static void after(Reading before) {
        BalancedTransferWriter.Moves moves = BalancedTransferWriter.between(before.totals, read(before));
        List<InventoryTransactionEvidence> goods = before.goods == null ? List.of() : before.goods.get();
        // A refused checkout (wrong network, too little stock or money, a full register) moves nothing.
        if (moves.nothing() && goods != null && goods.isEmpty()) return;
        if (before.commandAtStart || CommandPresence.inCommand() || CommandEntryCount.count() != before.commandMark) {
            gap("a command ran during the checkout");
            return;
        }
        if (before.reentered || moves.unbalanced()) {
            gap("what left the buyer is not what reached the register");
            return;
        }
        BlockPos position = before.ticker.getBlockPos().immutable();
        if (before.level.getBlockEntity(position) != before.ticker) {
            gap("the register changed during the checkout");
            return;
        }
        ContainerTarget register = CreateBlockTargets.of(before.level, position, before.ticker, PROVIDER);
        if (register == null) {
            gap("the register has no proved place");
            return;
        }
        if (moves.nothing()) {
            gap("goods left the shelves with no payment");
            return;
        }
        if (goods == null) {
            gap("a shelf the goods left has no proved place");
            return;
        }
        if (!CreateOpeningScope.human(before.player)) {
            gap("the buyer is no longer in the world");
            return;
        }
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return;
        List<InventoryTransactionEvidence> action = new ArrayList<>(goods);
        action.addAll(BalancedTransferWriter.evidence(before.player, before.when, BalancedTransferWriter.newAction(),
                1L, moves, java.util.Arrays.asList(null, register), PROVIDER));
        // Goods and payment are one action: storage takes all of its rows or none.
        if (!UniversalContainerTracker.publishAction(action, true, ContainerTransactionRecordingPolicy::enabled,
                manager.canAcceptAuditWrite(), manager::tryLogAll)) {
            AdapterFailSafe.report(AdapterKey.CREATE, SITE + ".write",
                    new IllegalStateException("Create shop checkout rows were refused"));
        }
    }

    private static void gap(String detail) {
        UniversalContainerTracker.reportUnattributableAction(null, "Create shop checkout: " + detail);
    }
}
