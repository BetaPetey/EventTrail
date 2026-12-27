package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlacementAuditBridge;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Passes NeoForge's two events about placed blocks on to {@link NeoForgePlacementAuditBridge}, and answers the mod's
 * questions about whether a player is a real one.
 *
 * <p>Both events are taken last and also when they're cancelled: another mod can still take the cancelling back, and
 * only the world at the end of the placement decides whether there's an entry.</p>
 */
public class PlacedBlockListener {

    /**
     * Whether this is a machine that acts through a made-up player; no for null. It isn't the opposite of
     * {@link #isAdmittedPlayer}: a person who has just logged out is no machine, but gets no new entries either.
     */
    public static boolean isMachine(Player player) {
        return NeoForgePlayerProvenance.isSynthetic(player);
    }

    /** GF-FAKEPLAYER-ID (B51): {@link NeoForgePlayerProvenance#isAdmittedPlayer}, for admission points only. */
    public static boolean isAdmittedPlayer(Player player) {
        return NeoForgePlayerProvenance.isAdmittedPlayer(player);
    }

    /** GF-FAKEPLAYER-ID (review-01 M3): {@link NeoForgePlayerProvenance#otherListedPlayer}; admits nothing. */
    public static ServerPlayer otherListedPlayer(ServerPlayer player) {
        return NeoForgePlayerProvenance.otherListedPlayer(player);
    }

    static boolean shouldTrackPlayer(boolean fakePlayer) {
        return !fakePlayer;
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onBlockPlaced(BlockEvent.EntityPlaceEvent event) {
        passOnSingle(event, NeoForgePlacementAuditBridge::observeSingle);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onSeveralBlocksPlaced(BlockEvent.EntityMultiPlaceEvent event) {
        passOnSeveral(event, EventTrailConfig.RECORD_MULTI_PLACE::get,
                NeoForgePlacementAuditBridge::observeMulti);
    }

    /** The event for several blocks arrives here as well, because it's built on this one; it has its own way. */
    static void passOnSingle(BlockEvent.EntityPlaceEvent event, Consumer<BlockEvent.EntityPlaceEvent> notes) {
        if (!(event instanceof BlockEvent.EntityMultiPlaceEvent)) notes.accept(event);
    }

    /** With the setting off, the notes keep the first block only, so the event is passed on in either case. */
    static void passOnSeveral(BlockEvent.EntityMultiPlaceEvent event, BooleanSupplier everyBlock,
            BiConsumer<BlockEvent.EntityMultiPlaceEvent, Boolean> notes) {
        notes.accept(event, everyBlock.getAsBoolean());
    }
}
