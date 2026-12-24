package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/** Player inventory movements at a click whose store could not be proven. */
public final class UnverifiedMoves {
    public static final String PROVIDER_ID = "eventtrail.unverified-store";

    private UnverifiedMoves() {
    }

    /**
     * The totals at begin, with each stack that only changed its components in its slot (a worn tool) counted as what
     * it became, so {@link #net} finds no movement there. Only for the same item and count, and only when the old
     * version is missing and the new one is extra in the totals. A stack that {@code throughStore} (old version, new
     * version) accounts for is a true swap and keeps both its movements.
     */
    static Map<InventoryItemIdentity, Long> settled(Map<InventoryItemIdentity, Long> before,
                                                    Map<InventoryItemIdentity, Long> after,
                                                    List<ItemStack> slotsBefore, List<ItemStack> slotsAfter,
                                                    BiPredicate<InventoryItemIdentity, InventoryItemIdentity> throughStore) {
        Map<InventoryItemIdentity, Long> settled = new LinkedHashMap<>(before);
        for (int slot = 0; slot < Math.min(slotsBefore.size(), slotsAfter.size()); slot++) {
            ItemStack old = slotsBefore.get(slot);
            ItemStack now = slotsAfter.get(slot);
            if (old.isEmpty() || now.isEmpty() || old.getCount() != now.getCount() || !ItemStack.isSameItem(old, now)
                    || ItemStack.isSameItemSameComponents(old, now)) continue;
            InventoryItemIdentity was = InventoryItemIdentity.of(old);
            InventoryItemIdentity became = InventoryItemIdentity.of(now);
            long count = old.getCount();
            if (settled.getOrDefault(was, 0L) - after.getOrDefault(was, 0L) < count
                    || after.getOrDefault(became, 0L) - settled.getOrDefault(became, 0L) < count
                    || throughStore.test(was, became)) continue;
            settled.merge(was, -count, Math::addExact);
            settled.merge(became, count, Math::addExact);
        }
        return settled;
    }

    public static List<Transfer> net(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after,
                                     Map<InventoryItemIdentity, Long> recordedDrops) {
        Set<InventoryItemIdentity> items = new LinkedHashSet<>(before.keySet());
        items.addAll(after.keySet());
        List<Transfer> transfers = new ArrayList<>();
        for (InventoryItemIdentity item : items) {
            long change = Math.subtractExact(after.getOrDefault(item, 0L), before.getOrDefault(item, 0L));
            if (change < 0) {
                long loss = Math.negateExact(change);
                long quantity = loss - Math.min(loss, recordedDrops.getOrDefault(item, 0L));
                if (quantity > 0) transfers.add(new Transfer(TransactionDirection.DEPOSIT, item, quantity));
            } else if (change > 0) {
                transfers.add(new Transfer(TransactionDirection.WITHDRAWAL, item, change));
            }
        }
        return List.copyOf(transfers);
    }

    public static List<InventoryTransactionEvidence> rows(
            long when, UUID playerId, String playerName, long session, List<Transfer> transfers, ContainerTarget where,
            Predicate<TransactionDirection> enabled) {
        List<InventoryTransactionEvidence> rows = new ArrayList<>();
        long sequence = 0;
        for (Transfer transfer : transfers) {
            if (!enabled.test(transfer.direction())) continue;
            rows.add(new InventoryTransactionEvidence(when, playerId, playerName, false, session, ++sequence,
                    transfer.direction(), transfer.item(), transfer.quantity(), where, PROVIDER_ID,
                    EvidenceKind.ACTION_SCOPED_PHYSICAL, InventorySlotRole.STORAGE));
        }
        return List.copyOf(rows);
    }

    /** The same row with the mark. */
    public static InventoryTransactionEvidence marked(InventoryTransactionEvidence row) {
        return new InventoryTransactionEvidence(row.occurredAtEpochMillis(), row.playerId(), row.playerName(),
                row.syntheticActor(), row.sessionId(), row.actionSequence(), row.direction(), row.item(), row.quantity(),
                row.target(), PROVIDER_ID, row.evidenceKind(), row.slotRole());
    }
}
