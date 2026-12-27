package io.github.betapetey.eventtrail.core;

import io.github.betapetey.eventtrail.storage.EntryStore;
import io.github.betapetey.eventtrail.storage.RetentionPace;
import io.github.betapetey.eventtrail.storage.RetentionResult;
import io.github.betapetey.eventtrail.storage.TableShrink;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One lifecycle-owned retention worker, with cooperative player-priority idle admission. While players are online
 * the same worker deletes expired rows at {@link RetentionPace#GENTLE}; operator purge and shrink requests run on
 * it too, one at a time. The server thread only publishes activity and submits: it never runs SQL or waits.
 * At retention.days = 0 the worker runs no retention pass at all, only those operator requests.
 */
public final class EventTrailMaintenance {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    static final int MAINTENANCE_WORKERS = 1;
    static final int MAINTENANCE_QUEUE_CAPACITY = 1;
    static final long IDLE_GRACE_NANOS = TimeUnit.MINUTES.toNanos(5);
    static final long IDLE_RECHECK_NANOS = TimeUnit.MINUTES.toNanos(30);
    /** While players are online and expired rows may remain: the gap between two gentle passes. */
    static final long BUSY_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    enum PassKind { STARTUP, IDLE, BUSY, COMMAND }

    /** How an operator request was taken. */
    public enum Admission { QUEUED, BUSY, UNAVAILABLE }
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 2L;
    private static final AtomicInteger THREAD_ID = new AtomicInteger();
    private static final Object LIFECYCLE_LOCK = new Object();

    private static Lifecycle current;
    // At most one predecessor can still own a worker. Pending successor lifetimes allocate no worker.
    private static ThreadPoolExecutor retiredExecutor;
    private static long lifecycleGeneration;
    private static volatile String lastWorkerThreadName;

    private EventTrailMaintenance() {}

    public static boolean start(EntryStore storage, int retentionDays) {
        return start(storage, retentionDays, false, 0);
    }

    /** Initial player activity is installed before the startup worker can admit its first batch. */
    public static boolean start(EntryStore storage, int retentionDays, boolean fullyStarted, int recognizedHumanPlayers) {
        return start(storage, retentionDays, fullyStarted, recognizedHumanPlayers,
                System::nanoTime, System::currentTimeMillis);
    }

    static boolean start(EntryStore storage, int retentionDays, boolean fullyStarted, int recognizedHumanPlayers,
                         LongSupplier nanoClock, LongSupplier wallClock) {
        if (recognizedHumanPlayers < 0) throw new IllegalArgumentException("Recognized human count must not be negative");
        Objects.requireNonNull(nanoClock, "nanoClock");
        Objects.requireNonNull(wallClock, "wallClock");
        // retention.days = 0 (keep forever): the worker runs operator requests only, never a retention pass.
        if (storage == null || retentionDays < 0 || !storage.isReady()) return false;
        synchronized (LIFECYCLE_LOCK) {
            if (current != null) return false;
            reapRetiredLocked();
            Lifecycle created = new Lifecycle(++lifecycleGeneration, storage, retentionDays,
                    fullyStarted, recognizedHumanPlayers, nanoClock, wallClock);
            current = created;
            tryStartPendingLocked(created);
            return true;
        }
    }

    /** Capture once after start; the handle cannot publish into a successor generation. */
    public static Activity activity() {
        synchronized (LIFECYCLE_LOCK) {
            return current == null ? null : new Activity(current.generation);
        }
    }

    /** Cached facts only, bound to the storage instance selected by the caller's current runtime view. */
    public static RetentionSnapshot retentionSnapshot(EntryStore expectedStorage, int configuredDays) {
        if (configuredDays < 0) throw new IllegalArgumentException("Negative configured retention days");
        synchronized (LIFECYCLE_LOCK) {
            Lifecycle lifecycle = current;
            if (lifecycle == null || lifecycle.storage != expectedStorage) {
                return new RetentionSnapshot(configuredDays, lifecycleGeneration, false, false, null, null, null);
            }
            boolean observed = lifecycle.lastOutcome != null;
            return new RetentionSnapshot(configuredDays, lifecycle.generation, true, lifecycle.passInFlight,
                    observed ? lifecycle.lastCutoffTimestamp : null,
                    observed ? new RetentionResult(lifecycle.lastDeletedCount, lifecycle.lastOutcome) : null,
                    observed ? lifecycle.lastRetentionCompletedAtMillis : null);
        }
    }

    /** A null result/cutoff/time trio means no pass observed, never a successful zero-row pass. */
    public record RetentionSnapshot(int configuredDays, long generation, boolean lifecycleActive, boolean passInFlight,
                                    Long lastCutoffTimestamp, RetentionResult lastResult, Long completedAtMillis) {
        public RetentionSnapshot {
            if (configuredDays < 0 || (lastResult == null) != (lastCutoffTimestamp == null)
                    || (lastResult == null) != (completedAtMillis == null)
                    || completedAtMillis != null && completedAtMillis < 0L) {
                throw new IllegalArgumentException("Inconsistent retention snapshot");
            }
        }
    }

    /** Main-thread activity publication and a constant-time due-work check; neither performs storage I/O. */
    public static final class Activity {
        private final long generation;

        private Activity(long generation) { this.generation = generation; }

        public void update(boolean fullyStarted, int recognizedHumanPlayers) {
            if (recognizedHumanPlayers < 0) throw new IllegalArgumentException("Recognized human count must not be negative");
            synchronized (LIFECYCLE_LOCK) {
                Lifecycle lifecycle = current;
                if (lifecycle == null || lifecycle.generation != generation) return;
                if (lifecycle.recognizedHumanPlayers != recognizedHumanPlayers) lifecycle.activityEpoch++;
                if (lifecycle.fullyStarted && !fullyStarted) lifecycle.activityEpoch++;
                lifecycle.recognizedHumanPlayers = recognizedHumanPlayers;
                lifecycle.fullyStarted = fullyStarted;
                if (!fullyStarted || recognizedHumanPlayers > 0) lifecycle.graceArmed = false;
                armGraceLocked(lifecycle);
            }
        }

        public void tick() {
            synchronized (LIFECYCLE_LOCK) {
                Lifecycle lifecycle = current;
                if (lifecycle == null || lifecycle.generation != generation) return;
                reapRetiredLocked();
                if (!lifecycle.startupDispatched) {
                    tryStartPendingLocked(lifecycle);
                    return;
                }
                // Constant time: the remaining checks read fields only; any work goes to the worker.
                armGraceLocked(lifecycle);
                if (lifecycle.passInFlight) return;
                if (lifecycle.pendingCommand != null) {
                    submitCommandLocked(lifecycle);
                    return;
                }
                if (busyEligibleLocked(lifecycle)) {
                    submitLocked(lifecycle, PassKind.BUSY);
                    return;
                }
                if (!idleEligibleLocked(lifecycle)) return;
                long now = lifecycle.nanoClock.getAsLong();
                if (lifecycle.recheckArmed && now - lifecycle.recheckDueNanos < 0L) return;
                submitLocked(lifecycle, PassKind.IDLE);
            }
        }
    }

    // ---- operator requests (purge and shrink commands) --------------------------------------------------------------

    /** One operator request; {@code done} runs on the retention worker once, with the outcome. */
    private record Command(Kind kind, int days, TableShrink.Plan confirmed, Consumer<Object> done) {
        enum Kind { PURGE, PLAN_SHRINK, SHRINK }
    }

    /** The cleanup now, for history older than {@code days}; at the gentle pace while players are online. */
    public static Admission requestPurge(EntryStore expectedStorage, int days, Consumer<RetentionResult> done) {
        if (days <= 0) throw new IllegalArgumentException("Purge days must be positive");
        Objects.requireNonNull(done, "done");
        return request(expectedStorage, new Command(Command.Kind.PURGE, days, null, result -> done.accept((RetentionResult) result)));
    }

    /** Measures what a shrink needs; nothing is changed. */
    public static Admission requestShrinkPlan(EntryStore expectedStorage, Consumer<TableShrink.Plan> done) {
        Objects.requireNonNull(done, "done");
        return request(expectedStorage, new Command(Command.Kind.PLAN_SHRINK, 0, null, plan -> done.accept((TableShrink.Plan) plan)));
    }

    /** Runs a confirmed shrink; the storage measures again first and refuses when the space no longer fits. */
    public static Admission requestShrink(EntryStore expectedStorage, TableShrink.Plan confirmed,
                                          Consumer<TableShrink.Result> done) {
        Objects.requireNonNull(confirmed, "confirmed");
        Objects.requireNonNull(done, "done");
        return request(expectedStorage, new Command(Command.Kind.SHRINK, 0, confirmed, result -> done.accept((TableShrink.Result) result)));
    }

    /** The running lifecycle's generation, or -1 with none; a confirm from an older generation is void. */
    public static long lifecycleGenerationOrNone() {
        synchronized (LIFECYCLE_LOCK) {
            return current == null ? -1L : current.generation;
        }
    }

    /** True while an operator request waits or runs (status and command replies only). */
    public static boolean operatorRequestPending() {
        synchronized (LIFECYCLE_LOCK) {
            Lifecycle lifecycle = current;
            return lifecycle != null && (lifecycle.pendingCommand != null || lifecycle.commandInFlight);
        }
    }

    /** Constant time, no I/O: the request waits in one field and the next tick or the free worker starts it. */
    private static Admission request(EntryStore expectedStorage, Command command) {
        synchronized (LIFECYCLE_LOCK) {
            Lifecycle lifecycle = current;
            if (lifecycle == null || lifecycle.storage != expectedStorage) return Admission.UNAVAILABLE;
            if (lifecycle.pendingCommand != null || lifecycle.commandInFlight) return Admission.BUSY;
            lifecycle.pendingCommand = command;
            if (lifecycle.startupDispatched && !lifecycle.passInFlight) submitCommandLocked(lifecycle);
            return Admission.QUEUED;
        }
    }

    private static void submitCommandLocked(Lifecycle lifecycle) {
        if (lifecycle != current || lifecycle.passInFlight || lifecycle.pendingCommand == null) return;
        Command command = lifecycle.pendingCommand;
        lifecycle.pendingCommand = null;
        lifecycle.commandInFlight = true;
        lifecycle.passInFlight = true;
        lifecycle.taskCompleted = false;
        long epoch = lifecycle.activityEpoch;
        lifecycle.activeTask = lifecycle.executor.submit(() -> runPass(lifecycle, epoch, PassKind.COMMAND, command));
    }

    private static void tryStartPendingLocked(Lifecycle lifecycle) {
        if (lifecycle != current || lifecycle.startupDispatched || retiredExecutor != null) return;
        lifecycle.executor = new ThreadPoolExecutor(MAINTENANCE_WORKERS, MAINTENANCE_WORKERS, 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(MAINTENANCE_QUEUE_CAPACITY),
                maintenanceThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        lifecycle.startupDispatched = true;
        submitLocked(lifecycle, PassKind.STARTUP);
    }

    /** Startup, idle and busy retention passes; none at retention.days = 0, where only operator requests run. */
    private static void submitLocked(Lifecycle lifecycle, PassKind kind) {
        if (lifecycle != current || lifecycle.passInFlight || lifecycle.retentionDays <= 0) return;
        lifecycle.passInFlight = true;
        lifecycle.taskCompleted = false;
        long epoch = lifecycle.activityEpoch;
        lifecycle.activeTask = lifecycle.executor.submit(() -> runPass(lifecycle, epoch, kind, null));
    }

    private static boolean busyEligibleLocked(Lifecycle lifecycle) {
        return lifecycle.startupSettled && lifecycle.fullyStarted && lifecycle.recognizedHumanPlayers > 0
                && lifecycle.busyArmed && lifecycle.nanoClock.getAsLong() - lifecycle.busyDueNanos >= 0L;
    }

    /** A busy pass continues only while players are online; a stop or a not-started server withdraws it. */
    private static boolean mayStartBusyBatch(Lifecycle lifecycle) {
        synchronized (LIFECYCLE_LOCK) {
            return current == lifecycle && lifecycle.fullyStarted && lifecycle.recognizedHumanPlayers > 0;
        }
    }

    /** The pace for the next part of a purge: gentle while anyone is online. */
    private static RetentionPace purgePaceLocked(Lifecycle lifecycle) {
        return lifecycle.recognizedHumanPlayers > 0 ? RetentionPace.GENTLE : RetentionPace.STANDARD;
    }

    private static void armGraceLocked(Lifecycle lifecycle) {
        if (lifecycle.startupSettled && lifecycle.fullyStarted && lifecycle.recognizedHumanPlayers == 0
                && !lifecycle.graceArmed) {
            lifecycle.graceArmed = true;
            lifecycle.idleGraceDueNanos = lifecycle.nanoClock.getAsLong() + IDLE_GRACE_NANOS;
        }
    }

    private static boolean idleEligibleLocked(Lifecycle lifecycle) {
        return lifecycle.startupSettled && lifecycle.fullyStarted && lifecycle.recognizedHumanPlayers == 0
                && lifecycle.graceArmed && lifecycle.nanoClock.getAsLong() - lifecycle.idleGraceDueNanos >= 0L;
    }

    private static boolean mayStartBatch(Lifecycle lifecycle, long epoch, boolean idle) {
        synchronized (LIFECYCLE_LOCK) {
            return current == lifecycle && lifecycle.activityEpoch == epoch && lifecycle.recognizedHumanPlayers == 0
                    && (!idle || idleEligibleLocked(lifecycle));
        }
    }

    /** Shutdown may interrupt; a player join only revokes admission and never interrupts current native SQL. */
    public static void stop() {
        ThreadPoolExecutor stoppingExecutor;
        Future<?> stoppingTask;
        synchronized (LIFECYCLE_LOCK) {
            Lifecycle stopping = current;
            if (stopping == null) return;
            current = null;
            lifecycleGeneration++;
            stopping.activityEpoch++;
            stopping.graceArmed = false;
            stoppingExecutor = stopping.executor;
            stoppingTask = stopping.activeTask;
            // A pending successor has no executor; do not discard its still-live predecessor guard.
            if (stoppingExecutor != null) retiredExecutor = stoppingExecutor;
        }
        if (stoppingTask != null) stoppingTask.cancel(true);
        if (stoppingExecutor == null) return;
        stoppingExecutor.shutdownNow();
        try {
            if (!stoppingExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.warn("EventTrail maintenance worker did not terminate within {} seconds; successor retention waits for actual termination",
                        SHUTDOWN_TIMEOUT_SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Interrupted while waiting for EventTrail maintenance to stop");
        }
        synchronized (LIFECYCLE_LOCK) { reapRetiredLocked(); }
    }

    private static void reapRetiredLocked() {
        if (retiredExecutor != null && retiredExecutor.isTerminated()) retiredExecutor = null;
    }

    private static void runPass(Lifecycle lifecycle, long epoch, PassKind kind, Command command) {
        lastWorkerThreadName = Thread.currentThread().getName();
        boolean idle = kind == PassKind.IDLE;
        long cutoff = 0L;
        RetentionResult result = new RetentionResult(0L, RetentionResult.Outcome.FAILED);
        // A measure or a shrink deletes nothing: it reports no retention result and keeps the last one.
        boolean retentionPass = command == null || command.kind() == Command.Kind.PURGE;
        // Set before the work, so even an Error that escapes it leaves the operator a reply.
        Object commandOutcome = failedOutcome(command, result);
        try {
            if (command != null && command.kind() == Command.Kind.PLAN_SHRINK) {
                commandOutcome = lifecycle.storage.planShrink();
            } else if (command != null && command.kind() == Command.Kind.SHRINK) {
                commandOutcome = lifecycle.storage.shrink(command.confirmed());
            } else if (command != null) {
                cutoff = limitBefore(command.days(), lifecycle.wallClock.getAsLong());
                LOGGER.info("EventTrail is starting the purge that was confirmed at the server console or over RCON. "
                        + "It deletes entries older than {}.", inDays(command.days()));
                result = purge(lifecycle, cutoff);
                commandOutcome = result;
                logRunEnded(lifecycle, result, true);
            } else {
                long now = lifecycle.wallClock.getAsLong();
                cutoff = automaticLimit(lifecycle.retentionDays, now);
                // A skipped pass deletes nothing and is recorded as a failed pass, so status shows it as not run.
                // A console or RCON purge is not checked and stays the way to delete old history on purpose.
                // First what needs no stored time: a paused run, and a clock that jumped while running.
                if (!clockStopsAutomaticPass(lifecycle, kind, now, cutoff, java.util.OptionalLong.empty())) {
                    LOGGER.info("EventTrail is starting a limited {} clean-up of entries older than {}.",
                            kind.name().toLowerCase(java.util.Locale.ROOT), inDays(lifecycle.retentionDays));
                    BooleanSupplier admission = kind == PassKind.BUSY ? () -> mayStartBusyBatch(lifecycle)
                            : () -> mayStartBatch(lifecycle, epoch, idle);
                    StoredTimeCheck check = new StoredTimeCheck(lifecycle, kind, cutoff);
                    result = Objects.requireNonNull(lifecycle.storage.deleteExpiredIfAllowed(cutoff, admission,
                            kind == PassKind.BUSY ? RetentionPace.GENTLE : RetentionPace.STANDARD, check), "retention result");
                    if (!check.stopped) logRunEnded(lifecycle, result, false);
                }
            }
        } catch (RuntimeException failure) {
            LOGGER.error("EventTrail retention maintenance failed for lifecycle {}; cleanup remains eligible for a later idle check ({}).",
                    lifecycle.generation, EventTrailDiagnostics.safeFailureSummary(failure));
            commandOutcome = failedOutcome(command, result);
        } finally {
            try {
                boolean stillCurrent;
                synchronized (LIFECYCLE_LOCK) {
                    stillCurrent = current == lifecycle;
                    if (stillCurrent && retentionPass) {
                        lifecycle.lastOutcome = result.outcome();
                        lifecycle.lastDeletedCount = result.deletedCount();
                        lifecycle.lastCutoffTimestamp = cutoff;
                        lifecycle.lastRetentionCompletedAtMillis = Math.max(0L, lifecycle.wallClock.getAsLong());
                    }
                }
                if (stillCurrent && retentionPass) {
                    try {
                        // Separate observation/result boundary. Startup is never idle-admitted, even if empty.
                        // The current maintenance body remains owned/in-flight until this call settles.
                        lifecycle.storage.afterRetentionMaintenance(cutoff, result,
                                () -> mayStartBatch(lifecycle, epoch, true));
                    } catch (RuntimeException observationFailure) {
                        LOGGER.warn("EventTrail maintenance observation failed separately from retention lifecycle {} ({}).",
                                lifecycle.generation, EventTrailDiagnostics.safeFailureSummary(observationFailure));
                    }
                }
            } finally {
                synchronized (LIFECYCLE_LOCK) {
                    // Old completions report their own outcome but cannot arm or modify a successor.
                    if (current == lifecycle) {
                        lifecycle.passInFlight = false;
                        lifecycle.commandInFlight = false;
                        lifecycle.taskCompleted = true;
                        lifecycle.activeTask = null;
                        lifecycle.completedPasses++;
                        if (retentionPass) {
                            // Rows may remain after a budget or a yield: the next gentle pass comes soon.
                            boolean rowsMayRemain = result.outcome() == RetentionResult.Outcome.BUDGET_EXHAUSTED
                                    || result.outcome() == RetentionResult.Outcome.YIELDED;
                            lifecycle.busyArmed = true;
                            lifecycle.busyDueNanos = lifecycle.nanoClock.getAsLong()
                                    + (rowsMayRemain ? BUSY_INTERVAL_NANOS : IDLE_RECHECK_NANOS);
                        }
                        if (kind == PassKind.BUSY) {
                            lifecycle.completedBusyPasses++;
                        } else if (kind == PassKind.COMMAND) {
                            lifecycle.completedCommandPasses++;
                            if (retentionPass && result.outcome() == RetentionResult.Outcome.EXHAUSTED
                                    && lifecycle.clockSkipLatched) {
                                // A finished console or RCON purge, even one that deleted nothing, ends a clock pause; the
                                // jump check then counts from now. With no pause latched the baseline stays, so a
                                // jump during a long purge is still caught by the next automatic pass.
                                lifecycle.clockSkipLatched = false;
                                lifecycle.wallAtStart = lifecycle.wallClock.getAsLong();
                                lifecycle.nanoAtStart = lifecycle.nanoClock.getAsLong();
                            }
                        } else if (!idle) {
                            lifecycle.startupSettled = true;
                        } else {
                            lifecycle.completedIdlePasses++;
                            if (result.outcome() == RetentionResult.Outcome.EXHAUSTED
                                    || result.outcome() == RetentionResult.Outcome.FAILED
                                    || result.outcome() == RetentionResult.Outcome.INTERRUPTED) {
                                lifecycle.recheckArmed = true;
                                lifecycle.recheckDueNanos = lifecycle.nanoClock.getAsLong() + IDLE_RECHECK_NANOS;
                            } else {
                                lifecycle.recheckArmed = false;
                            }
                        }
                        armGraceLocked(lifecycle);
                    }
                }
                // After the bookkeeping, so a follow-up request (shrink after purge) finds the worker free.
                if (command != null) {
                    try {
                        command.done().accept(commandOutcome);
                    } catch (RuntimeException replyFailure) {
                        LOGGER.warn("EventTrail could not deliver an operator maintenance reply ({}).",
                                EventTrailDiagnostics.safeFailureSummary(replyFailure));
                    }
                }
            }
        }
    }

    /**
     * Entries older than this moment go. A day is always 24 hours: a calendar or a time zone would make some shorter.
     */
    static long limitBefore(int days, long nowMillis) {
        return nowMillis - TimeUnit.DAYS.toMillis(days);
    }

    /**
     * The limit for an automatic run. 0 means "keep everything", but the formula would turn it into "now" and delete
     * the whole log. No run gets this far with 0; this second lock stays even so.
     */
    static long automaticLimit(int retentionDays, long nowMillis) {
        if (retentionDays <= 0) {
            throw new IllegalStateException(
                    "No automatic clean-up may run with retention.days=" + retentionDays);
        }
        return limitBefore(retentionDays, nowMillis);
    }

    private static String inDays(int days) {
        return days == 1 ? "1 day" : days + " days";
    }

    /**
     * True when this automatic pass must be skipped. A skip latches: every later automatic pass of this run is
     * skipped too, until a purge run from the server console or RCON finishes (even one that deletes nothing); a
     * restart starts unpaused.
     * Each reason is warned once per run; repeats log at INFO.
     */
    private static boolean clockStopsAutomaticPass(Lifecycle lifecycle, PassKind kind, long now, long cutoff,
                                                   java.util.OptionalLong newest) {
        return clockStopsAutomaticPass(lifecycle, kind, now, cutoff, newest, false);
    }

    /** @param begun whether this pass may have deleted something already, in an earlier batch */
    private static boolean clockStopsAutomaticPass(Lifecycle lifecycle, PassKind kind, long now, long cutoff,
                                                   java.util.OptionalLong newest, boolean begun) {
        String pass = kind.name().toLowerCase(java.util.Locale.ROOT);
        String unsafe;
        String behind = null;
        boolean warn;
        synchronized (LIFECYCLE_LOCK) {
            if (lifecycle.clockSkipLatched) {
                unsafe = "the server clock looked wrong earlier in this run";
                warn = false;
            } else {
                String jump = clockJump(now - lifecycle.wallAtStart,
                        lifecycle.nanoClock.getAsLong() - lifecycle.nanoAtStart);
                unsafe = jump != null ? jump : clockCheck(now, cutoff, newest);
                if (unsafe == null) behind = clockBehind(now, newest);
                if (unsafe == null && behind == null) return false;
                if (unsafe != null) lifecycle.clockSkipLatched = true;
                warn = lifecycle.clockWarnings.add(jump != null ? "jump" : unsafe != null ? "all" : "behind");
            }
        }
        org.apache.logging.log4j.Level level = warn ? org.apache.logging.log4j.Level.WARN
                : org.apache.logging.log4j.Level.INFO;
        if (unsafe == null) {
            LOGGER.log(level, "EventTrail found {}. The automatic {} history cleanup still runs: on this clock it can "
                    + "only delete less than it should. Check the server clock.", behind, pass);
            return false;
        }
        LOGGER.log(level, "EventTrail " + (begun ? "stopped" : "skipped") + " its automatic {} history cleanup "
                + "(retention.days={}): {}. " + (begun ? "Nothing more was " : "Nothing was ") + "deleted. Automatic cleanup stays paused until a /eventtrail purge run from the server console or "
                + "RCON finishes, even one that deletes nothing, or the server restarts. Fix the server clock before "
                + "any purge or restart: "
                + "on a wrong clock, either can delete history that should be kept.", pass, lifecycle.retentionDays,
                unsafe);
        return true;
    }

    /**
     * The clock check against the newest stored time, which the storage reads where it deletes and hands in here. The
     * clock is read after it, so a row stored while the read waits cannot look newer than "now". Later batches of the
     * same pass are checked too, but only a stop is logged again.
     */
    private static final class StoredTimeCheck implements java.util.function.Predicate<java.util.OptionalLong> {
        private final Lifecycle lifecycle;
        private final PassKind kind;
        private final long cutoff;
        private boolean asked;
        private boolean stopped;

        private StoredTimeCheck(Lifecycle lifecycle, PassKind kind, long cutoff) {
            this.lifecycle = lifecycle;
            this.kind = kind;
            this.cutoff = cutoff;
        }

        @Override
        public boolean test(java.util.OptionalLong newest) {
            long now = lifecycle.wallClock.getAsLong();
            if (asked && clockCheck(now, cutoff, newest) == null) return true;
            boolean begun = asked;
            asked = true;
            stopped = clockStopsAutomaticPass(lifecycle, kind, now, cutoff, newest, begun);
            return !stopped;
        }
    }

    /** More than this between wall-clock time and monotonic time since start is a clock jump while running. */
    static final long CLOCK_JUMP_LIMIT_MILLIS = TimeUnit.DAYS.toMillis(1);

    /**
     * Why an automatic pass must not run because the wall clock moved forward against the monotonic clock since
     * this run started, or null. A clock that moved back only moves the cutoff earlier, so it can delete less only.
     */
    static String clockJump(long wallElapsedMillis, long monotonicElapsedNanos) {
        long ahead = wallElapsedMillis - TimeUnit.NANOSECONDS.toMillis(monotonicElapsedNanos);
        if (ahead <= CLOCK_JUMP_LIMIT_MILLIS) return null;
        return "the server clock jumped forward by about " + TimeUnit.MILLISECONDS.toHours(ahead)
                + " hours while the server was running";
    }

    /**
     * Why an automatic pass must not run on this clock, or null when it may. {@code newest} is the newest stored
     * action time among the rows the pass can delete. A cutoff after it would delete every row, which a clock
     * jumped forward by more than retention.days would do. With no stored row there is nothing to protect.
     */
    static String clockCheck(long nowMillis, long cutoffMillis, java.util.OptionalLong newest) {
        Objects.requireNonNull(newest, "newest");
        if (newest.isEmpty()) return null;
        long newestMillis = newest.getAsLong();
        if (newestMillis < cutoffMillis) {
            return "it would delete every stored action of this server: the newest ("
                    + java.time.Instant.ofEpochMilli(newestMillis) + ") is older than the cutoff ("
                    + java.time.Instant.ofEpochMilli(cutoffMillis) + "), so the clock may have jumped forward";
        }
        return null;
    }

    /**
     * A clock earlier than the newest stored action, or null. It has gone back, or the rows were stored while it
     * was ahead. The pass still runs: its cutoff is earlier than a correct clock's, so it can only delete less.
     */
    static String clockBehind(long nowMillis, java.util.OptionalLong newest) {
        Objects.requireNonNull(newest, "newest");
        if (newest.isEmpty() || nowMillis >= newest.getAsLong()) return null;
        return "the server clock (" + java.time.Instant.ofEpochMilli(nowMillis)
                + ") is earlier than the newest stored action (" + java.time.Instant.ofEpochMilli(newest.getAsLong()) + ")";
    }

    /** The reply to an operator request whose work failed unexpectedly; null for a retention pass. */
    private static Object failedOutcome(Command command, RetentionResult result) {
        if (command == null) return null;
        return switch (command.kind()) {
            case PLAN_SHRINK -> TableShrink.Plan.refuse(TableShrink.Backend.UNSUPPORTED,
                    "the measure failed unexpectedly; see the server log");
            case SHRINK -> TableShrink.Result.notRun("the shrink failed unexpectedly");
            case PURGE -> result;
        };
    }

    /**
     * The confirmed purge: bounded parts until no expired row is left. Each part takes the gentle pace while
     * players are online; a standard part yields at a join and the next part continues gently. Only a stop ends it.
     */
    private static RetentionResult purge(Lifecycle lifecycle, long cutoff) {
        long deleted = 0L;
        while (true) {
            RetentionPace pace;
            synchronized (LIFECYCLE_LOCK) {
                if (current != lifecycle) return new RetentionResult(deleted, RetentionResult.Outcome.INTERRUPTED);
                pace = purgePaceLocked(lifecycle);
            }
            boolean gentle = pace == RetentionPace.GENTLE;
            RetentionResult part = Objects.requireNonNull(lifecycle.storage.deleteExpiredInSmallParts(cutoff,
                    () -> mayContinuePurge(lifecycle, gentle), pace), "purge result");
            deleted += part.deletedCount();
            boolean continues = part.outcome() == RetentionResult.Outcome.BUDGET_EXHAUSTED
                    || part.outcome() == RetentionResult.Outcome.YIELDED;
            if (!continues || Thread.currentThread().isInterrupted()) {
                return new RetentionResult(deleted, part.outcome() == RetentionResult.Outcome.YIELDED
                        ? RetentionResult.Outcome.INTERRUPTED : part.outcome());
            }
        }
    }

    private static boolean mayContinuePurge(Lifecycle lifecycle, boolean gentle) {
        synchronized (LIFECYCLE_LOCK) {
            return current == lifecycle && (gentle || lifecycle.recognizedHumanPlayers == 0);
        }
    }

    /** One line about a run that has ended. */
    private static void logRunEnded(Lifecycle lifecycle, RetentionResult result, boolean purge) {
        boolean stillCurrent;
        synchronized (LIFECYCLE_LOCK) {
            stillCurrent = current == lifecycle;
        }
        // Without the lock from here on: a slow log must not hold up the server's thread.
        if (!stillCurrent) {
            LOGGER.info(lineAfterStop(lifecycle.generation, result));
        } else if (isWarning(result.outcome())) {
            LOGGER.warn(lineAfterRun(result, purge));
        } else {
            LOGGER.info(lineAfterRun(result, purge));
        }
    }

    static boolean isWarning(RetentionResult.Outcome outcome) {
        return outcome == RetentionResult.Outcome.FAILED;
    }

    /**
     * What the admin reads. It never sounds finished when there may be more, and it speaks of this server only, because
     * several servers can share one database.
     *
     * @param purge an admin's own purge: nothing repeats it by itself, and automatic runs may keep more
     */
    static String lineAfterRun(RetentionResult result, boolean purge) {
        String entries = inEntries(result.deletedCount());
        String byHand = "Run the purge again to go on.";
        return "EventTrail's clean-up " + switch (result.outcome()) {
            case EXHAUSTED -> result.deletedCount() == 0L
                    ? "found no entries of this server that are old enough to delete."
                    : "deleted " + entries + ". No entries of this server older than the limit are left.";
            case BUDGET_EXHAUSTED -> "deleted " + entries + " and reached the amount of work for one run. "
                    + "There may be more old entries. "
                    + (purge ? byHand : "It goes on when the server has time.");
            case YIELDED -> "deleted " + entries + " and then made room for the server. "
                    + "There may be more old entries. " + (purge ? byHand : "It goes on later.");
            case INTERRUPTED -> "deleted " + entries + " and was then interrupted. "
                    + "There may be more old entries. " + (purge ? byHand : "A later run may try again.");
            case FAILED -> "deleted " + entries + " and then failed. "
                    + "There may be more old entries. " + (purge ? byHand : "A later run may try again.");
        };
    }

    /** For a run that ended only after its server had stopped, so that nobody takes it for the current one. */
    static String lineAfterStop(long generation, RetentionResult result) {
        return "A clean-up of EventTrail's earlier run " + generation + " ended after that run was stopped. It deleted "
                + inEntries(result.deletedCount()) + " and " + switch (result.outcome()) {
                    case EXHAUSTED -> "had finished";
                    case BUDGET_EXHAUSTED -> "had reached the amount of work for one run";
                    case YIELDED -> "had made room for the server";
                    case INTERRUPTED -> "was interrupted";
                    case FAILED -> "failed";
                } + ". Nothing of it is continued.";
    }

    private static String inEntries(long count) {
        return count == 1L ? "1 entry" : count + " entries";
    }

    private static ThreadFactory maintenanceThreadFactory() {
        return task -> {
            Thread thread = new Thread(task, "EventTrail-Maintenance-" + THREAD_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    static MaintenanceStats stats() {
        synchronized (LIFECYCLE_LOCK) {
            reapRetiredLocked();
            Lifecycle lifecycle = current;
            ThreadPoolExecutor executor = lifecycle != null && lifecycle.executor != null ? lifecycle.executor : retiredExecutor;
            return new MaintenanceStats(MAINTENANCE_WORKERS, MAINTENANCE_QUEUE_CAPACITY,
                    executor == null ? 0 : executor.getQueue().size(), executor == null ? 0 : executor.getActiveCount(),
                    lifecycleGeneration, lifecycle != null, lifecycle != null && lifecycle.taskCompleted,
                    executor != null && executor.isShutdown(), executor != null && executor.isTerminated(),
                    executor == null || executor.getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy,
                    lastWorkerThreadName, lifecycle != null && lifecycle.startupSettled,
                    lifecycle != null && lifecycle.fullyStarted, lifecycle == null ? 0 : lifecycle.recognizedHumanPlayers,
                    lifecycle != null && lifecycle.graceArmed, lifecycle != null && lifecycle.passInFlight,
                    lifecycle == null ? 0 : lifecycle.completedPasses, lifecycle == null ? 0 : lifecycle.completedIdlePasses,
                    lifecycle == null ? null : lifecycle.lastOutcome, lifecycle == null ? 0 : lifecycle.lastDeletedCount,
                    lifecycle == null ? 0 : lifecycle.lastCutoffTimestamp, lifecycle == null ? 0 : lifecycle.idleGraceDueNanos,
                    lifecycle == null || !lifecycle.recheckArmed ? 0 : lifecycle.recheckDueNanos,
                    lifecycle != null && !lifecycle.startupDispatched && retiredExecutor != null,
                    lifecycle == null ? 0 : lifecycle.completedBusyPasses,
                    lifecycle == null ? 0 : lifecycle.completedCommandPasses,
                    lifecycle == null || !lifecycle.busyArmed ? 0 : lifecycle.busyDueNanos);
        }
    }

    record MaintenanceStats(int workers, int queueCapacity, int queued, int activeWorkers, long generation,
                            boolean running, boolean taskCompleted, boolean shutdown, boolean terminated, boolean abortPolicy,
                            String lastWorkerThreadName, boolean startupSettled, boolean fullyStarted, int recognizedHumanPlayers,
                            boolean graceArmed, boolean passInFlight, long completedPasses, long completedIdlePasses,
                            RetentionResult.Outcome lastOutcome, long lastDeletedCount, long lastCutoffTimestamp,
                            long idleGraceDueNanos, long recheckDueNanos, boolean waitingForRetired,
                            long completedBusyPasses, long completedCommandPasses, long busyDueNanos) {}

    private static final class Lifecycle {
        final long generation;
        final EntryStore storage;
        final int retentionDays;
        // No public mutation API. Focused/loaded test harnesses can install controlled clocks for this generation only.
        volatile LongSupplier nanoClock;
        volatile LongSupplier wallClock;
        boolean fullyStarted;
        int recognizedHumanPlayers;
        long activityEpoch;
        ThreadPoolExecutor executor;
        Future<?> activeTask;
        boolean startupDispatched;
        boolean startupSettled;
        boolean passInFlight;
        boolean taskCompleted;
        boolean graceArmed;
        long idleGraceDueNanos;
        boolean recheckArmed;
        long recheckDueNanos;
        long completedPasses;
        long completedIdlePasses;
        long completedBusyPasses;
        long completedCommandPasses;
        boolean busyArmed;
        long busyDueNanos;
        Command pendingCommand;
        boolean commandInFlight;
        RetentionResult.Outcome lastOutcome;
        long lastDeletedCount;
        long lastCutoffTimestamp;
        long lastRetentionCompletedAtMillis;
        // Both clocks at start (or at the last finished purge), for the jump check; a clock skip pauses the run.
        long wallAtStart;
        long nanoAtStart;
        boolean clockSkipLatched;
        final java.util.Set<String> clockWarnings = new java.util.HashSet<>();

        Lifecycle(long generation, EntryStore storage, int retentionDays, boolean fullyStarted, int recognizedHumanPlayers,
                  LongSupplier nanoClock, LongSupplier wallClock) {
            this.generation = generation; this.storage = storage; this.retentionDays = retentionDays;
            this.fullyStarted = fullyStarted; this.recognizedHumanPlayers = recognizedHumanPlayers;
            this.nanoClock = nanoClock; this.wallClock = wallClock;
            this.wallAtStart = wallClock.getAsLong(); this.nanoAtStart = nanoClock.getAsLong();
        }
    }
}
