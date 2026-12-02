package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * GF-SCOPE-TICKET (Session A, build-plan.md:4373 and :426; Owner Q522): the one in-memory helper, keyed by dimension and
 * position, that holds the current ticket of each position. A ticket is a confirmed {@link LaterTickPlacements.Stamp}:
 * proof that the player's own recorded place at that position was written. Only the current ticket of its key may
 * open a TICKET scope ({@link PlayerActionScopes#openTicket}); there is no owner-field or name fallback.
 *
 * <p>Cleared (Session A's rules): on reload (the chunk or the level unloads, the server stops; a new server run or
 * recording generation is refused at the open), on replacement (a newer confirmed stamp of the same key replaces it),
 * on a new request (a new stamp taken at that key ends it at once, before it is confirmed), and when the actor goes
 * offline (the logout clears every ticket of that player; the open also refuses any other player object for the
 * UUID). The open and the later place also end a ticket that has expired, whose player is gone, or whose origin
 * changed (another block, or another block entity object than the one stamped: Advisor M2), and a place published by
 * the placement boundary at a ticket's position ends it before that place's own stamps are issued. Nothing is saved:
 * after a restart there is no ticket.</p>
 *
 * <p>Server thread only (the bridge's finish, the open and the listeners run there); the registry is synchronized
 * all the same. Bounded: at most {@link #MAX_TICKETS} keys; when full, the tickets that can never open again (expired,
 * or their player gone) end first, and a ticket that still does not fit is refused and counted (its later work writes
 * no row).</p>
 */
final class ScopeTickets {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    /** Cleanup listener failures (each one cleared every ticket), since this process started. */
    private static final LongAdder CLEANUP_FAILURES = new LongAdder();

    /** At most this many live tickets; more are refused. */
    static final int MAX_TICKETS = 1024;
    /**
     * A ticket ends this many game ticks after its stamp (one second); later work writes no row. A ticket covers only
     * the direct, immediate completion of the player's own place (the planned adapters finish one tick later), never
     * a machine's list, queue or timer.
     */
    static final long MAX_TICKET_TICKS = 20L;

    /** The server's one registry. */
    private static final Registry REGISTRY = new Registry(MAX_TICKETS);

    private ScopeTickets() {
    }

    /** The key of a ticket: the stamp's dimension and origin. */
    record Key(ResourceLocation dimension, BlockPos position) {
        Key {
            Objects.requireNonNull(dimension, "dimension");
            position = Objects.requireNonNull(position, "position").immutable();
        }
    }

    /** The registry itself (an instance, so tests use their own). */
    static final class Registry {
        private final int capacity;
        /** Whether a ticket's stamped player object is gone (cleared or removed): such a ticket can never open. */
        private final Predicate<LaterTickPlacements.Stamp> playerGone;
        private final Map<Key, LaterTickPlacements.Stamp> tickets = new HashMap<>();
        private long refused;

        Registry(int capacity) {
            this(capacity, ScopeTickets::playerGone);
        }

        Registry(int capacity, Predicate<LaterTickPlacements.Stamp> playerGone) {
            this.capacity = capacity;
            this.playerGone = Objects.requireNonNull(playerGone, "playerGone");
        }

        /**
         * A confirmed stamp becomes the ticket of its key, replacing any older ticket there (replacement). When the
         * registry is full with other keys, the tickets that can never open again at game time {@code now} (expired,
         * or their player gone) end first. False, and counted, when the stamp is unconfirmed or the registry is still
         * full.
         */
        synchronized boolean issue(LaterTickPlacements.Stamp stamp, long now) {
            if (stamp == null || !stamp.confirmed()) {
                refused++;
                return false;
            }
            Key key = key(stamp);
            if (!tickets.containsKey(key) && tickets.size() >= capacity) {
                purge(now);
                if (tickets.size() >= capacity) {
                    refused++;
                    return false;
                }
            }
            tickets.put(key, stamp);
            return true;
        }

        /** MINOR-3 (own check 1): ends every ticket expired at {@code now} or whose player is gone. */
        private void purge(long now) {
            tickets.values().removeIf(stamp -> !unexpired(stamp.gameTime(), now) || playerGone.test(stamp));
        }

        /** A new stamp was taken at this key: the old ticket ends now, whether or not the new one is confirmed. */
        synchronized void newRequest(ResourceLocation dimension, BlockPos position) {
            if (dimension == null || position == null) return;
            tickets.remove(new Key(dimension, position));
        }

        /** Whether {@code stamp} is the current ticket of its key (identity, never an equal-looking stamp). */
        synchronized boolean current(LaterTickPlacements.Stamp stamp) {
            return stamp != null && tickets.get(key(stamp)) == stamp;
        }

        /** Ends {@code stamp}'s ticket if it is still the current one (a newer ticket of the key is kept). */
        synchronized void end(LaterTickPlacements.Stamp stamp) {
            if (stamp == null) return;
            Key key = key(stamp);
            if (tickets.get(key) == stamp) tickets.remove(key);
        }

        /** Reload: the chunk at chunk coordinates {@code chunkX, chunkZ} of {@code dimension} unloaded. */
        synchronized void clearChunk(ResourceLocation dimension, int chunkX, int chunkZ) {
            tickets.keySet().removeIf(key -> key.dimension().equals(dimension)
                    && (key.position().getX() >> 4) == chunkX && (key.position().getZ() >> 4) == chunkZ);
        }

        /** Reload: the level of {@code dimension} unloaded. */
        synchronized void clearDimension(ResourceLocation dimension) {
            tickets.keySet().removeIf(key -> key.dimension().equals(dimension));
        }

        /** The actor went offline: every ticket of that player ends. */
        synchronized void clearPlayer(UUID player) {
            tickets.values().removeIf(stamp -> stamp.playerId().equals(player));
        }

        /** The server stopped (or a listener failed: the side that never credits). */
        synchronized void clearAll() {
            tickets.clear();
        }

        synchronized int size() {
            return tickets.size();
        }

        synchronized long refused() {
            return refused;
        }

        private static Key key(LaterTickPlacements.Stamp stamp) {
            return new Key(stamp.dimensionId(), stamp.origin());
        }
    }

    /** Whether a ticket stamped at game time {@code stampedAt} is still live at {@code now} (never before its stamp). */
    static boolean unexpired(long stampedAt, long now) {
        return now >= stampedAt && now - stampedAt <= MAX_TICKET_TICKS;
    }

    /** The stamped player object is no longer referenced, or was removed (logged out, respawned). */
    static boolean playerGone(LaterTickPlacements.Stamp stamp) {
        ServerPlayer player = stamp.player().get();
        return player == null || player.isRemoved();
    }

    // ----- the server's registry -------------------------------------------------------------------------------------

    static boolean issue(LaterTickPlacements.Stamp stamp, long now) {
        return REGISTRY.issue(stamp, now);
    }

    static void newRequest(ResourceLocation dimension, BlockPos position) {
        REGISTRY.newRequest(dimension, position);
    }

    static boolean current(LaterTickPlacements.Stamp stamp) {
        return REGISTRY.current(stamp);
    }

    static void end(LaterTickPlacements.Stamp stamp) {
        REGISTRY.end(stamp);
    }

    /** Tickets refused at issue (unconfirmed or no room), since this process started. */
    static long refused() {
        return REGISTRY.refused();
    }

    /** Cleanup listener failures (each cleared every ticket), since this process started. */
    static long cleanupFailures() {
        return CLEANUP_FAILURES.sum();
    }

    /**
     * The four cleanup listeners (registered by {@link PlayerActionScopes#register}). None of the four events can be
     * cancelled, so none asks for cancelled events (receiveCanceled false, as EventTrailMod registers the same events).
     */
    static void register(IEventBus bus) {
        bus.addListener(EventPriority.LOWEST, false, ChunkEvent.Unload.class, ScopeTickets::onChunkUnload);
        bus.addListener(EventPriority.LOWEST, false, LevelEvent.Unload.class, ScopeTickets::onLevelUnload);
        bus.addListener(EventPriority.LOWEST, false, PlayerEvent.PlayerLoggedOutEvent.class, ScopeTickets::onLogout);
        bus.addListener(EventPriority.LOWEST, false, ServerStoppedEvent.class, ScopeTickets::onServerStopped);
    }

    static void onChunkUnload(ChunkEvent.Unload event) {
        try {
            if (!(event.getLevel() instanceof ServerLevel level)) return;
            REGISTRY.clearChunk(level.dimension().location(), event.getChunk().getPos().x,
                    event.getChunk().getPos().z);
        } catch (Throwable failure) {
            failed("chunk unload", failure);
        }
    }

    static void onLevelUnload(LevelEvent.Unload event) {
        try {
            if (!(event.getLevel() instanceof ServerLevel level)) return;
            REGISTRY.clearDimension(level.dimension().location());
        } catch (Throwable failure) {
            failed("level unload", failure);
        }
    }

    static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        try {
            Player player = event.getEntity();
            if (player == null) {
                REGISTRY.clearAll();
                return;
            }
            REGISTRY.clearPlayer(player.getUUID());
        } catch (Throwable failure) {
            failed("logout", failure);
        }
    }

    static void onServerStopped(ServerStoppedEvent event) {
        try {
            REGISTRY.clearAll();
            // FC-1: the pulled-cart sow permits end with the server too.
            LaterTickPlacements.clearPermits();
        } catch (Throwable failure) {
            failed("server stop", failure);
        }
    }

    /** A cleanup that failed clears every ticket (no row is ever credited from a ticket that should have ended). */
    private static void failed(String site, Throwable failure) {
        try {
            REGISTRY.clearAll();
        } catch (Throwable ignored) {
            // Nothing else to clear.
        }
        CLEANUP_FAILURES.increment();
        try {
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_SCOPE] Scope ticket cleanup on {} failed ({}); every ticket cleared",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // A logging failure must not reach the game.
        }
    }
}
