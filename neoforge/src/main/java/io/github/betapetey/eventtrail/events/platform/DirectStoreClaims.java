package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * GF-DIRECTSTORE claims (Owner Q523, 3.2: "Per-mod adapters now, each claiming its block position so GF-DIRECTSTORE
 * refuses it later"). An exact bridge or per-mod adapter that owns the action at a block position claims it; the
 * generic direct-store writer ({@link DirectStoreActions}) then refuses that position, so no action ever writes its
 * rows twice.
 *
 * <p>Two forms, both on the calling thread only (the server thread; every player action and its scope runs there):</p>
 * <ul>
 *     <li>{@link #claim}: a handle live while it is open, around the adapter's own action. While live, a direct-store
 *     watch does not begin at that position; a watch already open there is marked claimed (sticky) and refuses at its
 *     close, whatever happens to the handle.</li>
 *     <li>{@link #claimForAction}: sticky only; for hooks deep inside the click (no handle to close). It marks the open
 *     watch at that position claimed.</li>
 * </ul>
 *
 * <p>Fail closed: more than {@link #MAX_LIVE} live claims on one thread makes every position claimed until the
 * overflow handles close. Never throws; closing a handle twice does nothing.</p>
 */
public final class DirectStoreClaims {
    /** Bound on live claims on one thread; the rest fail closed (every position counts as claimed). */
    static final int MAX_LIVE = 64;

    private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);
    private static final LongAdder LEFTOVER_WATCHES = new LongAdder();
    private static final RateLimitedDiagnosticGate LEFTOVER_WARNINGS = new RateLimitedDiagnosticGate(60_000);

    /** A live claim; closing it ends it once. Never throws. */
    public interface Claim extends AutoCloseable {
        @Override
        void close();
    }

    private static final Claim NONE = () -> { };

    private static final class State {
        final List<Live> live = new ArrayList<>();
        int overflow;
        Watch watch;
    }

    private static final class Live implements Claim {
        final State state;
        final PlayerActionScopeFrame.Key key;
        final boolean overflowed;
        boolean closed;

        Live(State state, PlayerActionScopeFrame.Key key, boolean overflowed) {
            this.state = state;
            this.key = key;
            this.overflowed = overflowed;
        }

        @Override
        public void close() {
            try {
                if (closed) return;
                closed = true;
                if (overflowed) {
                    if (state.overflow > 0) state.overflow--;
                } else {
                    state.live.remove(this);
                }
            } catch (Throwable ignored) {
                // Never throws (it may close around a mod's call); a claim that cannot end stays live: more refused.
            }
        }
    }

    /** One open watch: the store position, a different clicked position if any, and whether either was claimed. */
    static final class Watch {
        final PlayerActionScopeFrame.Key key;
        final PlayerActionScopeFrame.Key also;
        boolean claimed;
        boolean ended;

        Watch(PlayerActionScopeFrame.Key key, PlayerActionScopeFrame.Key also) {
            this.key = key;
            this.also = also;
        }
    }

    private DirectStoreClaims() {
    }

    /**
     * Claims {@code position} in {@code level} while the returned handle is open (and, sticky, for any watch open at
     * that position now). A null level or position claims nothing.
     */
    public static Claim claim(Level level, BlockPos position) {
        return claimKey(level, position);
    }

    /** {@link #claim} on the frame's key type (the level object only identifies; tests pass plain objects). */
    static Claim claimKey(Object level, BlockPos position) {
        try {
            if (level == null || position == null) return NONE;
            State state = STATE.get();
            PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position.immutable());
            mark(state, key);
            if (state.live.size() >= MAX_LIVE) {
                state.overflow++;
                if (state.watch != null) state.watch.claimed = true; // fail closed
                return new Live(state, key, true);
            }
            Live live = new Live(state, key, false);
            state.live.add(live);
            return live;
        } catch (Throwable failure) {
            failClosed();
            return NONE;
        }
    }

    /**
     * A claim whose position cannot be told (fail closed, for an adapter that cannot read its own position): while it
     * is live every position on this thread counts as claimed, and the open watch (if any) is claimed (sticky). Never
     * throws.
     */
    public static Claim claimEverywhere() {
        try {
            State state = STATE.get();
            state.overflow++;
            if (state.watch != null) state.watch.claimed = true;
            return new Live(state, null, true);
        } catch (Throwable failure) {
            failClosed();
            return NONE;
        }
    }

    /** Sticky only: the open watch at {@code position} (if any) is claimed and refuses at its close. */
    public static void claimForAction(Level level, BlockPos position) {
        claimForActionKey(level, position);
    }

    static void claimForActionKey(Object level, BlockPos position) {
        try {
            if (level == null || position == null) return;
            mark(STATE.get(), new PlayerActionScopeFrame.Key(level, position.immutable()));
        } catch (Throwable failure) {
            failClosed();
        }
    }

    /** Whether a live claim on this thread holds {@code position} (or the live claims overflowed). */
    static boolean claimed(Object level, BlockPos position) {
        try {
            State state = STATE.get();
            if (state.overflow > 0) return true;
            if (level == null || position == null) return false;
            PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
            for (Live live : state.live) if (live.key.equals(key)) return true;
            return false;
        } catch (Throwable failure) {
            return true; // cannot tell: claimed (the side that writes no row)
        }
    }

    /**
     * Opens this thread's watch at {@code key}; null when a live claim holds it, or another watch is still open (a
     * watch never nests: it fails closed and the open one is claimed).
     */
    static Watch beginWatch(PlayerActionScopeFrame.Key key) {
        return beginWatch(key, null);
    }

    static Watch beginWatch(PlayerActionScopeFrame.Key key, PlayerActionScopeFrame.Key also) {
        State state = STATE.get();
        if (state.watch != null) {
            state.watch.claimed = true;
            // Fix round 1, MINOR-1: a watch never nests, so a watch still open here is a leftover (its scope never
            // closed). Counted and warned (rate-gated); every later watch on this thread stays refused until it ends.
            LEFTOVER_WATCHES.increment();
            warnLeftover();
            return null;
        }
        if (key == null || claimed(key.level(), key.position())) return null;
        if (key.equals(also)) also = null;
        if (also != null && claimed(also.level(), also.position())) return null;
        Watch watch = new Watch(key, also);
        state.watch = watch;
        return watch;
    }

    /** Ends {@code watch} once; afterwards no claim marks it. Returns whether it was claimed while open. */
    static boolean endWatch(Watch watch) {
        if (watch == null) return true;
        State state = STATE.get();
        if (state.watch == watch) state.watch = null;
        watch.ended = true;
        return watch.claimed;
    }

    /** Live claims on this thread (tests). */
    static int liveCount() {
        State state = STATE.get();
        return state.live.size() + state.overflow;
    }

    /** Watches refused because another watch was still open on their thread (all threads; tests and status). */
    static long leftoverWatches() {
        return LEFTOVER_WATCHES.sum();
    }

    private static void warnLeftover() {
        try {
            LEFTOVER_WARNINGS.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "[EVENTTRAIL_DIRECTSTORE] a direct-store watch was still open when the next click began (its scope"
                            + " never closed); direct-store rows on this thread are refused until it ends; suppressed {}"
                            + " such warning(s) since the last one", emission.suppressedSinceLastEmission()));
        } catch (Throwable ignored) {
            // A warning must never affect the game's call.
        }
    }

    private static void mark(State state, PlayerActionScopeFrame.Key key) {
        Watch watch = state.watch;
        if (watch != null && !watch.ended && (watch.key.equals(key) || key.equals(watch.also))) watch.claimed = true;
    }

    private static void failClosed() {
        try {
            Watch watch = STATE.get().watch;
            if (watch != null) watch.claimed = true;
        } catch (Throwable ignored) {
            // The watch cannot be reached: its own close re-checks the live claims and the scope's evidence.
        }
    }
}
