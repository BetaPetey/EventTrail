package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What one native call moved between a few stores, read at every store before and after it, and the rows for it.
 * A mod's button or upgrade that moves items with no click names the player and the blocks itself; this class only
 * counts and writes, and decides nothing about who or where.
 *
 * <p>An item counts only when what the first store lost or gained is exactly what the others gained or lost, none of
 * them going the same way as the first.</p>
 */
public final class BalancedTransferWriter {
    private static final AtomicLong NEXT_ACTION = new AtomicLong();

    /**
     * {@code moved}: each balanced item's change at every store, in the order the stores were read (a gain is positive).
     * {@code unbalanced}: some item changed without balancing; it is not in {@code moved}.
     */
    public record Moves(Map<InventoryItemIdentity, long[]> moved, boolean unbalanced) {
        public boolean nothing() {
            return moved.isEmpty() && !unbalanced;
        }
    }

    private BalancedTransferWriter() {
    }

    public static Map<InventoryItemIdentity, Long> totals(IItemHandler handler) {
        Map<InventoryItemIdentity, Long> totals = new LinkedHashMap<>();
        for (int slot = 0; slot < handler.getSlots(); slot++) add(totals, handler.getStackInSlot(slot));
        return totals;
    }

    public static Map<InventoryItemIdentity, Long> totals(Container container) {
        Map<InventoryItemIdentity, Long> totals = new LinkedHashMap<>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) add(totals, container.getItem(slot));
        return totals;
    }

    private static void add(Map<InventoryItemIdentity, Long> totals, ItemStack stack) {
        if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
    }

    /** {@code before} and {@code after} are index-aligned: one reading of each store. */
    public static Moves between(List<Map<InventoryItemIdentity, Long>> before,
                                List<Map<InventoryItemIdentity, Long>> after) {
        if (before.size() != after.size() || before.size() < 2) {
            throw new IllegalArgumentException("the same two or more stores must be read twice");
        }
        Set<InventoryItemIdentity> items = new LinkedHashSet<>();
        for (int store = 0; store < before.size(); store++) {
            items.addAll(before.get(store).keySet());
            items.addAll(after.get(store).keySet());
        }
        Map<InventoryItemIdentity, long[]> moved = new LinkedHashMap<>();
        boolean unbalanced = false;
        for (InventoryItemIdentity item : items) {
            long[] change = new long[before.size()];
            long sum = 0;
            boolean changed = false;
            for (int store = 0; store < change.length; store++) {
                change[store] = after.get(store).getOrDefault(item, 0L) - before.get(store).getOrDefault(item, 0L);
                sum += change[store];
                changed |= change[store] != 0;
            }
            if (!changed) continue;
            boolean oneWay = change[0] != 0;
            for (int store = 1; oneWay && store < change.length; store++) {
                oneWay = change[store] == 0 || (change[store] > 0) != (change[0] > 0);
            }
            if (sum == 0 && oneWay) moved.put(item, change);
            else unbalanced = true;
        }
        return new Moves(moved, unbalanced);
    }

    /** A number for one player's action; the rows of one action share it. */
    public static long newAction() {
        return NEXT_ACTION.incrementAndGet();
    }

    /**
     * One action's rows: for each item a take at every store that lost it, then a put at every store that gained it.
     * A store whose target is null (the player's own inventory) has no row. The player is the caller's proof.
     */
    public static void write(ServerPlayer player, long when, long actionId, long sequence, Moves moves,
                             List<ContainerTarget> targets, String provider) {
        EventTrailManager manager = EventTrailManager.getInstance();
        if (actionId <= 0 || !manager.admitCapture()) return;
        List<InventoryTransactionEvidence> evidence =
                evidence(player, when, actionId, sequence, moves, targets, provider);
        if (evidence.isEmpty()) return;
        UniversalContainerTracker.publishAction(evidence, true, ContainerTransactionRecordingPolicy::enabled,
                manager.canAcceptAuditWrite(), manager::tryLogAll);
    }

    /** {@link #write}'s rows to be, for a caller that publishes them in one action with rows of its own. */
    public static List<InventoryTransactionEvidence> evidence(ServerPlayer player, long when, long actionId,
            long sequence, Moves moves, List<ContainerTarget> targets, String provider) {
        List<InventoryTransactionEvidence> evidence = new ArrayList<>();
        moves.moved().forEach((item, change) -> {
            for (TransactionDirection direction : new TransactionDirection[] {
                    TransactionDirection.WITHDRAWAL, TransactionDirection.DEPOSIT }) {
                for (int store = 0; store < change.length; store++) {
                    ContainerTarget target = targets.get(store);
                    long count = direction == TransactionDirection.DEPOSIT ? change[store] : -change[store];
                    if (target == null || count <= 0) continue;
                    evidence.add(new InventoryTransactionEvidence(when, player.getUUID(),
                            player.getGameProfile().getName(), false, actionId, sequence, direction, item,
                            Math.toIntExact(count), target, provider, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                            InventorySlotRole.STORAGE));
                }
            }
        });
        return evidence;
    }
}
