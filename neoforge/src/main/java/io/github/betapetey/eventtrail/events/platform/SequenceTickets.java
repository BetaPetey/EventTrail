package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * D3 (Owner 2:17 PM 11-29: "Like the fire wall: a fixed sequence a player sets off is theirs, at the spots their action
 * fixed, until it ends. Boss and random rewards name nobody, and a machine choosing its own work still gets no
 * credit."): the one in-memory helper that holds each live fixed sequence a player's own action set off. A sequence
 * is a mod's own later work whose spots were all fixed by that action (a structure the player activated), started by
 * {@link PlayerActionScopes#startSequence} from inside the player's own scope and run inside
 * {@link PlayerActionScopes#openSequence} scopes, which credit place and break rows at those spots only.
 *
 * <p>A start whose spots overlap a live sequence of the same dimension is refused and counted, so a second player
 * starting the same structure is never credited. When the live sequence is the same player's, their first one is kept
 * (their own second start runs inside it). When it is another player's, it ends as well (own check 1 MAJOR-1): the mod may
 * now run the second player's chain at the same spots, and that work is never the first player's, so the overlap
 * names nobody. An adapter whose structure takes no second start while one runs (a keyhole's pending tick) calls
 * no second start, and there the first start wins. A start with no player (redstone, a machine, a
 * FakePlayer, a player who is not admitted) ends every live sequence it overlaps, so the machine's work there names
 * nobody. A sequence ends when its adapter says it ended, when its life ({@link #life}) runs out, when its player goes
 * offline or is gone, when its origin's chunk or its level unloads, and when the server stops. Nothing is saved:
 * after a restart there is no sequence, and a recording generation or server run other than the start's is refused at
 * the open.</p>
 *
 * <p>Server thread only (the start, the open and the listeners run there); the registry is synchronized all the same.
 * Bounded: at most {@link #MAX_SEQUENCES} live sequences of at most {@link #MAX_SPOTS} spots each, every spot within
 * {@link LaterTickPlacements#MAX_REACH} of the origin; a sequence that does not fit is refused and counted.</p>
 */
final class SequenceTickets {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    /** Cleanup listener failures (each one ended every sequence), since this process started. */
    private static final LongAdder CLEANUP_FAILURES = new LongAdder();

    /** At most this many live sequences; more are refused. */
    static final int MAX_SEQUENCES = 256;
    /** At most this many spots per sequence (the origin among them). */
    static final int MAX_SPOTS = 64;
    /** The longest a sequence may run, in game ticks (twelve seconds at 20 TPS); a longer one is refused at its start. */
    static final int MAX_SEQUENCE_TICKS = 240;
    /** Ticks added to a sequence's own length, so its last step a tick late still counts. */
    static final int SLACK_TICKS = 5;

    /** The server's one registry. */
    private static final Registry REGISTRY = new Registry(MAX_SEQUENCES);

    private SequenceTickets() {
    }

    /**
     * One live sequence: the mod's sequence name, the stamp of the player's own start (held only here), its spots
     * (absolute, immutable, the origin among them) and its life in game ticks from the stamp.
     */
    static final class Entry {
        final String sequence;
        final LaterTickPlacements.Stamp stamp;
        final Set<BlockPos> spots;
        final long life;

        Entry(String sequence, LaterTickPlacements.Stamp stamp, Set<BlockPos> spots, long life) {
            this.sequence = Objects.requireNonNull(sequence, "sequence");
            this.stamp = Objects.requireNonNull(stamp, "stamp");
            this.spots = Set.copyOf(Objects.requireNonNull(spots, "spots"));
            if (!this.spots.contains(stamp.origin())) throw new IllegalArgumentException("the origin is a spot");
            if (life <= 0 || life > MAX_SEQUENCE_TICKS) throw new IllegalArgumentException("life");
            this.life = life;
        }

        ResourceLocation dimension() {
            return stamp.dimensionId();
        }

        BlockPos origin() {
            return stamp.origin();
        }

        boolean overlaps(ResourceLocation dimension, Set<BlockPos> others) {
            if (!dimension().equals(dimension)) return false;
            for (BlockPos spot : others) if (spots.contains(spot)) return true;
            return false;
        }
    }

    /** The registry itself (an instance, so tests use their own). */
    static final class Registry {
        private final int capacity;
        /** Whether a sequence's stamped player object is gone (cleared or removed): such a sequence never opens. */
        private final Predicate<LaterTickPlacements.Stamp> playerGone;
        private final List<Entry> entries = new ArrayList<>();
        private long refused;
        /** Live sequences ended because another player's start overlapped them (MAJOR-1). */
        private long endedByOverlap;

        Registry(int capacity) {
            this(capacity, ScopeTickets::playerGone);
        }

        Registry(int capacity, Predicate<LaterTickPlacements.Stamp> playerGone) {
            this.capacity = capacity;
            this.playerGone = Objects.requireNonNull(playerGone, "playerGone");
        }

        /**
         * A player's start at game time {@code now}: the sequences that can never open again (expired, or their player
         * gone) end first; then the start is refused, and counted, when its spots overlap a live sequence of its
         * dimension (the same origin always overlaps) or the registry is full. An overlapped live sequence of the same
         * player is kept; one of another player ends too (MAJOR-1: the overlap names nobody).
         */
        synchronized boolean start(Entry entry, long now) {
            if (entry == null || !entry.stamp.confirmed()) {
                refused++;
                return false;
            }
            purge(now);
            boolean overlap = false;
            for (Entry live : entries) {
                if (live.overlaps(entry.dimension(), entry.spots)) {
                    overlap = true;
                    break;
                }
            }
            if (overlap) {
                UUID starter = entry.stamp.playerId();
                int before = entries.size();
                entries.removeIf(live -> live.overlaps(entry.dimension(), entry.spots)
                        && !live.stamp.playerId().equals(starter));
                endedByOverlap += before - entries.size();
                refused++;
                return false;
            }
            if (entries.size() >= capacity) {
                refused++;
                return false;
            }
            entries.add(entry);
            return true;
        }

        /** A start with no player (a machine, redstone, a FakePlayer): every live sequence it overlaps ends now. */
        synchronized void unowned(ResourceLocation dimension, Set<BlockPos> spots) {
            if (dimension == null || spots == null) return;
            entries.removeIf(live -> live.overlaps(dimension, spots));
        }

        /** The live sequence named {@code sequence} started at {@code origin} of {@code dimension}, or null. */
        synchronized Entry find(ResourceLocation dimension, BlockPos origin, String sequence) {
            if (dimension == null || origin == null || sequence == null) return null;
            for (Entry live : entries) {
                if (live.sequence.equals(sequence) && live.dimension().equals(dimension)
                        && live.origin().equals(origin)) return live;
            }
            return null;
        }

        /** Whether {@code entry} is still live (identity, never an equal-looking entry). */
        synchronized boolean current(Entry entry) {
            if (entry == null) return false;
            for (Entry live : entries) if (live == entry) return true;
            return false;
        }

        /** Ends {@code entry} (identity) if it is still live. */
        synchronized void end(Entry entry) {
            if (entry == null) return;
            entries.removeIf(live -> live == entry);
        }

        private void purge(long now) {
            entries.removeIf(live -> !unexpired(live, now) || playerGone.test(live.stamp));
        }

        /** Reload: the chunk at chunk coordinates {@code chunkX, chunkZ} of {@code dimension} unloaded (by origin). */
        synchronized void clearChunk(ResourceLocation dimension, int chunkX, int chunkZ) {
            entries.removeIf(live -> live.dimension().equals(dimension)
                    && (live.origin().getX() >> 4) == chunkX && (live.origin().getZ() >> 4) == chunkZ);
        }

        /** Reload: the level of {@code dimension} unloaded. */
        synchronized void clearDimension(ResourceLocation dimension) {
            entries.removeIf(live -> live.dimension().equals(dimension));
        }

        /** The player went offline: every sequence of that player ends. */
        synchronized void clearPlayer(UUID player) {
            entries.removeIf(live -> live.stamp.playerId().equals(player));
        }

        /** The server stopped (or a listener failed: the side that never credits). */
        synchronized void clearAll() {
            entries.clear();
        }

        synchronized int size() {
            return entries.size();
        }

        synchronized long refused() {
            return refused;
        }

        synchronized long endedByOverlap() {
            return endedByOverlap;
        }
    }

    /** Whether {@code entry} is still live at game time {@code now} (never before its start, never past its life). */
    static boolean unexpired(Entry entry, long now) {
        long started = entry.stamp.gameTime();
        return now >= started && now - started <= entry.life;
    }

    /**
     * A sequence's life for its own length of {@code ticks} game ticks: that length plus {@link #SLACK_TICKS}, at most
     * {@link #MAX_SEQUENCE_TICKS}; -1 (refused) when the length is not positive or longer than that.
     */
    static long life(int ticks) {
        if (ticks <= 0 || ticks > MAX_SEQUENCE_TICKS) return -1;
        return Math.min((long) ticks + SLACK_TICKS, MAX_SEQUENCE_TICKS);
    }

    /**
     * The spots of a start at {@code origin}: the given positions with the origin added (immutable); null (refused)
     * when none is given, more than {@link #MAX_SPOTS} are, one is null, or one is more than
     * {@link LaterTickPlacements#MAX_REACH} blocks from the origin on any axis.
     */
    static Set<BlockPos> spots(BlockPos origin, Collection<BlockPos> given) {
        if (origin == null || given == null || given.isEmpty() || given.size() > MAX_SPOTS) return null;
        Set<BlockPos> spots = new HashSet<>();
        spots.add(origin.immutable());
        int reach = LaterTickPlacements.MAX_REACH;
        for (BlockPos spot : given) {
            if (spot == null) return null;
            if (Math.abs(spot.getX() - origin.getX()) > reach || Math.abs(spot.getY() - origin.getY()) > reach
                    || Math.abs(spot.getZ() - origin.getZ()) > reach) return null;
            spots.add(spot.immutable());
        }
        if (spots.size() > MAX_SPOTS) return null;
        return Set.copyOf(spots);
    }

    /**
     * The start positions of a start at {@code origin} (Advisor P2 fold: bounded like the spots): the given positions,
     * immutable and in order; null (refused: the start finds no player) when none is given, more than
     * {@link #MAX_SPOTS} are, one is null, or one is more than {@link LaterTickPlacements#MAX_REACH} blocks from the
     * origin on any axis.
     */
    static List<BlockPos> startedAt(BlockPos origin, List<BlockPos> given) {
        if (origin == null || given == null || given.isEmpty() || given.size() > MAX_SPOTS) return null;
        List<BlockPos> starts = new ArrayList<>(given.size());
        int reach = LaterTickPlacements.MAX_REACH;
        for (BlockPos at : given) {
            if (at == null) return null;
            if (Math.abs(at.getX() - origin.getX()) > reach || Math.abs(at.getY() - origin.getY()) > reach
                    || Math.abs(at.getZ() - origin.getZ()) > reach) return null;
            starts.add(at.immutable());
        }
        return List.copyOf(starts);
    }

    // ----- the server's registry -------------------------------------------------------------------------------------

    static boolean start(Entry entry, long now) {
        return REGISTRY.start(entry, now);
    }

    static void unowned(ResourceLocation dimension, Set<BlockPos> spots) {
        REGISTRY.unowned(dimension, spots);
    }

    static Entry find(ResourceLocation dimension, BlockPos origin, String sequence) {
        return REGISTRY.find(dimension, origin, sequence);
    }

    static boolean current(Entry entry) {
        return REGISTRY.current(entry);
    }

    static void end(Entry entry) {
        REGISTRY.end(entry);
    }

    /** Sequences refused at their start (overlap or no room), since this process started. */
    static long refused() {
        return REGISTRY.refused();
    }

    /** Live sequences ended by another player's overlapping start, since this process started. */
    static long endedByOverlap() {
        return REGISTRY.endedByOverlap();
    }

    /** Live sequences now (tests and diagnostics). */
    static int size() {
        return REGISTRY.size();
    }

    /** Cleanup listener failures (each ended every sequence), since this process started. */
    static long cleanupFailures() {
        return CLEANUP_FAILURES.sum();
    }

    /** Ends every sequence (the tests' reset; the server stop does the same). */
    static void clearAll() {
        REGISTRY.clearAll();
    }

    /**
     * The four cleanup listeners (registered by {@link PlayerActionScopes#register}). None of the four events can be
     * cancelled, so none asks for cancelled events (receiveCanceled false, as {@link ScopeTickets} registers them).
     */
    static void register(IEventBus bus) {
        bus.addListener(EventPriority.LOWEST, false, ChunkEvent.Unload.class, SequenceTickets::onChunkUnload);
        bus.addListener(EventPriority.LOWEST, false, LevelEvent.Unload.class, SequenceTickets::onLevelUnload);
        bus.addListener(EventPriority.LOWEST, false, PlayerEvent.PlayerLoggedOutEvent.class, SequenceTickets::onLogout);
        bus.addListener(EventPriority.LOWEST, false, ServerStoppedEvent.class, SequenceTickets::onServerStopped);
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
        } catch (Throwable failure) {
            failed("server stop", failure);
        }
    }

    /** A cleanup that failed ends every sequence (no row is ever credited from a sequence that should have ended). */
    private static void failed(String site, Throwable failure) {
        try {
            REGISTRY.clearAll();
        } catch (Throwable ignored) {
            // Nothing else to clear.
        }
        CLEANUP_FAILURES.increment();
        try {
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_SCOPE] Sequence cleanup on {} failed ({}); every sequence ended",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // A logging failure must not reach the game.
        }
    }
}
