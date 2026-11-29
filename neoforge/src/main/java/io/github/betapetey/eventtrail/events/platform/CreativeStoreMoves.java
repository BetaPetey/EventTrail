package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * FU-300 (Owner D5, 2:17 PM 11-29): a creative player's own storage move, proven on the store side. A creative
 * player's own actions at chests, frames, stands and every other storage are logged exactly like a survival
 * player's. Where a survival move is proven by the held stack shrinking, a creative one is not: the game skips the
 * shrink for a player with infinite materials, and a take-out into a full inventory deletes the item. This is the one
 * shared proof for those moves; the core direct-store writer (only at audited vanilla block entity classes, Advisor
 * M1) and the adapters call it.
 *
 * <p>The proof ({@link #prove}), in this order, each refusal its own {@link Outcome}: a live, real player (not a
 * FakePlayer, not removed, on the server thread); in creative (survival keeps its own proof; adventure and spectator
 * are never admitted here); no other open action or ticket work in the action; then exactly one item of the one
 * proven store changed, in one direction. A deposit: that item is the held stack's exact item (Item and components),
 * the store gained no more than the held stack's count, and the player's inventory did not change. A withdrawal: the
 * player gained exactly what the store lost and nothing else, or gained nothing at all where the caller says the game
 * deletes the item ({@code noGainAccepted}: for the direct-store writer, a full inventory at an audited class), and
 * then no more than one stack left. When in doubt, no row.</p>
 *
 * <p>Pure apart from {@link #actor}, {@link #hasRoomFor} and {@link #ownUseOnNow}, which read the live game; never
 * throws for any input (a refusal instead).</p>
 */
public final class CreativeStoreMoves {
    /** Why a move did or did not prove. */
    public enum Outcome {
        /** Proven: {@link Proof#transfer()} is the player's own deposit or withdrawal. */
        PROVEN,
        /** A null or unreadable input. */
        INVALID,
        /** A FakePlayer or other synthetic player, a removed player, or a call off the server thread. */
        NOT_LIVE,
        /** Not in creative (survival keeps its own proof; adventure and spectator are not admitted here). */
        NOT_CREATIVE,
        /** Another player's nested action or a mod's ticket work is open in the action. */
        OTHER_ACTION,
        /** The store did not change. */
        NO_CHANGE,
        /** More than one item changed in the store, or the store both gained and lost. */
        MIXED,
        /** A deposit whose item is not the held stack's exact item (or nothing was held). */
        NOT_HELD,
        /** A deposit over the held stack's count, or a withdrawal with no gain over one stack. */
        OVER_COUNT,
        /** The player's inventory changed in a way the store's change does not explain. */
        PLAYER_CHANGED,
        /** A withdrawal with no gain where the caller does not say the game deleted the item. */
        NO_GAIN_REFUSED
    }

    /** The outcome, and the transfer when it is {@link Outcome#PROVEN} (else null). */
    public record Proof(Outcome outcome, Transfer transfer) {
        public boolean proven() {
            return outcome == Outcome.PROVEN;
        }
    }

    /**
     * Who acted, read once by the caller at the action's close ({@link #actor} reads it from the live player).
     * {@code otherActionOpen}: another player's nested action or a mod's ticket work ran inside this action.
     */
    public record Actor(GameType mode, boolean admitted, boolean removed, boolean onServerThread,
                        boolean otherActionOpen) {
    }

    private CreativeStoreMoves() {
    }

    /**
     * The game modes whose own storage actions are logged: survival and creative (D5). Adventure stays out where the
     * survival check kept it out; spectators never act on storage.
     */
    public static boolean admitsMode(GameType mode) {
        return mode == GameType.SURVIVAL || mode == GameType.CREATIVE;
    }

    /**
     * The live actor: its game mode now, whether it is a real admitted player (not a FakePlayer, listed by the
     * server), removed (or disconnected, or not alive), and on the server thread. Never throws (a failed read is a
     * refused actor).
     */
    public static Actor actor(ServerPlayer player, boolean otherActionOpen) {
        try {
            if (player == null) return null;
            boolean removed = player.isRemoved() || player.hasDisconnected() || !player.isAlive();
            boolean admitted = !removed && NeoForgePlayerProvenance.isAdmittedPlayer(player);
            boolean onThread = player.server != null && player.server.isSameThread();
            return new Actor(player.gameMode.getGameModeForPlayer(), admitted, removed, onThread, otherActionOpen);
        } catch (Throwable failure) {
            return new Actor(null, false, true, false, true);
        }
    }

    /**
     * Whether this thread's open GF-SCOPE use-on click at {@code level} and {@code position} is {@code player}'s own,
     * with no other player's nested action and no ticket work inside it now (see
     * {@link PlayerActionScopes#useOnPlayerAt(Level, BlockPos)}). An adapter whose store method runs inside the
     * player's right click passes {@code !ownUseOnNow(...)} as {@code otherActionOpen}.
     */
    public static boolean ownUseOnNow(ServerPlayer player, Level level, BlockPos position) {
        return player != null && PlayerActionScopes.useOnPlayerAt(level, position) == player;
    }

    /**
     * Whether vanilla's {@code Inventory.add} would place any of {@code item} (a stack with room, then an empty main
     * slot). When it would not, a creative player's take-out is deleted by the game. Never throws (a failed read says
     * there is room, so no "no gain" withdrawal is accepted).
     */
    public static boolean hasRoomFor(Inventory inventory, InventoryItemIdentity item) {
        try {
            if (inventory == null || item == null) return true;
            return inventory.getSlotWithRemainingSpace(item.stackWithCount(1)) >= 0 || inventory.getFreeSlot() >= 0;
        } catch (Throwable failure) {
            return true;
        }
    }

    /**
     * The proof over the one proven store's item totals before and after, the player's item totals before and after
     * (the whole inventory, or for an adapter that reads only the hand, the hand), and the held stack as it was before
     * the action. {@code noGainAccepted} says, for the item the store lost, whether the game deletes it rather than
     * give it (a full inventory: {@code item -> !hasRoomFor(inventory, item)}).
     */
    public static Proof prove(Actor actor, ItemStack heldBefore,
                              Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> storeAfter,
                              Map<InventoryItemIdentity, Long> playerBefore,
                              Map<InventoryItemIdentity, Long> playerAfter,
                              Predicate<InventoryItemIdentity> noGainAccepted) {
        try {
            if (actor == null || storeBefore == null || storeAfter == null || playerBefore == null
                    || playerAfter == null || noGainAccepted == null) return refused(Outcome.INVALID);
            if (!actor.admitted() || actor.removed() || !actor.onServerThread()) return refused(Outcome.NOT_LIVE);
            if (actor.mode() != GameType.CREATIVE) return refused(Outcome.NOT_CREATIVE);
            if (actor.otherActionOpen()) return refused(Outcome.OTHER_ACTION);
            Map<InventoryItemIdentity, Long> store = changes(storeBefore, storeAfter);
            if (store == null) return refused(Outcome.INVALID);
            if (store.isEmpty()) return refused(Outcome.NO_CHANGE);
            if (store.size() != 1) return refused(Outcome.MIXED);
            Map.Entry<InventoryItemIdentity, Long> change = store.entrySet().iterator().next();
            InventoryItemIdentity item = change.getKey();
            long delta = change.getValue();
            Map<InventoryItemIdentity, Long> player = changes(playerBefore, playerAfter);
            if (player == null) return refused(Outcome.INVALID);
            if (delta > 0) {
                if (heldBefore == null || heldBefore.isEmpty() || !InventoryItemIdentity.of(heldBefore).equals(item)) {
                    return refused(Outcome.NOT_HELD);
                }
                if (delta > heldBefore.getCount()) return refused(Outcome.OVER_COUNT);
                if (!player.isEmpty()) return refused(Outcome.PLAYER_CHANGED);
                return new Proof(Outcome.PROVEN, new Transfer(TransactionDirection.DEPOSIT, item, delta));
            }
            long lost = -delta;
            if (player.isEmpty()) {
                if (!noGainAccepted.test(item)) return refused(Outcome.NO_GAIN_REFUSED);
                if (lost > item.stackWithCount(1).getMaxStackSize()) return refused(Outcome.OVER_COUNT);
                return new Proof(Outcome.PROVEN, new Transfer(TransactionDirection.WITHDRAWAL, item, lost));
            }
            if (player.size() != 1 || player.getOrDefault(item, 0L) != lost) return refused(Outcome.PLAYER_CHANGED);
            return new Proof(Outcome.PROVEN, new Transfer(TransactionDirection.WITHDRAWAL, item, lost));
        } catch (Throwable failure) {
            return refused(Outcome.INVALID);
        }
    }

    /**
     * {@link #prove} for an adapter's one-slot store that reads only the hand: the store slot and the used hand's
     * stack, each before and after the action (copies; empty for nothing).
     */
    public static Proof proveSlot(Actor actor, ItemStack heldBefore, ItemStack heldAfter, ItemStack slotBefore,
                                  ItemStack slotAfter, Predicate<InventoryItemIdentity> noGainAccepted) {
        try {
            return prove(actor, heldBefore, totals(slotBefore), totals(slotAfter), totals(heldBefore),
                    totals(heldAfter), noGainAccepted);
        } catch (Throwable failure) {
            return refused(Outcome.INVALID);
        }
    }

    /** One stack's totals: empty for an empty stack; null (INVALID) for a null or negative one. */
    static Map<InventoryItemIdentity, Long> totals(ItemStack stack) {
        if (stack == null || stack.getCount() < 0) return null;
        if (stack.isEmpty()) return Map.of();
        return Map.of(InventoryItemIdentity.of(stack), (long) stack.getCount());
    }

    /** The non-zero changes from {@code before} to {@code after}; null for a null or negative count. */
    static Map<InventoryItemIdentity, Long> changes(Map<InventoryItemIdentity, Long> before,
                                                    Map<InventoryItemIdentity, Long> after) {
        if (before == null || after == null) return null;
        Set<InventoryItemIdentity> items = new HashSet<>(before.keySet());
        items.addAll(after.keySet());
        Map<InventoryItemIdentity, Long> changes = new HashMap<>();
        for (InventoryItemIdentity item : items) {
            Long was = before.getOrDefault(item, 0L);
            Long now = after.getOrDefault(item, 0L);
            if (item == null || was == null || now == null || was < 0 || now < 0) return null;
            long delta = Math.subtractExact(now, was);
            if (delta != 0) changes.put(item, delta);
        }
        return changes;
    }

    private static Proof refused(Outcome outcome) {
        return new Proof(outcome, null);
    }
}
