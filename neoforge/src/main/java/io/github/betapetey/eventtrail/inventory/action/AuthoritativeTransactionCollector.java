package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded, action-local buffer for exact transfers reported by an optional mod.
 *
 * <p>The menu action owns one collector on the server thread. Evidence is not
 * exposed until the outer action completes normally, so a thrown or over-sized
 * operation cannot leave a partially attributed transaction behind.</p>
 */
public final class AuthoritativeTransactionCollector {
    public static final int MAX_TRANSFERS_PER_ACTION = 512;

    private final List<Transfer> transfers = new ArrayList<>();
    private State state = State.OPEN;

    /** Adds one positive, already-committed transfer in invocation order. */
    public boolean record(
            TransactionDirection direction,
            InventoryItemIdentity item,
            long quantity) {
        return record(direction, item, quantity, null);
    }

    /** Adds one committed transfer with an optional target for this transfer only. */
    public boolean record(
            TransactionDirection direction,
            InventoryItemIdentity item,
            long quantity,
            ContainerTarget target) {
        if (state != State.OPEN || direction == null || item == null || quantity <= 0L) {
            return false;
        }
        if (transfers.size() >= MAX_TRANSFERS_PER_ACTION) {
            transfers.clear();
            state = State.INVALID;
            return false;
        }
        transfers.add(new Transfer(direction, item, quantity, target));
        return true;
    }

    /** Completes the action exactly once; invalid/aborted actions expose no evidence. */
    public List<Transfer> commit() {
        if (state != State.OPEN) return List.of();
        state = State.COMMITTED;
        return List.copyOf(transfers);
    }

    /**
     * As {@link #commit}, with one transfer for each item: what came back in the same action is set off against what went.
     * For a mod that has one storage and no targets of its own.
     */
    public List<Transfer> commitNet() {
        Map<InventoryItemIdentity, Long> taken = new LinkedHashMap<>();
        for (Transfer transfer : commit()) {
            taken.merge(transfer.item(), transfer.direction() == TransactionDirection.WITHDRAWAL
                    ? transfer.quantity() : -transfer.quantity(), Long::sum);
        }
        List<Transfer> net = new ArrayList<>(taken.size());
        taken.forEach((item, count) -> {
            if (count > 0L) net.add(new Transfer(TransactionDirection.WITHDRAWAL, item, count));
            else if (count < 0L) net.add(new Transfer(TransactionDirection.DEPOSIT, item, -count));
        });
        return List.copyOf(net);
    }

    /** Discards the complete pending action. Safe to call repeatedly. */
    public void abort() {
        transfers.clear();
        if (state != State.COMMITTED) state = State.ABORTED;
    }

    public boolean invalid() {
        return state == State.INVALID;
    }

    /** False once the action was refused, overflowed or ended. */
    public boolean open() {
        return state == State.OPEN;
    }

    public int pendingCount() {
        return state == State.OPEN ? transfers.size() : 0;
    }

    private enum State {
        OPEN,
        INVALID,
        COMMITTED,
        ABORTED
    }

    /** One exact committed call. Identical rapid calls deliberately remain distinct. */
    public record Transfer(
            TransactionDirection direction,
            InventoryItemIdentity item,
            long quantity,
            ContainerTarget target) {
        public Transfer(TransactionDirection direction, InventoryItemIdentity item, long quantity) {
            this(direction, item, quantity, null);
        }

        public Transfer {
            direction = Objects.requireNonNull(direction, "direction");
            item = Objects.requireNonNull(item, "item");
            if (quantity <= 0L) throw new IllegalArgumentException("quantity must be positive");
        }
    }
}
