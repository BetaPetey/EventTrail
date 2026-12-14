package io.github.betapetey.eventtrail.events.evidence;

import io.github.betapetey.eventtrail.EventTrailIds;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.audit.AuditSubject;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.block.BlockEffectPayload;
import io.github.betapetey.eventtrail.events.block.BlockEffectPayloadCodec;
import io.github.betapetey.eventtrail.events.block.BlockEffectTruncation;
import io.github.betapetey.eventtrail.events.block.BlockEntityEvidence;
import io.github.betapetey.eventtrail.events.block.ExplosionPartText;
import io.github.betapetey.eventtrail.events.block.TrackingLimitText;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The one shared core helper for the Owner's tracking-limit rule (10:13 PM 12-06): "whenever any EventTrail tracking
 * limit is reached, it writes a summary row naming the player (what, where, how many, and that the detail wasn't
 * recorded), plus one server-log warning. Never nothing."
 *
 * <p>A caller whose block-by-block record stopped at an EventTrail limit calls {@link #record} once per trip, at the
 * final count. For a proven player (an {@link ActorProvenance} of kind PLAYER with direct or immediate causality) it
 * writes one summary row (two for a replace: break then place, all or none) through {@link ActionRecordBatch#collect}
 * and the non-blocking {@code EventTrailManager.tryLogAll}: a place or break row whose subject is the operation
 * {@link TrackingLimitText#TECHNICAL_IDENTITY} at the area's centre, with the text {@link TrackingLimitText} makes and
 * the reason {@link BlockEffectTruncation#TRACKING_LIMIT}. Without a proven player, or with malformed input, it writes
 * the warning only. Every trip also gets the server-log warning, rate-limited per (player, source) to one a minute;
 * the next warning that gets through says how many were held back.</p>
 *
 * <p>Safety: the helper takes values only (no level, no live player, no event), never touches the world, never
 * cancels or changes the game action, and never throws: every failure is contained, reported through
 * {@link AdapterFailSafe#report} when the caller names its adapter key, and answered with {@link Outcome#FAILED}. A
 * repeated trip key writes nothing ({@link Outcome#DUPLICATE}); keeping commands out is the caller's proof duty, as
 * with every row. On a core path (no adapter key) a contained failure also gets one WARN line a minute at most, with
 * the number held back since the last one.</p>
 *
 * <p>Where a lookup finds it: the row sits at the area's centre, so a lookup with a small radius around one corner of
 * a large area misses it; the row's text carries the whole area. A caller's real-game check looks up near the
 * centre.</p>
 */
public final class TrackingLimitSummary {
    /** What the player's action did to the blocks whose detail was not recorded. */
    public enum Effect {
        PLACED("placed"),
        BROKEN("broken"),
        /** A replace: one break row and one place row, written all or none. */
        REPLACED("replaced");

        private final String verb;

        Effect(String verb) {
            this.verb = verb;
        }
    }

    /** What the helper did; callers may ignore it. */
    public enum Outcome {
        /** The summary row (or the replace's two rows) was handed to storage and admitted. */
        WRITTEN,
        /** Storage admitted none of the rows (not ready, or its queue was full); storage counts and warns for its own refusals. */
        STORAGE_REFUSED,
        /** No proven player: the warning only, no row. */
        NO_PROVEN_PLAYER,
        /** The trip key was already recorded: nothing written, no warning. */
        DUPLICATE,
        /** Malformed input: the warning only, no row. */
        INVALID,
        /** An internal failure (or a storage failure): contained, the warning only. */
        FAILED
    }

    /** One warning per (player, source) at most once in this many milliseconds (as the gadget's NOT_RECORDED gate). */
    static final long WARNING_INTERVAL_MILLIS = 60_000L;
    /** The trip-key backstop's size: the most recent trip keys remembered. */
    static final int MAX_RECENT_TRIPS = 256;
    /** The most (player, source) warning gates kept; the least recently used one is dropped past it. */
    static final int MAX_WARNING_GATES = 1_024;
    static final String SITE = "TrackingLimitSummary.record";

    private static final int LOG_VALUE_CHARS = 64;
    private static final Logger LOGGER = LogManager.getLogger(EventTrailIds.MOD_ID);
    /** Gates the core-path failure WARN line (no adapter key) to one a minute. */
    private static final RateLimitedDiagnosticGate CORE_FAILURE_GATE =
            new RateLimitedDiagnosticGate(WARNING_INTERVAL_MILLIS);
    private static final TrackingLimitSummary PRODUCTION = new TrackingLimitSummary(
            records -> EventTrailManager.getInstance().tryLogAll(records),
            System::currentTimeMillis,
            LOGGER::warn,
            TrackingLimitSummary::reportFailure);

    private final Predicate<List<AuditRecord>> sink;
    private final LongSupplier clock;
    private final Consumer<String> warnings;
    private final BiConsumer<AdapterKey, Throwable> failures;
    private final Map<String, Boolean> recentTrips = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_RECENT_TRIPS;
        }
    };
    private final Map<WarningKey, RateLimitedDiagnosticGate> warningGates = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<WarningKey, RateLimitedDiagnosticGate> eldest) {
            return size() > MAX_WARNING_GATES;
        }
    };
    private final LongAdder written = new LongAdder();
    private final LongAdder notWritten = new LongAdder();

    /**
     * Test seam: {@code sink} takes the rows of one trip (production: {@code EventTrailManager.tryLogAll}),
     * {@code clock} gives the row time and the warning gate's time, {@code warnings} takes each warning line and
     * {@code failures} each contained failure with the caller's adapter key (production: {@link AdapterFailSafe}).
     */
    TrackingLimitSummary(Predicate<List<AuditRecord>> sink, LongSupplier clock, Consumer<String> warnings,
                         BiConsumer<AdapterKey, Throwable> failures) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.warnings = Objects.requireNonNull(warnings, "warnings");
        this.failures = Objects.requireNonNull(failures, "failures");
    }

    /**
     * Records one tracking-limit trip: a summary row for a proven player plus one rate-limited server-log warning.
     * Never throws, never touches the world, always returns. Call it once per trip, on the server thread where the
     * proof was taken, after the limit refused, with the final count.
     *
     * @param key          the caller's adapter key, or null on a core path (failures then go to the core log: one WARN
     *                     line a minute at most, and the stack at DEBUG)
     * @param tripKey      a text naming this one trip (for example the operation's UUID as text, or the mod's own
     *                     operation id); a repeat writes nothing. Typed as text so no live object is ever held in the
     *                     backstop. Null skips the backstop
     * @param provenPlayer the player the platform proved; anything but a PLAYER with direct or immediate causality
     *                     gets the warning only
     * @param sourceLabel  a fixed label written in code, for example "Copy-Paste Gadget"
     *                     ({@link TrackingLimitText#isSourceLabel}); never an item's custom name
     * @param effect       placed, broken, or replaced (a replace writes a break row and a place row)
     * @param dimension    the dimension the blocks are in
     * @param min          the area's min corner (inclusive)
     * @param max          the area's max corner (inclusive)
     * @param count        how many blocks' detail was not recorded (at least 1); above 999,999,999 the text says
     *                     "at least 999,999,999"
     * @param exact        false when the count is a lower bound
     * @param limit        which limit stopped the record
     */
    public static Outcome record(AdapterKey key, String tripKey, ActorProvenance provenPlayer, String sourceLabel,
                                 Effect effect, ResourceLocation dimension, BlockPos min, BlockPos max, long count,
                                 boolean exact, TrackingLimitText.Limit limit) {
        return PRODUCTION.recordTrip(key, tripKey, provenPlayer, sourceLabel, effect, dimension, min, max, count,
                exact ? TrackingLimitText.Bound.EXACT : TrackingLimitText.Bound.AT_LEAST, limit);
    }

    /**
     * As {@link #record(AdapterKey, String, ActorProvenance, String, Effect, ResourceLocation, BlockPos, BlockPos,
     * long, boolean, TrackingLimitText.Limit)}, with the count's {@code bound}: exact, a lower bound ("at least") or an
     * upper bound ("up to", for example the blocks a tool queued, some of which it may skip). An upper bound above
     * {@link TrackingLimitText#MAX_COUNT} cannot be written truthfully, so it is malformed input (the warning only).
     */
    public static Outcome record(AdapterKey key, String tripKey, ActorProvenance provenPlayer, String sourceLabel,
                                 Effect effect, ResourceLocation dimension, BlockPos min, BlockPos max, long count,
                                 TrackingLimitText.Bound bound, TrackingLimitText.Limit limit) {
        return PRODUCTION.recordTrip(key, tripKey, provenPlayer, sourceLabel, effect, dimension, min, max, count,
                bound, limit);
    }

    /** Summary rows admitted by storage since this process started (a replace counts once). */
    public static long summariesWritten() {
        return PRODUCTION.written();
    }

    /** Trips with no summary row stored (no proven player, malformed input, refused or failed), since this process started. */
    public static long summariesNotWritten() {
        return PRODUCTION.notWritten();
    }

    long written() {
        return written.sum();
    }

    long notWritten() {
        return notWritten.sum();
    }

    Outcome recordTrip(AdapterKey key, String tripKey, ActorProvenance provenPlayer, String sourceLabel,
                       Effect effect, ResourceLocation dimension, BlockPos min, BlockPos max, long count,
                       boolean exact, TrackingLimitText.Limit limit) {
        return recordTrip(key, tripKey, provenPlayer, sourceLabel, effect, dimension, min, max, count,
                exact ? TrackingLimitText.Bound.EXACT : TrackingLimitText.Bound.AT_LEAST, limit);
    }

    Outcome recordTrip(AdapterKey key, String tripKey, ActorProvenance provenPlayer, String sourceLabel,
                       Effect effect, ResourceLocation dimension, BlockPos min, BlockPos max, long count,
                       TrackingLimitText.Bound bound, TrackingLimitText.Limit limit) {
        Trip trip = new Trip(provenPlayer, sourceLabel, effect, dimension, min, max, count, bound, limit);
        try {
            if (!valid(trip)) {
                notWritten.increment();
                warn(trip, "was not written (the call was malformed)");
                return Outcome.INVALID;
            }
            if (tripKey != null && !firstSighting(tripKey)) return Outcome.DUPLICATE;
            if (!provenPlayer(provenPlayer)) {
                notWritten.increment();
                warn(trip, "was not written (no proven player)");
                return Outcome.NO_PROVEN_PLAYER;
            }
            Throwable[] sinkFailure = new Throwable[1];
            Predicate<List<AuditRecord>> watched = rows -> {
                try {
                    return sink.test(rows);
                } catch (Throwable failure) {
                    // Rethrown unchanged, so the batch counts and warns for a failed sink as it does for every producer.
                    sinkFailure[0] = failure;
                    throw TrackingLimitSummary.<RuntimeException>sneaky(failure);
                }
            };
            boolean stored = ActionRecordBatch.collect(watched, batch -> {
                for (AuditRecord row : rows(trip)) batch.add(row);
            });
            if (stored) {
                written.increment();
                warn(trip, "was written");
                return Outcome.WRITTEN;
            }
            notWritten.increment();
            if (sinkFailure[0] != null) {
                warn(trip, "was not written (storage failed: "
                        + EventTrailDiagnostics.safeFailureSummary(sinkFailure[0]) + ")");
                return Outcome.FAILED;
            }
            warn(trip, "was not written (storage refused it)");
            return Outcome.STORAGE_REFUSED;
        } catch (Throwable failure) {
            return contained(key, trip, failure);
        }
    }

    /** The row or rows of one valid trip by a proven player: built in memory only, handed over by the batch. */
    private List<AuditRecord> rows(Trip trip) {
        // Above the text's largest count an exact count becomes "at least" the largest; an "up to" count never gets
        // here above it (valid refuses it: an upper bound cannot be made smaller).
        boolean capped = trip.count > TrackingLimitText.MAX_COUNT;
        TrackingLimitText.Bound bound = capped && trip.bound == TrackingLimitText.Bound.EXACT
                ? TrackingLimitText.Bound.AT_LEAST : trip.bound;
        String text = TrackingLimitText.presentation(
                capped ? TrackingLimitText.MAX_COUNT : trip.count, bound, trip.sourceLabel, trip.limit,
                trip.min.getX(), trip.min.getY(), trip.min.getZ(), trip.max.getX(), trip.max.getY(), trip.max.getZ());
        BlockPos centre = new BlockPos(
                centre(trip.min.getX(), trip.max.getX()),
                centre(trip.min.getY(), trip.max.getY()),
                centre(trip.min.getZ(), trip.max.getZ()));
        long timestamp = clock.getAsLong();
        BlockEffectPayload payload = BlockEffectPayloadAdapter.from(trip.player, TrackingLimitText.TECHNICAL_IDENTITY,
                text, BlockEntityEvidence.absent(), BlockEffectTruncation.TRACKING_LIMIT,
                BlockEffectPayload.SubjectKind.OPERATION);
        AuditEvidence.Block evidence =
                new AuditEvidence.Block(BlockEffectPayloadCodec.CURRENT_VERSION, BlockEffectPayloadCodec.encode(payload));
        AuditLocation location = new AuditLocation(trip.dimension, centre);
        AuditSubject subject = new AuditSubject(AuditSubject.Kind.OPERATION, TrackingLimitText.TECHNICAL_IDENTITY, text);
        List<AuditAction> actions = switch (trip.effect) {
            case PLACED -> List.of(AuditAction.BLOCK_PLACE);
            case BROKEN -> List.of(AuditAction.BLOCK_BREAK);
            // A replace is written the way a normal replace is: the break, then the place.
            case REPLACED -> List.of(AuditAction.BLOCK_BREAK, AuditAction.BLOCK_PLACE);
        };
        return actions.stream()
                .map(action -> AuditRecord.captureAt(timestamp, action, ActorAttributionAdapter.indexedActor(trip.player),
                        location, subject, evidence))
                .toList();
    }

    /** floor((min + max) / 2) without overflow; it lies between min and max, so it fits an int. */
    static int centre(int min, int max) {
        return (int) Math.floorDiv((long) min + (long) max, 2L);
    }

    private static boolean valid(Trip trip) {
        return trip.effect != null && trip.dimension != null && trip.min != null && trip.max != null
                && trip.limit != null && trip.bound != null && trip.count >= 1L
                && ((trip.bound != TrackingLimitText.Bound.UP_TO && trip.bound != TrackingLimitText.Bound.ABOUT)
                        || trip.count <= TrackingLimitText.MAX_COUNT)
                && TrackingLimitText.isSourceLabel(trip.sourceLabel)
                && trip.min.getX() <= trip.max.getX() && trip.min.getY() <= trip.max.getY()
                && trip.min.getZ() <= trip.max.getZ();
    }

    private static boolean provenPlayer(ActorProvenance actor) {
        return actor != null && actor.actorKind() == ActorProvenance.ActorKind.PLAYER && actor.playerId() != null
                && (actor.causality() == ActorProvenance.Causality.DIRECT
                || actor.causality() == ActorProvenance.Causality.IMMEDIATE_SECONDARY);
    }

    private boolean firstSighting(String tripKey) {
        synchronized (recentTrips) {
            return recentTrips.put(tripKey, Boolean.TRUE) == null;
        }
    }

    private Outcome contained(AdapterKey key, Trip trip, Throwable failure) {
        try {
            notWritten.increment();
        } catch (Throwable ignored) {
            // Counting must never turn a contained failure into a throw.
        }
        try {
            failures.accept(key, failure);
        } catch (Throwable ignored) {
            // The failure report must never throw into the caller.
        }
        // At the edge of the stack or of memory nothing more is allocated here (as AdapterFailSafe.report).
        if (!(failure instanceof StackOverflowError) && !(failure instanceof OutOfMemoryError)) {
            warn(trip, "was not written (internal error: " + safeSummary(failure) + ")");
        }
        return Outcome.FAILED;
    }

    private static String safeSummary(Throwable failure) {
        try {
            return EventTrailDiagnostics.safeFailureSummary(failure);
        } catch (Throwable ignored) {
            return "exception=unknown";
        }
    }

    /** The one warning of a trip, rate-limited per (player, source); never throws. */
    private void warn(Trip trip, String rowOutcome) {
        try {
            Optional<RateLimitedDiagnosticGate.Emission> emission = gate(trip).acquire(Math.max(0L, clock.getAsLong()));
            if (emission.isEmpty()) return;
            long heldBack = emission.get().suppressedSinceLastEmission();
            warnings.accept(describe(trip) + "; a summary row " + rowOutcome + "."
                    + (heldBack == 0L ? "" : " " + heldBack + " more since the last warning."));
        } catch (Throwable ignored) {
            // A warning must never change what the helper returns.
        }
    }

    private RateLimitedDiagnosticGate gate(Trip trip) {
        UUID player = trip.player == null ? null : trip.player.playerId();
        WarningKey key = new WarningKey(player, value(trip.sourceLabel));
        synchronized (warningGates) {
            return warningGates.computeIfAbsent(key, ignored -> new RateLimitedDiagnosticGate(WARNING_INTERVAL_MILLIS));
        }
    }

    /** The warning's facts, each value sanitized for one log line; null parts read "unknown". */
    private static String describe(Trip trip) {
        String player = trip.player == null ? "no proven player"
                : provenPlayer(trip.player) ? value(trip.player.displayName())
                : value(trip.player.displayName()) + " (not a proven player)";
        String blocks = (trip.bound == null ? "" : trip.bound.prefix()) + ExplosionPartText.grouped(trip.count)
                + (trip.count == 1L ? " block " : " blocks ");
        String effect = trip.effect == null ? "affected" : trip.effect.verb;
        return "EventTrail did not record block-by-block detail for " + player + ": " + blocks + effect
                + " with " + value(trip.sourceLabel)
                + " in " + (trip.dimension == null ? "unknown" : value(trip.dimension.toString()))
                + " from " + corner(trip.min) + " to " + corner(trip.max)
                + " (" + (trip.limit == null ? "unknown limit" : trip.limit.phrase()) + ")";
    }

    private static String corner(BlockPos position) {
        return position == null ? "unknown" : position.getX() + " " + position.getY() + " " + position.getZ();
    }

    private static String value(String text) {
        return EventTrailDiagnostics.sanitizeLogValue(text, LOG_VALUE_CHARS);
    }

    /** Production failure report: the adapter's fail-safe when a key is named, else {@link #reportCoreFailure}. */
    private static void reportFailure(AdapterKey key, Throwable failure) {
        if (key != null) {
            AdapterFailSafe.report(key, SITE, failure);
            return;
        }
        reportCoreFailure(CORE_FAILURE_GATE, System.currentTimeMillis(), failure, LOGGER::warn, LOGGER::debug);
    }

    /**
     * A contained failure on a core path (no adapter key): the stack at DEBUG, and one WARN line a minute at most
     * (the DEBUG line alone is easy to miss), saying how many were held back since the last one. A
     * {@link StackOverflowError} or {@link OutOfMemoryError} writes nothing: nothing more is allocated at the edge of
     * the stack or of memory, and the trip is still counted as not written. Never throws.
     */
    static void reportCoreFailure(RateLimitedDiagnosticGate gate, long nowMillis, Throwable failure,
                                  Consumer<String> warnings, BiConsumer<String, Throwable> debug) {
        if (failure instanceof StackOverflowError || failure instanceof OutOfMemoryError) return;
        try {
            debug.accept("EventTrail tracking-limit summary failed on a core path", failure);
        } catch (Throwable ignored) {
            // The DEBUG line must never stop the WARN line or throw into the caller.
        }
        try {
            Optional<RateLimitedDiagnosticGate.Emission> emission = gate.acquire(Math.max(0L, nowMillis));
            if (emission.isEmpty()) return;
            long heldBack = emission.get().suppressedSinceLastEmission();
            warnings.accept("EventTrail tracking-limit summary failed on a core path (" + safeSummary(failure)
                    + "); that trip's summary row was not written."
                    + (heldBack == 0L ? "" : " " + heldBack + " more since the last warning."));
        } catch (Throwable ignored) {
            // A warning must never throw into the caller.
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable failure) throws T {
        throw (T) failure;
    }

    private record WarningKey(UUID player, String source) {
    }

    private record Trip(ActorProvenance player, String sourceLabel, Effect effect, ResourceLocation dimension,
                        BlockPos min, BlockPos max, long count, TrackingLimitText.Bound bound,
                        TrackingLimitText.Limit limit) {
    }
}
