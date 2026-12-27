package io.github.betapetey.eventtrail.events.parts;

import appeng.parts.AEBasePart;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MonitorReceipts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.util.Map;
import java.util.function.Supplier;

/**
 * Clicks on an AE2 Conversion Monitor: the held stack put into the network, every matching item put in, and one item or
 * a stack taken out. The Monitor has no screen and no items of its own, so the row is what the network itself reports
 * ({@link Ae2MonitorReceipts}), added up over the click: one row for each kind of item, at the cable with the Monitor and
 * under the Monitor's name. AE2 takes from the hand, and hands out, exactly the reported count. A stack taken with a full
 * inventory is the same take, whether the rest falls to the ground or creative mode discards it.
 *
 * <p>AE2's call runs exactly once. A click that moves nothing writes nothing. A move through a machine, and one with a
 * command running at the call or entered inside it, gets no row and one count.</p>
 */
public final class Ae2MonitorMoves {
    /** The rows' provider id, row data frozen once shipped. */
    public static final String PROVIDER_ID = "ae2-conversion-monitor";

    private Ae2MonitorMoves() {
    }

    /** Around one of the Monitor's three item moves. */
    public static void around(AdapterKey key, String site, HookGuard.Original<?> once, AEBasePart monitor,
                              Player player) {
        run(key, site, once::call, monitor, player,
                () -> new Place(monitor.getBlockEntity().getBlockPos().immutable(), Ae2InPlaceMoves.partLabel(monitor)));
    }

    /** The cable block that holds the Monitor, and the Monitor's own name. */
    record Place(BlockPos position, String label) {
    }

    static void run(AdapterKey key, String site, Runnable call, Object monitor, Player player, Supplier<Place> place) {
        if (player == null || !(player.level() instanceof ServerLevel level) || !level.getServer().isSameThread()) {
            call.run();
            return;
        }
        boolean inCommand = CommandPresence.inCommand();
        long commandEntries = CommandEntryCount.count();
        Map<Ae2MonitorReceipts.Move, Long> moves;
        try (Ae2MonitorReceipts receipts = Ae2MonitorReceipts.open(monitor, player)) {
            try {
                call.run();
            } catch (Throwable modFailure) {
                if (!receipts.moves().isEmpty()) AdapterFailSafe.invalid(key, site, InPlaceMoveAudit.ORIGINAL_THREW);
                throw modFailure;
            }
            moves = receipts.moves();
        }
        if (moves.isEmpty()) return;
        if (!(player instanceof ServerPlayer live) || !PartRemovalAuditBridge.liveActor(live)) {
            AdapterFailSafe.invalid(key, site, InPlaceMoveAudit.NOT_A_PLAYER);
        } else if (inCommand || commandEntries != CommandEntryCount.count()) {
            AdapterFailSafe.invalid(key, site, PartRemovalAuditBridge.COMMAND_RAN);
        } else {
            Place where = place.get();
            moves.forEach((move, count) -> PartRemovalAuditBridge.recordMove(key, PROVIDER_ID, live, where.position(),
                    move.item().stackWithCount(1), count, move.direction(), where.label()));
        }
    }
}
