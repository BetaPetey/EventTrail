package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.world.item.ItemStack;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What the ME network itself took in or gave out during one click on an AE2 Conversion Monitor. AE2 names the player and
 * the Monitor as the source of each of those moves, so only moves of this player through this very Monitor count. No AE2
 * type is named here.
 */
public final class Ae2MonitorReceipts implements AutoCloseable {
    private static final ThreadLocal<Ae2MonitorReceipts> OPEN = new ThreadLocal<>();

    private final Object monitor;
    private final Object player;
    private final Ae2MonitorReceipts outer;
    private final Map<Move, Long> moves = new LinkedHashMap<>();

    /** One kind of item in one direction, seen from the player: a deposit went into the network. */
    public record Move(InventoryItemIdentity item, TransactionDirection direction) {
        public Move {
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(direction, "direction");
        }
    }

    private Ae2MonitorReceipts(Object monitor, Object player) {
        this.monitor = Objects.requireNonNull(monitor, "monitor");
        this.player = Objects.requireNonNull(player, "player");
        this.outer = OPEN.get();
    }

    /** Starts counting for one click; {@link #close} always ends it. */
    public static Ae2MonitorReceipts open(Object monitor, Object player) {
        Ae2MonitorReceipts receipts = new Ae2MonitorReceipts(monitor, player);
        OPEN.set(receipts);
        return receipts;
    }

    /** Whether a click on a Monitor is running on this thread; asked before AE2's source is read at all. */
    public static boolean counting() {
        return OPEN.get() != null;
    }

    /** Counts one committed network move for the running click; false when it is not this click's own. */
    public static boolean received(Object machine, Object player, ItemStack item, TransactionDirection direction,
                                   long committed) {
        Ae2MonitorReceipts open = OPEN.get();
        if (open == null || machine != open.monitor || player != open.player || item.isEmpty() || committed <= 0L) {
            return false;
        }
        open.moves.merge(new Move(InventoryItemIdentity.of(item), direction), committed, Math::addExact);
        return true;
    }

    /** The click's moves, each kind of item once with its whole count. */
    public Map<Move, Long> moves() {
        return Map.copyOf(moves);
    }

    @Override
    public void close() {
        if (outer == null) OPEN.remove();
        else OPEN.set(outer);
    }
}
