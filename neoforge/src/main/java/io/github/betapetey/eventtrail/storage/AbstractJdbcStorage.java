package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.ProxyConnection;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransferPayloadCodec;
import io.github.betapetey.eventtrail.audit.AuditPayloadCodec;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.audit.SchemaV1Row;
import io.github.betapetey.eventtrail.audit.SchemaV1RowCodec;
import io.github.betapetey.eventtrail.audit.StoredListText;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPayloadCodec;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPhase;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.EventTrailFailure;
import net.minecraft.core.BlockPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.BatchUpdateException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLRecoverableException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Types;
import java.nio.charset.StandardCharsets;
import java.net.SocketException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared JDBC implementation for EventTrail storage backends.
 *
 * Writes remain asynchronous. Reads use a dedicated executor so command code
 * keeps the same storage API while all three database backends share one query
 * implementation.
 */
public abstract class AbstractJdbcStorage implements AdvancedLogStorage {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    /**
     * Schema version 2: the searchable-name key table (name-column design, Owner 9:47 PM 12-02 Q2 A) and, in the same
     * format change, the compact lists (DB size A, Owner 1:04 AM 12-03).
     */
    static final int CURRENT_SCHEMA_VERSION = 2;
    static final String SCHEMA_VERSION_TABLE = "eventtrail_schema_version";
    static final String SCHEMA_COMPONENT = "logs";
    /** The version table's row for the rules {@link ThingKeys} writes keys by; frozen with the format. */
    static final String THING_KEYS_COMPONENT = "thing_keys";
    static final int THING_KEY_RULES_VERSION = 1;
    /** Owner 10:02 PM 12-02: a version 1 database is refused, never converted. */
    static final String OLD_FORMAT_MESSAGE = "EventTrail database is in the old format (schema version 1, made before"
            + " searchable names were added) and must be recreated. This build uses schema version 2 and does not"
            + " convert old databases. EventTrail storage stays off: keep a copy of the old database if you need its"
            + " rows, then start EventTrail with a new, empty database.";
    /**
     * DB size A: a schema version 2 database made by a build before the compact lists (every text still in the log
     * row) is refused like a version 1 database, never converted.
     */
    static final String EARLIER_LAYOUT_MESSAGE = "EventTrail database is in an earlier format (schema version 2, made"
            + " before the compact name lists were added) and must be recreated. This build does not convert old"
            + " databases. EventTrail storage stays off: keep a copy of the old database if you need its rows, then"
            + " start EventTrail with a new, empty database.";
    static final String MISSING_KEY_TABLE_MESSAGE =
            "EventTrail database is missing its searchable-name table; it is incomplete and must be recreated.";
    static final String MISSING_LIST_TABLE_MESSAGE =
            "EventTrail database is missing one of its name lists; it is incomplete and must be recreated.";
    private static final AtomicInteger THREAD_ID = new AtomicInteger();
    private static final long DATABASE_OUTAGE_LOG_INTERVAL_MS = 60_000L;
    static final int WRITE_BUFFER_CAPACITY = 4096;
    static final long MAX_PENDING_PAYLOAD_BYTES = 32L * 1024L * 1024L;
    static final long MAX_SINGLE_ENTRY_RETAINED_BYTES = 256L * 1024L;
    private static final long MIN_CAPACITY_HINT_BYTES = 512L;
    static final int WRITE_BATCH_SIZE = 100;
    /**
     * Most rows one action may admit through {@link #tryLogAll(List)}: above the 512 transfers of one
     * authoritative transaction with room for chunk rows, and below {@link #WRITE_BUFFER_CAPACITY}, so a group
     * always fits an empty buffer (writer-01 2.5; adapter design-r3 3.3 B).
     */
    static final int MAX_ROWS_PER_ACTION = 1024;
    static final int ADVANCED_SEARCH_NEEDLE_LIMIT = 128;
    private static final long WRITE_QUEUE_POLL_MS = 100L;
    private static final long INITIAL_RETRY_DELAY_MS = 250L;
    private static final long MAX_RETRY_DELAY_MS = 5_000L;
    private static final int MAX_PERMANENT_ERROR_ATTEMPTS = 3;
    private static final long BUFFER_FULL_LOG_INTERVAL_MS = 60_000L;
    private static final long WRITER_ABORT_GRACE_MS = 5_000L;
    static final int READ_WORKERS = 2;
    static final int READ_QUEUE_CAPACITY = 32;
    /**
     * 6 b: a read that has waited this long for a free read worker is given up and never starts later. It equals
     * the command queue's EventTrailQueryDispatcher.REQUEST_DEADLINE_MILLIS (pinned by a test). Public as a
     * read-only value so that the commands-package admission test can compare the two.
     */
    public static final long READ_QUEUE_WAIT_LIMIT_MILLIS = 30_000L;
    private static final long READ_QUEUE_WAIT_NOTICE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60L);
    private static final long READ_SHUTDOWN_TIMEOUT_SECONDS = 2L;
    static final int RETENTION_DELETE_BATCH_SIZE = 1_000;
    static final long RETENTION_WORK_BUDGET_MILLIS = 30_000L;
    static final long RETENTION_BATCH_PAUSE_MILLIS = 10L;

    protected final String serverId;
    private final SchemaV1RowCodec rowCodec;
    /** The read path's payload codec; the exact-name check decodes candidate rows with it. */
    private final AuditPayloadCodec payloadCodec;
    protected volatile boolean ready;
    protected HikariDataSource dataSource;

    private final ThreadPoolExecutor readExecutor = new ThreadPoolExecutor(
            READ_WORKERS,
            READ_WORKERS,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(READ_QUEUE_CAPACITY),
            threadFactory("EventTrail-DB-Read-"),
            new ThreadPoolExecutor.AbortPolicy());
    private final Object readLifecycleLock = new Object();
    private final Set<ReadOperation> activeReadOperations = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<ReadOperation> currentReadOperation = new ThreadLocal<>();
    private volatile boolean acceptingReads;
    // 6 b: at most one "waited" WARN every 60 s, carrying the number of reads given up since the last one.
    private final Object readQueueWaitNoticeLock = new Object();
    private boolean readQueueWaitNoticeWritten;
    private long readQueueWaitNoticeNanos;
    private long readQueueWaitGivenUpSinceNotice;
    private long readQueueWaitNoticesWritten;

    /*
     * Count slots and retained-payload reservations cover every accepted write,
     * including the batch currently held by the writer. The queue alone would
     * not cover that in-flight batch after it has been drained for a retry.
     * One queue element is one admitted action (a group of 1 to MAX_ROWS_PER_ACTION rows); every element holds
     * at least one of the row permits, so the queue cannot fill before the permits run out.
     */
    private final ArrayBlockingQueue<PendingGroup> writeQueue = new ArrayBlockingQueue<>(WRITE_BUFFER_CAPACITY);
    private final Semaphore pendingWriteSlots = new Semaphore(WRITE_BUFFER_CAPACITY);
    private final Object writeLifecycleLock = new Object();
    private final AtomicInteger pendingWrites = new AtomicInteger();
    private final AtomicLong pendingPayloadBytes = new AtomicLong();
    private final AtomicLong acceptedWrites = new AtomicLong();
    private final AtomicLong successfulWrites = new AtomicLong();
    private final AtomicLong rejectedFullWrites = new AtomicLong();
    private final AtomicLong rejectedPayloadWrites = new AtomicLong();
    private final AtomicLong rejectedOversizedWrites = new AtomicLong();
    private final AtomicLong rejectedClosedWrites = new AtomicLong();
    private final AtomicLong permanentFailedWrites = new AtomicLong();
    private final AtomicLong shutdownLostWrites = new AtomicLong();
    private final AtomicLong successfulWriteBatches = new AtomicLong();
    private final AtomicLong bufferFullErrorLogs = new AtomicLong();
    private final AtomicBoolean retryingWrites = new AtomicBoolean();
    private volatile boolean acceptingWrites;
    private long writerStateVersion;
    private boolean writerTerminated;
    private EventTrailFailure writerFailure;
    private volatile EventTrailFailure backendRestriction;
    private volatile EventTrailFailure initializationFailure;
    private volatile EventTrailFailure.Backend failureBackend = EventTrailFailure.Backend.STORAGE;
    private WriteAdmissionSnapshot latestWriterObservation = WriteAdmissionSnapshot.unknown();
    private final CopyOnWriteArrayList<Consumer<WriteAdmissionSnapshot>> writerObservers =
            new CopyOnWriteArrayList<>();
    private final AtomicBoolean observerFailureReported = new AtomicBoolean();
    private final AtomicLong lastPublishedWriterVersion = new AtomicLong(-1L);
    private final AtomicReference<List<EventTrailFailure>> cleanupFailureFacts =
            new AtomicReference<>(List.of());
    private volatile boolean writeShutdownRequested;
    private volatile boolean forceWriterStop;
    private volatile boolean closeStarted;
    private volatile long writerShutdownDeadlineNanos = Long.MAX_VALUE;
    private volatile Thread writerThread;
    private volatile Connection activeWriteConnection;
    private final WriteOperation activeWriteOperation = new WriteOperation();
    private final Set<AuxiliaryMutationOperation> auxiliaryMutations = ConcurrentHashMap.newKeySet();
    private volatile boolean initializing;
    private boolean initializationStarted;
    private volatile boolean writerNativeWorkAcknowledged;
    /** S2 (writer-spool design-02 6.8): false while the active unit's last attempt may have reached the database. */
    private boolean activeUnitProvenAbsent = true;
    /**
     * R8 5b step 1 (writer thread): true while the active unit's last attempt, on a storage with session identity,
     * failed without retry-safety (commit sent, failed rollback or failed switch); at a stop it resolves IN_DOUBT.
     */
    private boolean activeUnitInDoubt;
    /** R8 item 7 (writer thread): the active unit's last uncertain attempt, for the in-doubt line; null when none. */
    private UncertainAttempt activeUnitUncertain;
    /** Whole groups from a retry-safe batch split, absent until selected by the writer. */
    private final ArrayDeque<PendingGroup> isolatedGroups = new ArrayDeque<>();
    /** R8 5a: units set aside without a gone-proof (writer thread only; never in writeQueue or the spool). */
    private final List<ParkedUnit> parkedUnits = new ArrayList<>();
    /** R8 5e: rows of {@link #parkedUnits}, a gauge read by the stats. */
    private final AtomicInteger parkedRows = new AtomicInteger();
    /** R8 5e (C1): rows resolved IN_DOUBT since startup; also inside {@link #permanentFailedWrites}. */
    private final AtomicLong inDoubtWrites = new AtomicLong();
    /**
     * R8 item 3: physical connection -> the identity captured on it, weak keys; used only for the KILL refusal and
     * never for an attempt's own identity.
     */
    private final Map<Connection, SessionIdentity> liveSessionIdentities =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * R8 5g (writer thread): uncertain leases of unknown identity left unclosed whose eviction threw, so each may
     * still hold a pool slot; counted against the lease limit with the parked units whose eviction threw.
     */
    private int unknownIdentityLeasesHoldingSlots;

    // ---- disk spool (writer-spool design-02); null fields = no spool, today's behaviour byte for byte ----
    /** design-02 5.1 step 2 / L13 and 5.2: the bounded waits for the spool thread. */
    static final long SPOOL_CALL_MILLIS = 5_000L;
    private static final long SPOOL_PAUSE_RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long SPOOL_SETTLE_RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long SPOOL_CHECKPOINT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** design-01 7.1: after this many memory units in a row while frames wait, one spool unit. */
    static final int SPOOL_STARVATION_MEMORY_UNITS = 8;
    /** design-02 6.6 (M-4): the age test's margin beyond retention.days. */
    static final long SPOOL_EXPIRY_MARGIN_MILLIS = 3_600_000L;
    private volatile Path spoolBaseDirectory;
    private volatile DiskSpool.Settings spoolSettingsOverride;
    private volatile DiskSpool spool;
    private volatile DiskSpool.OpenOutcome spoolOpenOutcome;
    // Writer-thread replay state (and init before the writer starts).
    private long spoolKnownPosition = -1L;
    private long spoolCommittedPosition = -1L;
    private long spoolCheckpointedPosition = -1L;
    private final Set<Long> spoolOwnInDoubtEnds = new HashSet<>();
    /** MINOR-2 (r2): each in-doubt attempt's expired frames, by its end, for an own late commit that landed. */
    private final Map<Long, Set<Long>> spoolOwnInDoubtExpired = new HashMap<>();
    /** R-16 (r9): spool attempts whose commit was sent and then reported a failure (in-doubt ends), for tests. */
    final AtomicLong spoolInDoubtEnds = new AtomicLong();
    /** R-16 (r9): in-doubt ends the re-read found landed (resolved as OWN_COMMIT_LANDED), for tests. */
    final AtomicLong spoolOwnCommitLanded = new AtomicLong();
    private final Set<Long> spoolKnownUnreadable = new HashSet<>();
    private int memoryUnitsWhileSpoolWaits;
    /**
     * MAJOR-1 (design-01 7.1 / 2.1): memory groups now pending that were admitted while the latch was set (the order
     * exception row, and tryLogAllWhenRoom parts admitted while latched). Only while this is above 0, and (N-3, r3)
     * the group at the head of the queue is itself one of them, does the starvation bound let a spool unit go ahead
     * of memory; otherwise memory (the older actions) drains first.
     */
    final java.util.concurrent.atomic.AtomicInteger pendingAdmittedPastGroups = new java.util.concurrent.atomic.AtomicInteger();
    private long spoolRetryNotBeforeNanos;
    private long spoolSettleRetryNotBeforeNanos;
    /** The held sets/actions/unknown-sets the last held line reported (init thread, then the writer thread). */
    private volatile String spoolLoggedHeld = "0/0/0";
    private long spoolLastCheckpointNanos;
    private volatile boolean spoolSessionLimitRefused;
    private boolean spoolSessionLimitWarned;
    /** R-10 (r9): a connection failure while the session limit was being set was warned once (writer thread). */
    private boolean spoolSessionLimitConnectionWarned;
    /** MAJOR-4 (r2): the database refused the advance's lock bound once; the spool runs without it (writer thread). */
    private volatile boolean spoolAdvanceLockBoundRefused;
    private boolean spoolAdvanceLockBoundWarned;
    /** N-2 (r3): a connection failure while the bound was being set was warned once (writer thread). */
    private boolean spoolAdvanceLockBoundConnectionWarned;
    /** N-2 (r3): how long the connection check after a failed bound may take. */
    private static final int SPOOL_BOUND_VALID_CHECK_SECONDS = 2;
    private boolean spoolExpiredWarned;

    private final Object writePressureLogLock = new Object();
    private boolean bufferSaturated;
    private final Set<OperationalDiagnostic> diagnosticClaims = EnumSet.noneOf(OperationalDiagnostic.class);

    private final Object outageLogLock = new Object();
    private long outageStartedAt = -1L;
    private int suppressedOutageErrors;

    private final Object writeRetryLogLock = new Object();
    private long writeRetryStartedAt = -1L;
    /** M-4: the clock at the latest retryable failure of the current stall; guarded by {@code writeRetryLogLock}. */
    private long writeRetryLastSeenAt;
    private int suppressedWriteRetryErrors;

    private enum OperationalDiagnostic {
        CONNECTION_OUTAGE, CONNECTION_AVAILABLE, WRITE_RETRY, WRITE_PROGRESS,
        PRESSURE_COUNT, PRESSURE_PAYLOAD, PRESSURE_OVERSIZED, PRESSURE_ACTION_ROWS, PRESSURE_ACTION_PAYLOAD,
        BOUNDED_BATCH_RETRY,
        /**
         * Claimed by the first warning of a lasting retry stall and released when a commit ends it (writer-01 2.8);
         * the release prints the recovery line. The warning itself repeats every 5 minutes of the stall (af-1 F8).
         */
        WRITE_STALL
    }

    /**
     * A retry stall this long without a commit gets its own warning, repeated after every further period of this
     * length while the same stall lasts (writer-01 2.8; af-1 F8).
     */
    static final long WRITE_STALL_WARN_MILLIS = 300_000L;
    /** Full stall periods already warned for in the current stall; guarded by {@code writeRetryLogLock} (af-1 F8). */
    private long stallWarningsThisStall;

    /**
     * af-1 F7: every batch the writer discards without commit confirmation (an in-doubt commit, an unproven
     * connection discard, or 3 bounded tries) is reported by an ERROR line, at most one per this interval; the
     * line carries every drop since the previous line, and a pending count is flushed when the writer ends.
     */
    static final long DROPPED_BATCH_LOG_INTERVAL_MILLIS = 60_000L;
    /** Distinct failure diagnostics one drop line names; batches with any further one are only counted. */
    private static final int MAX_DROP_LINE_DIAGNOSTICS = 4;

    /** Why the writer discarded a batch without commit confirmation (af-1 F7). */
    private enum DropReason {
        COMMIT_OUTCOME_UNKNOWN("commit outcome unknown"),
        CONNECTION_NOT_PROVEN_DISCARDED("uncertain connection not proven discarded"),
        BOUNDED_TRIES_USED("refused " + MAX_PERMANENT_ERROR_ATTEMPTS + " times on the bounded path");

        private final String text;

        DropReason(String text) {
            this.text = text;
        }
    }

    /** af-1 F7: the drops not yet reported by an ERROR line. Every field is guarded by the instance itself. */
    private static final class DroppedBatchLog {
        private boolean lineWritten;
        private long lastLineMillis;
        private long rows;
        private long batches;
        private final long[] batchesByReason = new long[DropReason.values().length];
        private final LinkedHashSet<String> diagnostics = new LinkedHashSet<>();
        /** Batches whose diagnostic is not among the named ones (the list is full). */
        private long diagnosticsOmitted;
        /** The attempts of the latest drop: the one-batch line keeps the original text with them. */
        private int lastAttempts;
        /** R8 item 7: the rows of this line's batches that may still be in the database (rows, ids, times). */
        private final List<String> uncertainDetails = new ArrayList<>();
        private long uncertainDetailsOmitted;
    }

    /** One drop line's figures, taken under the {@link DroppedBatchLog} lock and logged outside it. */
    private record DroppedBatchLine(long rows, long batches, long[] batchesByReason, List<String> diagnostics,
                                    long diagnosticsOmitted, int lastAttempts, List<String> uncertainDetails,
                                    long uncertainDetailsOmitted) {}

    private final DroppedBatchLog droppedBatchLog = new DroppedBatchLog();

    private boolean claimDiagnostic(OperationalDiagnostic diagnostic) {
        synchronized (diagnosticClaims) { return diagnosticClaims.add(diagnostic); }
    }

    private boolean releaseDiagnostic(OperationalDiagnostic diagnostic) {
        synchronized (diagnosticClaims) { return diagnosticClaims.remove(diagnostic); }
    }

    /** Seam: wall-clock time for write diagnostics, so a unit test can pass the stall threshold without waiting. */
    long diagnosticNowMillis() {
        return System.currentTimeMillis();
    }

    /** Creates local storage, which has no persisted server-isolation key. */
    protected AbstractJdbcStorage(AuditPayloadCodec payloadCodec) {
        this.serverId = "";
        this.rowCodec = new SchemaV1RowCodec(payloadCodec);
        this.payloadCodec = payloadCodec;
    }

    /** Creates external storage with an explicit validated server-isolation key. */
    protected AbstractJdbcStorage(String serverId, AuditPayloadCodec payloadCodec) {
        this.serverId = EventTrailConfig.normalizeServerIdForBackend("mysql", serverId);
        this.rowCodec = new SchemaV1RowCodec(payloadCodec);
        this.payloadCodec = payloadCodec;
    }

    private static ThreadFactory threadFactory(String prefix) {
        ThreadFactory namedFactory = r -> {
            Thread t = new Thread(r, prefix + THREAD_ID.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return EventTrailJdbcLogScope.wrap(namedFactory);
    }

    /** NIT-6 (own check 1) test seam: how many hand-off classes the last {@link #init} preloaded; -1 before any. */
    static volatile int preloadedAtInitForTest = -1;

    @Override
    public final void init() throws Exception {
        // Q370 B: the hand-off path's classes load here, once, not on the first game-thread calls (or under the lock).
        int preloaded = HandOffClassPreload.preload(AbstractJdbcStorage.class.getClassLoader(), LOGGER::debug);
        preloadedAtInitForTest = preloaded;
        LOGGER.debug("EventTrail preloaded {} of {} hand-off classes", preloaded, HandOffClassPreload.CLASSES.size());
        try (EventTrailJdbcLogScope.Scope ignored = EventTrailJdbcLogScope.open()) {
            initScoped();
        }
    }

    private void initScoped() throws Exception {
        // Resolve the virtual backend label before writer/cancellation ownership.
        failureBackend = EventTrailFailure.Backend.fromLabel(getBackendName());
        // Advisor condition C3: every (re)initialization starts with no remembered list, server or name id.
        forgetCachedIds();
        synchronized (writeLifecycleLock) {
            if (initializationStarted || closeStarted) {
                throw new IllegalStateException("EventTrail storage cannot be initialized twice or after close");
            }
            initializationStarted = true;
            initializing = true;
            writerStateVersion++;
        }
        publishWriteObservation();
        EventTrailJdbcLogScope.installSensitiveJdbcFilter();
        LOGGER.info("Initializing {} storage (server id: {})...", getBackendName(),
                EventTrailDiagnostics.sanitizeLogValue(serverId, EventTrailConfig.MAX_EXTERNAL_SERVER_ID_LENGTH));
        EventTrailFailure.Phase failurePhase = EventTrailFailure.Phase.STORAGE_INITIALIZATION;
        try {
            beforePoolCreation();
            if (closeStarted) throw new SQLException("EventTrail storage stopped during initialization", "08003");
            HikariConfig config = createPoolConfig();
            configurePoolLifecycle(config);
            config.setThreadFactory(threadFactory(
                    "EventTrail-Hikari-" + getBackendName().replace(' ', '-').replace('/', '-') + "-"));
            config.setPoolName("EventTrail-" + getBackendName().replace(' ', '-'));
            config.setMaximumPoolSize(Math.max(1, poolSize()));
            config.setMinimumIdle(1);
            config.setConnectionTimeout(EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get());
            config.setValidationTimeout(Math.min(5000L, EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get()));
            config.setAutoCommit(true);
            config.setInitializationFailTimeout(EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get());

            dataSource = new HikariDataSource(config);
            failurePhase = EventTrailFailure.Phase.SCHEMA_INITIALIZATION;
            try (MutationScope mutation = beginMutation(MutationKind.SCHEMA, Long.MAX_VALUE);
                 Connection connection = dataSource.getConnection()) {
                mutation.enterNative();
                configureConnection(connection);
                SchemaState schemaState = establishSchema(connection);
                logSchemaState(schemaState);
            }
            afterSchemaInitialization();
            verifySearchTextSql();
            // writer-spool design-02 5.1: after the schema is validated, before acceptingWrites (never fails the
            // start except for a real target connection failure, L4/S-8).
            openAndSettleSpool();

            failurePhase = EventTrailFailure.Phase.STORAGE_INITIALIZATION;
            synchronized (readLifecycleLock) {
                if (readExecutor.isShutdown()) {
                    throw new IllegalStateException(
                            "A closed EventTrail storage instance cannot be initialized again");
                }
                acceptingReads = true;
            }
            synchronized (writeLifecycleLock) {
                if (closeStarted) throw new SQLException("EventTrail storage stopped during initialization", "08003");
                acceptingWrites = true;
                ready = true;
                writerStateVersion++;
                writerThread = threadFactory("EventTrail-DB-Write-").newThread(this::runWriter);
                DiskSpool openSpool = spool;
                if (openSpool != null) openSpool.bindWriterThread(writerThread);
                writerThread.start();
            }
            publishWriteObservation();
        } catch (Exception | Error e) {
            // design-02 5.1 step 7: a spool opened before the failure accepted nothing; closed with the clean mark.
            DiskSpool openSpool = spool;
            if (openSpool != null) openSpool.close(true, SPOOL_CALL_MILLIS);
            initializationFailure = EventTrailFailure.from(e, failurePhase, failureBackend);
            synchronized (writeLifecycleLock) { writerStateVersion++; }
            initializing = false;
            publishWriteObservation();
            closeDataSourceQuietly();
            throw e;
        } finally {
            initializing = false;
            backendOperationFinished();
        }
        LOGGER.info("{} investigation storage initialization finished; recording availability is tracked separately",
                getBackendName());
    }

    protected int poolSize() {
        return EventTrailConfig.DATABASE_POOL_SIZE.get();
    }

    protected abstract HikariConfig createPoolConfig();

    /** SQLite acquires file-lifetime ownership before any pool or schema access. */
    protected void beforePoolCreation() throws Exception {}

    /** Optional backend initialization after schema/native settlement, before runtime admission. */
    protected void afterSchemaInitialization() throws Exception {}

    /** Pure cached backend policy fact; implementations must not probe or invoke listeners. */
    protected EventTrailFailure backendAccessFailure() { return null; }

    private EventTrailFailure refreshBackendRestriction() {
        EventTrailFailure observed = backendAccessFailure();
        if (observed != null && backendRestriction == null) {
            synchronized (writeLifecycleLock) {
                if (backendRestriction == null) {
                    backendRestriction = observed;
                    acceptingWrites = false;
                    writerStateVersion++;
                }
            }
        }
        return backendRestriction;
    }

    /** Wrap a test/custom physical factory without bypassing backend ownership. */
    protected void configurePoolLifecycle(HikariConfig config) throws Exception {}

    protected enum MutationKind { SCHEMA, AUDIT, DIRECT_INSERT, RETENTION, CHECKPOINT }

    /** Admission precedes borrowing; native ownership begins only after the borrow. */
    protected interface MutationScope extends AutoCloseable {
        MutationScope NONE = new MutationScope() {};
        default void enterNative() throws SQLException {}
        @Override default void close() {}
    }

    protected MutationScope beginMutation(MutationKind kind, long deadlineNanos) throws SQLException {
        return MutationScope.NONE;
    }

    /** Must not hold a gate needed by Hikari's creation/close callbacks while joining it. */
    protected void beforeDataSourceClose() throws Exception {}

    protected void backendOperationFinished() {}

    /** A canceled Future is not an acknowledgement from its still-running worker. */
    protected final boolean storageOperationsQuiescent() {
        Thread writer = writerThread;
        return !initializing && (writer == null || writerNativeWorkAcknowledged)
                && auxiliaryMutations.isEmpty()
                && activeReadOperations.stream().noneMatch(operation ->
                        operation.workerStarted() && !operation.workerFinished());
    }

    /** Releases backend-owned resources after Hikari has stopped using them. */
    protected void closeBackendResources() throws Exception {
        // Most backends own no resources outside Hikari.
    }

    protected void prepareSchemaConnection(Connection connection) throws SQLException {
        // Optional backend setup that must run before the schema transaction.
    }

    protected abstract String createLogTableSql();

    protected abstract String schemaVersionUpsertSql();

    protected String createIndexSql(String indexName, String table, String columns) {
        return "CREATE INDEX " + indexName + " ON " + table + " (" + columns + ")";
    }

    protected abstract void ensureSchemaIndexes(Connection connection) throws SQLException;

    protected abstract void validateSchemaIndexes(Connection connection) throws SQLException;

    protected void validateStorageSchemaContract(Connection connection) throws SQLException {
        // External backends validate their stronger physical storage contract.
    }

    protected abstract String tableName();

    protected abstract boolean usesServerIdColumn();

    // ------------------------------------------------------------------ searchable-name keys (schema version 2)

    /*
     * Name-column design, ids addendum (Owner 11:39 PM 12-02): each key text ({@link ThingKeys}) is stored once per
     * server in the names dictionary; the per-row key table holds (log_id, name_id, timestamp). Dictionary rows are
     * never deleted or changed, so a name ID, once read, stays valid for the life of the database.
     */

    /** The names dictionary: one row per distinct key text of this server. */
    protected String thingNameTableName() {
        return "eventtrail_thing_names";
    }

    /** The per-row key table: one row per key of a log row, by the key's name ID. */
    protected String thingKeyTableName() {
        return "eventtrail_thing_keys";
    }

    /**
     * The dictionary's DDL. This portable form (SQLite syntax: {@code INTEGER PRIMARY KEY} hands out the IDs) is for
     * test backends; each production backend gives its exact form (a binary collation on {@code thing_key}, so
     * equality and order go by code point).
     */
    protected String createThingNameTableSql() {
        String server = usesServerIdColumn() ? "server_id VARCHAR(64) NOT NULL, " : "";
        return "CREATE TABLE IF NOT EXISTS " + thingNameTableName() + " (name_id INTEGER NOT NULL PRIMARY KEY, " + server
                + "thing_key VARCHAR(515) NOT NULL, UNIQUE (" + String.join(", ", thingNameUniqueKey()) + "))";
    }

    /** The per-row key table's DDL (portable form; production backends give their own). */
    protected String createThingKeyTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + thingKeyTableName() + " (log_id BIGINT NOT NULL, name_id BIGINT NOT NULL,"
                + " timestamp BIGINT NOT NULL, PRIMARY KEY (log_id, name_id))";
    }

    /** The per-row key table's lookup index: by name ID, then time (carrying the log ID). */
    protected List<IndexSpec> thingKeyIndexes() {
        return usesServerIdColumn()
                ? List.of(indexSpec("idx_eventtrail_thing_keys_name_time", "name_id", "timestamp", "log_id"))
                : List.of(indexSpec("idx_thing_keys_name_time", "name_id", "timestamp"));
    }

    /** The per-row key table's primary key columns, in order. */
    final List<String> thingKeyPrimaryKey() {
        return List.of("log_id", "name_id");
    }

    /** The dictionary's unique key columns, in order. */
    final List<String> thingNameUniqueKey() {
        return usesServerIdColumn() ? List.of("server_id", "thing_key") : List.of("thing_key");
    }

    /**
     * Inserts {@code count} new names ({@code [server_id, ]thing_key} each) unless already present; never fails on
     * a name another writer added first. This default ({@code ON CONFLICT DO NOTHING}) serves SQLite and PostgreSQL;
     * MySQL overrides it.
     */
    protected String insertThingNamesSql(int count) {
        String row = usesServerIdColumn() ? "(?, ?)" : "(?)";
        return "INSERT INTO " + thingNameTableName() + " (" + (usesServerIdColumn() ? "server_id, " : "")
                + "thing_key) VALUES " + String.join(", ", Collections.nCopies(count, row)) + " ON CONFLICT DO NOTHING";
    }

    // ------------------------------------------------------------------ compact lists (schema version 2, DB size A)

    /*
     * DB size A (Owner 1:04 AM 12-03): a log row holds small number ids for its server, its action, its player with the
     * name they had at the time, its world and its block state; each text is kept once, in its list. List rows are
     * never deleted or changed (their cleanup comes after alpha), so an id, once read, stays valid for the life of the
     * database; and no backend ever hands out an id again once its entry is removed (MySQL AUTO_INCREMENT, PostgreSQL
     * sequences, SQLite AUTOINCREMENT, checked at start), so that cleanup can never make an old row name a new entry.
     * Every list text column compares byte for byte (MySQL utf8mb4_0900_bin, PostgreSQL "C", SQLite BINARY, checked at
     * start), so "Steve", "steve" and "Steve " are three entries, each kept exactly. Rows are read through LEFT JOINs
     * that give the list texts their old column names, so every lookup filter, the Java checks and the row mapping read
     * the same texts as before: a world and a player's UUID match exactly, while the player: name filter and the
     * block:/item: text searches still ignore letter case, by design (T31-R4), as before; the player: filter still
     * tells accents and a trailing space apart.
     */

    /** One list: its table (after the backend's prefix), its id column, its text columns and its alias in row reads. */
    enum LogList {
        SERVER("servers", "server_ref", false, List.of("server_id"), "s"),
        ACTION("actions", "action_ref", false, List.of("action_type"), "a"),
        PLAYER("players", "player_ref", true, List.of("player_uuid", "player_name"), "p"),
        WORLD("worlds", "world_ref", true, List.of("world"), "w"),
        BLOCK("blocks", "block_ref", true, List.of("block_state"), "b");

        final String baseName;
        final String idColumn;
        /** True when each server has its own entries (a server column on MySQL and PostgreSQL). */
        final boolean perServer;
        final List<String> textColumns;
        final String alias;
        private final java.util.regex.Pattern named;

        LogList(String baseName, String idColumn, boolean perServer, List<String> textColumns, String alias) {
            this.baseName = baseName;
            this.idColumn = idColumn;
            this.perServer = perServer;
            this.textColumns = textColumns;
            this.alias = alias;
            this.named = java.util.regex.Pattern.compile("\\b(" + String.join("|", textColumns) + ")\\b");
        }

        /** The block list is keyed by the SHA-256 of its text: a block state may be longer than any unique key. */
        boolean hashed() {
            return this == BLOCK;
        }

        /** True when {@code sql} names one of this list's text columns. */
        boolean namedIn(String sql) {
            return named.matcher(sql).find();
        }
    }

    /** The lists a row refers to, in the order the write step resolves them (after the server). */
    private static final List<LogList> ROW_LISTS = List.of(LogList.ACTION, LogList.PLAYER, LogList.WORLD,
            LogList.BLOCK);

    /** The list tables' name prefix: {@code eventtrail_} on MySQL and PostgreSQL; SQLite overrides it. */
    protected String listTablePrefix() {
        return "eventtrail_";
    }

    final String listTableName(LogList list) {
        return listTablePrefix() + list.baseName;
    }

    /** The lists this backend has: SQLite holds one server's rows and has no server list. */
    final List<LogList> activeLists() {
        return usesServerIdColumn() ? List.of(LogList.values()) : ROW_LISTS;
    }

    /** True when the list has a server column on this backend. */
    final boolean listHasServer(LogList list) {
        return list.perServer && usesServerIdColumn();
    }

    /** The list's unique key columns, in order: [server_ref,] then its texts (the block list: the text's hash). */
    final List<String> listUniqueKey(LogList list) {
        List<String> key = new ArrayList<>(3);
        if (listHasServer(list)) key.add("server_ref");
        if (list.hashed()) key.add("block_hash");
        else key.addAll(list.textColumns);
        return List.copyOf(key);
    }

    /**
     * The list's DDL. This form is SQLite's: {@code INTEGER PRIMARY KEY AUTOINCREMENT} hands out the ids and never
     * hands out a removed entry's id again (a plain {@code INTEGER PRIMARY KEY} may reuse the largest one), and TEXT
     * compares BINARY. MySQL and PostgreSQL give their own forms.
     */
    protected String createListTableSql(LogList list) {
        StringBuilder sql = new StringBuilder("CREATE TABLE IF NOT EXISTS ").append(listTableName(list)).append(" (")
                .append(list.idColumn).append(" INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT");
        if (listHasServer(list)) sql.append(", server_ref INTEGER NOT NULL");
        if (list.hashed()) sql.append(", block_hash BLOB NOT NULL");
        for (String column : list.textColumns) sql.append(", ").append(column).append(" TEXT NOT NULL");
        return sql.append(", UNIQUE (").append(String.join(", ", listUniqueKey(list))).append("))").toString();
    }

    /** How a list text is bound in SQL (MySQL converts it to the list column's character set and collation). */
    protected String listTextParameterSql() {
        return "?";
    }

    /** The insert-if-absent clause: {@code ON CONFLICT DO NOTHING} (SQLite, PostgreSQL); MySQL overrides it. */
    protected String listInsertConflictSql(LogList list) {
        return " ON CONFLICT DO NOTHING";
    }

    /** Inserts {@code count} new entries ({@code [server_ref, ][block_hash, ]texts} each) unless already present. */
    final String insertListEntriesSql(LogList list, int count) {
        List<String> columns = new ArrayList<>();
        List<String> values = new ArrayList<>();
        if (listHasServer(list)) {
            columns.add("server_ref");
            values.add("?");
        }
        if (list.hashed()) {
            columns.add("block_hash");
            values.add("?");
        }
        for (String column : list.textColumns) {
            columns.add(column);
            values.add(listTextParameterSql());
        }
        String row = "(" + String.join(", ", values) + ")";
        return "INSERT INTO " + listTableName(list) + " (" + String.join(", ", columns) + ") VALUES "
                + String.join(", ", Collections.nCopies(count, row)) + listInsertConflictSql(list);
    }

    /**
     * A list text column's collation, checked at start like {@link #validateThingKeyCollation}: only the byte-exact
     * collation EventTrail creates is accepted (MySQL utf8mb4_0900_bin, PostgreSQL "C"; SQLite overrides this to
     * refuse any COLLATE clause), anything else is refused with {@link #listCollationMessage}, never changed. This
     * default (test backends) checks nothing.
     */
    protected void validateListColumnCollation(Connection connection, String schema, String table, String column)
            throws SQLException {
    }

    /** The plain refusal of a list text column whose collation is not {@code required}. */
    static String listCollationMessage(String table, String column, String found, String required) {
        return "EventTrail cannot use this database: its name list '" + table + "' compares " + column + " with the"
                + " collation " + (found == null ? "(none)" : "'" + found + "'") + ", but EventTrail needs '" + required
                + "' there, so that every name is kept exactly, letter for letter (\"Steve\", \"steve\" and"
                + " \"Steve \" are three different names). The list was changed outside EventTrail. EventTrail storage"
                + " stays off: set that column back to '" + required + "', or start EventTrail with a new, empty"
                + " database.";
    }

    /**
     * A list's ids must never be handed out again once an entry is removed (the list cleanup after alpha), or an old
     * row would name the new entry. MySQL (AUTO_INCREMENT; its counter is kept across restarts since 8.0) and
     * PostgreSQL (SERIAL sequences) never reuse one, so this default checks nothing; SQLite overrides it to refuse a
     * list made without AUTOINCREMENT, never changing it.
     */
    protected void validateListIdsNeverReused(Connection connection, String table, LogList list)
            throws SQLException {
    }

    /**
     * Every list (DB size A): present, with its columns, primary key, unique key, byte-exact text collation and ids
     * that are never reused.
     */
    void validateListTables(Connection connection) throws SQLException {
        for (LogList list : activeLists()) {
            TableIdentity table = findTable(connection, listTableName(list));
            if (table == null) throw new SQLException(MISSING_LIST_TABLE_MESSAGE);
            Map<String, SchemaColumn> columns = readSchemaColumns(connection, table);
            requireListColumn(columns, list, list.idColumn, ColumnFamily.NUMERIC);
            if (listHasServer(list)) requireListColumn(columns, list, "server_ref", ColumnFamily.NUMERIC);
            if (list.hashed()) requireListColumn(columns, list, "block_hash", ColumnFamily.BINARY);
            for (String column : list.textColumns) requireListColumn(columns, list, column, ColumnFamily.TEXT);
            if (!readPrimaryKey(connection, table).equals(List.of(list.idColumn))) {
                throw new SQLException("EventTrail database name list '" + listTableName(list) + "' has the wrong"
                        + " primary key; it is incomplete and must be recreated.");
            }
            if (!hasOrderedUniqueKey(connection, table, listUniqueKey(list))) {
                throw new SQLException("EventTrail database name list '" + listTableName(list) + "' is missing its"
                        + " unique key; it is incomplete and must be recreated.");
            }
            for (String column : list.textColumns) {
                validateListColumnCollation(connection, table.schema(), table.name(), column);
            }
            if (usesServerIdColumn()) {
                // Owner C4 B: each text column holds this build's cap (SQLite TEXT has no limit).
                for (String column : list.textColumns) {
                    long size = columns.get(column).columnSize();
                    if (size > 0 && size < listColumnCap(column)) {
                        throw new SQLException(listColumnSizeMessage(listTableName(list), column, size,
                                listColumnCap(column)));
                    }
                }
            }
            validateListIdsNeverReused(connection, table.name(), list);
        }
    }

    /** The plain refusal of a list text column narrower than this build's cap (a database from an earlier build). */
    static String listColumnSizeMessage(String table, String column, long found, long required) {
        String unit = "block_state".equals(column) ? " bytes" : " characters";
        return "EventTrail cannot use this database: its name list '" + table + "' column '" + column + "' holds at"
                + " most " + found + unit + ", but this build stores up to " + required + unit + " there. The database"
                + " was made by an earlier build. EventTrail storage stays off: start EventTrail with a new, empty"
                + " database.";
    }

    private void requireListColumn(Map<String, SchemaColumn> columns, LogList list, String name,
                                   ColumnFamily family) throws SQLException {
        SchemaColumn column = columns.get(name);
        // The SQLite driver does not report a BLOB column as a binary JDBC type; its declared type names it exactly.
        boolean sqliteBlob = family == ColumnFamily.BINARY && column != null
                && "BLOB".equalsIgnoreCase(column.typeName());
        if (column == null || !(family.accepts(column.jdbcType()) || sqliteBlob)
                || column.nullability() != DatabaseMetaData.columnNoNulls) {
            throw new SQLException("EventTrail database name list '" + listTableName(list) + "' column '" + name
                    + "' is missing or has the wrong type; the database is incomplete and must be recreated.");
        }
    }

    /**
     * One list entry: its text (a player's UUID) and, for a player, the name they had. Texts are kept as the database
     * stores them: a lone UTF-16 surrogate, which UTF-8 cannot hold, becomes '?' as the JDBC drivers send it, so the
     * exact-text check after a read compares like with like. A text over its column's cap is kept as the column
     * stores it: shortened and marked ({@link StoredListText}, Owner C4 B), so a write, a cached id and a lookup all
     * name the same entry.
     */
    record ListKey(LogList list, String text, String name) {
        ListKey {
            text = fitListText(list, storedText(text));
            name = name == null ? null
                    : StoredListText.fitCharacters(storedText(name), StoredListText.PLAYER_NAME_CHARS);
        }
    }

    /**
     * A list text as its column stores it (Owner C4 B): kept exactly at or under the column's cap, otherwise shortened
     * and marked by {@link StoredListText}; never refused. The server id is checked at config load and is also the
     * names dictionary's server id, so it is never shortened here.
     */
    static String fitListText(LogList list, String text) {
        if (text == null) return null;
        return switch (list) {
            case SERVER -> text;
            case ACTION -> StoredListText.fitCharacters(text, StoredListText.ACTION_CHARS);
            case PLAYER -> StoredListText.fitCharacters(text, StoredListText.PLAYER_UUID_CHARS);
            case WORLD -> StoredListText.fitCharacters(text, StoredListText.WORLD_CHARS);
            case BLOCK -> StoredListText.fitUtf8Bytes(text, StoredListText.BLOCK_STATE_UTF8_BYTES);
        };
    }

    /** The cap of a list text column: characters, or (block_state) UTF-8 bytes; MySQL and PostgreSQL check it. */
    static long listColumnCap(String column) {
        return switch (column) {
            case "server_id" -> StoredListText.SERVER_ID_CHARS;
            case "action_type" -> StoredListText.ACTION_CHARS;
            case "player_uuid" -> StoredListText.PLAYER_UUID_CHARS;
            case "player_name" -> StoredListText.PLAYER_NAME_CHARS;
            case "world" -> StoredListText.WORLD_CHARS;
            case "block_state" -> StoredListText.BLOCK_STATE_UTF8_BYTES;
            default -> throw new IllegalArgumentException("not a list text column: " + column);
        };
    }

    /**
     * Tests only (own check M4): a lower block_state cap in UTF-8 bytes, so a storage test reaches the shortening path
     * with an entry under the 256 KiB single-entry limit; 0, as always outside tests, keeps the column's own cap.
     */
    volatile int blockStateCapForTest;

    /** A row's block state, shortened to the tests' lower cap when one is set ({@link ListKey} applies the column's). */
    private String blockStateText(String subjectIdentity) {
        int cap = blockStateCapForTest;
        return cap > 0 ? StoredListText.fitUtf8Bytes(storedText(subjectIdentity), cap) : subjectIdentity;
    }

    /** The cap a shortening warning names: the column's own, or the tests' lower block_state cap. */
    private long warnedCap(String column) {
        int cap = blockStateCapForTest;
        return "block_state".equals(column) && cap > 0 ? cap : listColumnCap(column);
    }

    /** The shortened texts already warned about (column + stored text), so each is warned about once, not per row. */
    private final Map<String, Boolean> shortenedTextsWarned = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 256;
        }
    };

    /**
     * Owner C4 B: a text over its column's cap is logged anyway, shortened and marked; one warning names the column
     * and the full length (once per text while it stays among the last 256 warned).
     */
    private void warnIfShortened(String column, String original, String stored) {
        if (original == null || stored == null || stored.equals(storedText(original))) return;
        synchronized (shortenedTextsWarned) {
            if (shortenedTextsWarned.put(column + '\u0000' + stored, Boolean.TRUE) != null) return;
        }
        String clean = storedText(original);
        // The stored text's beginning (made safe for the log) and its whole mark, which is plain ASCII.
        String beginning = stored.substring(0, stored.offsetByCodePoints(0,
                Math.min(stored.codePointCount(0, stored.length() - StoredListText.MARK_LENGTH), 100)));
        String preview = EventTrailDiagnostics.sanitizeLogValue(beginning, 120) + "..."
                + stored.substring(stored.length() - StoredListText.MARK_LENGTH);
        LOGGER.warn("EventTrail logged an entry whose {} is longer than the database column allows ({} characters,"
                        + " {} UTF-8 bytes; the limit is {} {}). The entry is kept, with the {} shortened to fit and"
                        + " marked: it ends in \"{}\" and a short hash of the whole text, so it stays apart from"
                        + " every other text. Stored as: {}",
                column, clean.codePointCount(0, clean.length()), StoredListText.utf8Length(clean),
                warnedCap(column), "block_state".equals(column) ? "UTF-8 bytes" : "characters", column,
                StoredListText.MARK, preview);
    }

    static String storedText(String text) {
        if (text == null) return null;
        for (int index = 0; index < text.length(); index++) {
            if (Character.isSurrogate(text.charAt(index))) {
                return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
            }
        }
        return text;
    }

    /** SHA-256 of a block state's UTF-8 bytes: the block list's unique key. */
    static byte[] blockHash(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is unavailable", missing);
        }
    }

    /** The insert order of new entries: the same for every writer, so they take the unique-key locks in one order. */
    private static final Comparator<ListKey> LIST_KEY_ORDER = Comparator
            .comparing(ListKey::text, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
            .thenComparing(ListKey::name, Comparator.nullsFirst(Comparator.<String>naturalOrder()));

    /** List ids kept in memory: read from committed list rows only, which are never deleted or changed. */
    private static final int LIST_ID_CACHE_SIZE = 100_000;

    private final Map<ListKey, Long> listIdCache = new LinkedHashMap<>(1_024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ListKey, Long> eldest) {
            return size() > LIST_ID_CACHE_SIZE;
        }
    };

    /** This server's id in the server list, once read (MySQL and PostgreSQL). */
    private volatile Long cachedServerRef;

    /**
     * Advisor condition C3: raised (first) by every {@link #forgetCachedIds}. An id read under an older value is
     * never put in a cache, so a read that raced a forget cannot bring back an id of the database before it.
     */
    private final java.util.concurrent.atomic.AtomicLong cachedIdsEpoch = new java.util.concurrent.atomic.AtomicLong();

    /** The physical connections already seen by {@link #connection} (identity of the pool's delegate; weak). */
    private final Set<Connection> seenPhysicalConnections =
            Collections.synchronizedSet(Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /**
     * Advisor condition C3: forgets every remembered list id, this server's server-list id and every name id. Called
     * on every storage (re)initialization, on a lost connection (outage) and on the first use of a new physical
     * connection (the pool replaces a dead one silently, so a database restored or replaced under a running storage
     * is seen there first): ids are read again from the database as it is now, so a row is never credited to an id
     * that names another player, world, block, name or server in it.
     */
    final void forgetCachedIds() {
        cachedIdsEpoch.incrementAndGet();
        synchronized (listIdCache) {
            cachedServerRef = null;
            listIdCache.clear();
        }
        synchronized (nameIdCache) {
            nameIdCache.clear();
        }
    }

    /** The first time a physical connection is lent, every remembered id is forgotten (see {@link #forgetCachedIds}). */
    private void forgetCachedIdsOnNewPhysicalConnection(Connection connection) {
        Connection physical;
        try {
            physical = connection.unwrap(Connection.class);
        } catch (SQLException | RuntimeException unavailable) {
            // No delegate to tell apart: the outage paths still forget.
            return;
        }
        if (physical != null && seenPhysicalConnections.add(physical)) forgetCachedIds();
    }

    /** Test seam (own check M5): how many times every remembered id was forgotten since this storage was made. */
    final long cachedIdsForgottenForTest() {
        return cachedIdsEpoch.get();
    }

    /** Test seam: forgets every cached list id (a test that rebuilds the lists under a running storage). */
    final void clearListIdCacheForTest() {
        cachedServerRef = null;
        synchronized (listIdCache) {
            listIdCache.clear();
        }
    }

    private Long cachedListId(ListKey key) {
        if (key.text() == null) return null;
        synchronized (listIdCache) {
            return listIdCache.get(key);
        }
    }

    /** A batch's list ids in row order; {@code server} is 0 on SQLite, a block id is -1 for a row without one. */
    record RowRefs(long server, long[] action, long[] player, long[] world, long[] block) {
        RowRefs slice(int from, int to) {
            return new RowRefs(server, java.util.Arrays.copyOfRange(action, from, to),
                    java.util.Arrays.copyOfRange(player, from, to), java.util.Arrays.copyOfRange(world, from, to),
                    java.util.Arrays.copyOfRange(block, from, to));
        }
    }

    /**
     * The list step of a write (DB size A), like the names step and right after it: on {@code connection} in
     * auto-commit mode BEFORE the row transaction, every server, action, player (with name), world and block state of
     * {@code rows} gets its list id. Entries not cached are read; those still missing are inserted if absent (sorted,
     * so concurrent writers take the unique-key locks in one order), committed by auto-commit, and read again by a new
     * statement, which sees an entry another writer committed in the meantime. An entry without exactly one id after
     * that fails the write before any row is written; a lock wait or deadlock here is retried like any write. A text
     * over its column's cap is never refused: it is stored shortened and marked, with one warning (Owner C4 B). Any
     * other database refusal of an entry fails the write as the log INSERT did before.
     */
    final RowRefs resolveRowRefs(Connection connection, List<SchemaV1Row> rows, NameStatements seam,
                                 int timeoutSeconds) throws SQLException {
        long server = usesServerIdColumn() ? resolveServerRef(connection, seam, timeoutSeconds) : 0L;
        Map<LogList, Set<ListKey>> wanted = new EnumMap<>(LogList.class);
        for (SchemaV1Row row : rows) {
            ListKey action = new ListKey(LogList.ACTION, row.actionCode(), null);
            ListKey player = new ListKey(LogList.PLAYER, row.indexedUuid(), row.indexedName());
            ListKey world = new ListKey(LogList.WORLD, row.dimensionId(), null);
            // Owner C4 B: a text over its cap is stored shortened and marked, never refused; one warning says so.
            warnIfShortened("action_type", row.actionCode(), action.text());
            warnIfShortened("player_uuid", row.indexedUuid(), player.text());
            warnIfShortened("player_name", row.indexedName(), player.name());
            warnIfShortened("world", row.dimensionId(), world.text());
            wanted.computeIfAbsent(LogList.ACTION, ignored -> new HashSet<>()).add(action);
            wanted.computeIfAbsent(LogList.PLAYER, ignored -> new HashSet<>()).add(player);
            wanted.computeIfAbsent(LogList.WORLD, ignored -> new HashSet<>()).add(world);
            if (row.subjectIdentity() != null) {
                ListKey block = new ListKey(LogList.BLOCK, blockStateText(row.subjectIdentity()), null);
                warnIfShortened("block_state", row.subjectIdentity(), block.text());
                wanted.computeIfAbsent(LogList.BLOCK, ignored -> new HashSet<>()).add(block);
            }
        }
        Map<ListKey, Long> ids = new HashMap<>();
        for (LogList list : ROW_LISTS) {
            Set<ListKey> keys = wanted.get(list);
            if (keys != null) ids.putAll(resolveListIds(connection, list, server, keys, seam, timeoutSeconds));
        }
        int count = rows.size();
        long[] action = new long[count];
        long[] player = new long[count];
        long[] world = new long[count];
        long[] block = new long[count];
        for (int index = 0; index < count; index++) {
            SchemaV1Row row = rows.get(index);
            action[index] = requireListId(ids, new ListKey(LogList.ACTION, row.actionCode(), null));
            player[index] = requireListId(ids, new ListKey(LogList.PLAYER, row.indexedUuid(), row.indexedName()));
            world[index] = requireListId(ids, new ListKey(LogList.WORLD, row.dimensionId(), null));
            block[index] = row.subjectIdentity() == null ? -1L
                    : requireListId(ids, new ListKey(LogList.BLOCK, blockStateText(row.subjectIdentity()), null));
        }
        return new RowRefs(server, action, player, world, block);
    }

    private static long requireListId(Map<ListKey, Long> ids, ListKey key) throws SQLException {
        Long id = ids.get(key);
        if (id == null) throw new SQLException("EventTrail write is missing a name list id");
        return id;
    }

    private long resolveServerRef(Connection connection, NameStatements seam, int timeoutSeconds)
            throws SQLException {
        Long cached = cachedServerRef;
        if (cached != null) return cached;
        long epoch = cachedIdsEpoch.get();
        ListKey key = new ListKey(LogList.SERVER, serverId, null);
        long id = requireListId(resolveListIds(connection, LogList.SERVER, 0L, Set.of(key), seam, timeoutSeconds),
                key);
        synchronized (listIdCache) {
            // C3: kept only when no forget came in between.
            if (cachedIdsEpoch.get() == epoch) cachedServerRef = id;
        }
        return id;
    }

    /** One list's ids of {@code keys} (see {@link #resolveRowRefs}); {@code server} scopes a per-server list. */
    final Map<ListKey, Long> resolveListIds(Connection connection, LogList list, long server, Collection<ListKey> keys,
                                            NameStatements seam, int timeoutSeconds) throws SQLException {
        Map<ListKey, Long> ids = new HashMap<>();
        List<ListKey> missing = new ArrayList<>();
        long epoch = cachedIdsEpoch.get();
        synchronized (listIdCache) {
            for (ListKey key : keys) {
                Long cached = list == LogList.SERVER || key.text() == null ? null : listIdCache.get(key);
                if (cached != null) ids.put(key, cached);
                else missing.add(key);
            }
        }
        if (missing.isEmpty()) return ids;
        if (!connection.getAutoCommit()) {
            throw new SQLException("EventTrail list step needs an auto-commit connection");
        }
        missing.sort(LIST_KEY_ORDER);
        readListIds(connection, list, server, missing, ids, seam, timeoutSeconds);
        List<ListKey> absent = new ArrayList<>();
        for (ListKey key : missing) {
            if (!ids.containsKey(key)) absent.add(key);
        }
        if (!absent.isEmpty()) {
            for (int from = 0; from < absent.size(); from += NAME_STATEMENT_KEYS) {
                List<ListKey> part = absent.subList(from, Math.min(absent.size(), from + NAME_STATEMENT_KEYS));
                PreparedStatement insert = connection.prepareStatement(insertListEntriesSql(list, part.size()));
                try (insert) {
                    seam.register(insert);
                    insert.setQueryTimeout(timeoutSeconds);
                    int i = 1;
                    for (ListKey key : part) {
                        if (listHasServer(list)) insert.setLong(i++, server);
                        if (list.hashed()) insert.setBytes(i++, key.text() == null ? null : blockHash(key.text()));
                        insert.setString(i++, key.text());
                        if (list == LogList.PLAYER) insert.setString(i++, key.name());
                    }
                    insert.executeUpdate();
                } finally {
                    seam.clear(insert);
                }
            }
            readListIds(connection, list, server, absent, ids, seam, timeoutSeconds);
        }
        for (ListKey key : missing) {
            if (!ids.containsKey(key)) {
                throw new SQLException("EventTrail could not read the " + list.baseName + " list id of a write, so"
                        + " the write was not made");
            }
        }
        if (list != LogList.SERVER) {
            synchronized (listIdCache) {
                // C3: kept only when no forget came in between.
                if (cachedIdsEpoch.get() == epoch) {
                    for (ListKey key : missing) listIdCache.put(key, ids.get(key));
                }
            }
        }
        return ids;
    }

    /**
     * Reads the list ids of {@code keys} (those present) into {@code ids}, by the list's first text column (a player:
     * the UUID, then the name is checked here; a block: the text's hash). Exact text only; an entry read twice fails.
     */
    private void readListIds(Connection connection, LogList list, long server, List<ListKey> keys,
                             Map<ListKey, Long> ids, NameStatements seam, int timeoutSeconds) throws SQLException {
        Set<ListKey> wanted = new HashSet<>(keys);
        List<String> lookups = new ArrayList<>(new LinkedHashSet<>(keys.stream()
                .map(ListKey::text).filter(java.util.Objects::nonNull).toList()));
        String lookupColumn = list.hashed() ? "block_hash" : list.textColumns.getFirst();
        String parameter = list.hashed() ? "?" : listTextParameterSql();
        for (int from = 0; from < lookups.size(); from += NAME_STATEMENT_KEYS) {
            List<String> part = lookups.subList(from, Math.min(lookups.size(), from + NAME_STATEMENT_KEYS));
            StringBuilder sql = new StringBuilder("SELECT ").append(list.idColumn);
            for (String column : list.textColumns) sql.append(", ").append(column);
            sql.append(" FROM ").append(listTableName(list)).append(" WHERE ");
            if (listHasServer(list)) sql.append("server_ref = ? AND ");
            sql.append(lookupColumn).append(" IN (");
            for (int index = 0; index < part.size(); index++) sql.append(index == 0 ? "" : ", ").append(parameter);
            sql.append(')');
            PreparedStatement select = connection.prepareStatement(sql.toString());
            try (select) {
                seam.register(select);
                select.setQueryTimeout(timeoutSeconds);
                int i = 1;
                if (listHasServer(list)) select.setLong(i++, server);
                for (String text : part) {
                    if (list.hashed()) select.setBytes(i++, blockHash(text));
                    else select.setString(i++, text);
                }
                try (ResultSet result = select.executeQuery()) {
                    while (result.next()) {
                        long id = result.getLong(1);
                        ListKey found = new ListKey(list, result.getString(2),
                                list == LogList.PLAYER ? result.getString(3) : null);
                        // Exact text only: a collation that matched another spelling would be a wrong id.
                        if (!wanted.contains(found)) continue;
                        if (ids.put(found, id) != null) {
                            throw new SQLException("EventTrail name list '" + listTableName(list)
                                    + "' holds an entry twice");
                        }
                    }
                }
            } finally {
                seam.clear(select);
            }
        }
    }

    // ---- reading through the lists

    /** {@code <log table> lg} and every list's LEFT JOIN: the source of a full row read. */
    final String allListsSource() {
        StringBuilder from = new StringBuilder(tableName()).append(" lg");
        for (LogList list : ROW_LISTS) appendListJoin(from, list);
        return from.toString();
    }

    /**
     * {@code <log table> lg} with the LEFT JOINs of the lists whose text columns {@code sqlParts} name (a COUNT or a
     * probe that names none reads the log table alone). Every list id a row holds is in its list, so each LEFT JOIN
     * finds exactly one entry (none for a row without a block state, which then reads NULL as before); a join left
     * out wrongly fails loudly with an unknown column, never with other rows.
     */
    final String logSource(String... sqlParts) {
        String text = String.join(" ", sqlParts);
        StringBuilder from = new StringBuilder(tableName()).append(" lg");
        for (LogList list : ROW_LISTS) {
            if (list.namedIn(text)) appendListJoin(from, list);
        }
        return from.toString();
    }

    private void appendListJoin(StringBuilder from, LogList list) {
        from.append(" LEFT JOIN ").append(listTableName(list)).append(' ').append(list.alias).append(" ON ")
                .append(list.alias).append('.').append(list.idColumn).append(" = lg.").append(list.idColumn);
    }

    /** This server's list id: bound when known, otherwise the server list's subquery (no entry: NULL, no row). */
    private void appendServerRefValue(StringBuilder sql, List<Object> params) {
        Long cached = cachedServerRef;
        if (cached != null) {
            sql.append('?');
            params.add(cached);
            return;
        }
        appendServerRefByName(sql, params);
    }

    /**
     * This server's list id as the database that runs the statement knows it, never the remembered one. Every delete
     * uses it: while a server is moved to another database, older connections still reach the first one, and the id
     * remembered from there can be another server's in the second.
     */
    private void appendServerRefByName(StringBuilder sql, List<Object> params) {
        sql.append("(SELECT s2.server_ref FROM ").append(listTableName(LogList.SERVER))
                .append(" s2 WHERE s2.server_id = ").append(listTextParameterSql()).append(')');
        params.add(serverId);
    }

    /** {@code lg.world_ref = <the world's id>}: bound when cached, otherwise the world list's subquery. */
    private void appendWorldRef(StringBuilder sql, List<Object> params, String requestedWorld) {
        sql.append("lg.world_ref = ");
        // Owner C4 B: a dimension id over its cap is searched as it is stored (shortened and marked).
        String world = requestedWorld == null ? null : new ListKey(LogList.WORLD, requestedWorld, null).text();
        Long cached = world == null ? null : cachedListId(new ListKey(LogList.WORLD, world, null));
        if (cached != null) {
            sql.append('?');
            params.add(cached);
            return;
        }
        sql.append("(SELECT w2.world_ref FROM ").append(listTableName(LogList.WORLD)).append(" w2 WHERE ");
        if (listHasServer(LogList.WORLD)) {
            sql.append("w2.server_ref = ");
            appendServerRefValue(sql, params);
            sql.append(" AND ");
        }
        sql.append("w2.world = ").append(listTextParameterSql()).append(')');
        params.add(world);
    }

    /**
     * {@code lg.action_ref = v} for one stored action code, {@code lg.action_ref IN (v, ...)} for more: each v the
     * cached id, or the action list's subquery (an action never stored gives NULL, which matches no row).
     */
    private void appendActionRefs(StringBuilder sql, List<Object> params, List<String> codes) {
        if (codes.isEmpty()) throw new IllegalArgumentException("no action");
        sql.append(codes.size() == 1 ? "lg.action_ref = " : "lg.action_ref IN (");
        for (int index = 0; index < codes.size(); index++) {
            if (index > 0) sql.append(", ");
            String code = codes.get(index);
            Long cached = cachedListId(new ListKey(LogList.ACTION, code, null));
            if (cached != null) {
                sql.append('?');
                params.add(cached);
            } else {
                sql.append("(SELECT a2.action_ref FROM ").append(listTableName(LogList.ACTION))
                        .append(" a2 WHERE a2.action_type = ").append(listTextParameterSql()).append(')');
                params.add(code);
            }
        }
        if (codes.size() != 1) sql.append(')');
    }

    private void appendActions(StringBuilder sql, List<Object> params, List<AuditAction> actions) {
        appendActionRefs(sql, params, actions.stream().map(AuditAction::storageCode).toList());
    }

    /** {@code lg.player_ref IN (<this server's entries of the UUID, under every name>)}. */
    private void appendPlayerUuidRefs(StringBuilder sql, List<Object> params, String playerUuid) {
        sql.append("lg.player_ref IN (SELECT p2.player_ref FROM ").append(listTableName(LogList.PLAYER))
                .append(" p2 WHERE ");
        if (listHasServer(LogList.PLAYER)) {
            sql.append("p2.server_ref = ");
            appendServerRefValue(sql, params);
            sql.append(" AND ");
        }
        sql.append("p2.player_uuid = ").append(listTextParameterSql()).append(')');
        params.add(playerUuid);
    }

    /** Two bound values: canonical prefix character count, then the exact ASCII prefix. */
    protected String containerAccessPhaseComparisonSql() {
        throw new IllegalStateException("Storage backend must provide exact container-phase comparison");
    }

    // ------------------------------------------------------------------ T31-R4 search text (SearchFold)

    /** False only after the startup self-test found this backend's search SQL unusable. */
    private volatile boolean searchSqlUsable = true;
    private volatile String searchTextLimitation;

    /**
     * T31-R4. SQL for {@link SearchFold#asciiNeedleView(String)} of a stored text expression, compared exactly
     * with one folded ASCII needle bound through {@link #searchNeedleSql()}. It may repeat the expression. Its
     * lower case must map ASCII letters to their ASCII lower case and must never map a non-ASCII character to
     * ASCII; it may change other non-ASCII characters (MySQL's LOWER under utf8mb4_bin does), because their
     * bytes can never match an ASCII needle. U+0130 and U+212A, the only characters whose simple lower case is
     * ASCII, are replaced before the lower case. The default is SQLite's, whose lower() folds ASCII letters only
     * (recheck-01 NIT-1).
     */
    protected String asciiNeedleFoldSql(String textExpression) {
        return "replace(lower(replace(replace(" + textExpression + ", char(304), 'I'), char(8490), 'K')),"
                + " 'i' || char(775), 'i')";
    }

    /**
     * T31-R4 (fix F-A). SQL for the ASCII lower case of a stored text expression that {@link #nonAsciiTextSql}
     * found to hold only ASCII characters. On such text it must give exactly what {@link #asciiNeedleFoldSql}
     * gives (same characters, same collation and type for the comparison), only more cheaply: the fold's
     * replacements are no-ops there because each replaced sequence holds a non-ASCII character. The default is
     * SQLite's lower(), which folds ASCII letters only (HEAD's form).
     */
    protected String asciiTextLowerSql(String textExpression) {
        return "lower(" + textExpression + ")";
    }

    /** Placeholder for one folded ASCII needle or LIKE pattern compared with {@link #asciiNeedleFoldSql}. */
    protected String searchNeedleSql() {
        return "?";
    }

    /**
     * T31-R4. SQL that is true when a stored text expression holds a non-ASCII character; may repeat it. It
     * must hold no placeholder. Fix F-A also uses it as the guard of {@link #appendAsciiNeedleTerms}: wherever
     * it is false the text must be pure ASCII (it may be true for some ASCII text, which only costs time).
     */
    protected String nonAsciiTextSql(String textExpression) {
        // SQLite: more bytes than characters. A NUL also counts, which only sends the row to the Java check
        // (and, as the F-A guard, to the fold branch).
        return "length(CAST(" + textExpression + " AS BLOB)) <> length(" + textExpression + ")";
    }

    /**
     * T31-R4 fix F-A: the one SQL form in which ASCII needles meet one stored text expression. Lookups
     * ({@link #appendTextPredicate}) and the startup self-test ({@link #searchSelfTestStatement()}) both build
     * it here, so the self-test runs exactly what lookups run. The guard {@link #nonAsciiTextSql} is evaluated
     * once per row: text holding a non-ASCII character is compared through {@link #asciiNeedleFoldSql}, pure
     * ASCII text through the cheaper {@link #asciiTextLowerSql}, which gives the same value there. Appends
     * {@code CASE WHEN guard THEN (fold OP ? OR ...) ELSE (lower OP ? OR ...) END} and binds every needle
     * twice: all needles in order for the THEN branch, then all needles in the same order for the ELSE branch.
     * OP is {@code =} for equality, otherwise {@code LIKE ? ESCAPE '!'} with {@link #literalLikePattern}.
     */
    final void appendAsciiNeedleTerms(StringBuilder sql, List<Object> params, String textExpression,
                                      List<String> asciiNeedles, boolean equality) {
        if (asciiNeedles.isEmpty()) throw new IllegalArgumentException("no ASCII needle");
        sql.append("CASE WHEN ").append(nonAsciiTextSql(textExpression)).append(" THEN (");
        appendNeedleComparisons(sql, asciiNeedleFoldSql(textExpression), asciiNeedles.size(), equality);
        sql.append(") ELSE (");
        appendNeedleComparisons(sql, asciiTextLowerSql(textExpression), asciiNeedles.size(), equality);
        sql.append(") END");
        for (int branch = 0; branch < 2; branch++) {
            for (String needle : asciiNeedles) params.add(equality ? needle : literalLikePattern(needle));
        }
    }

    private void appendNeedleComparisons(StringBuilder sql, String textView, int needles, boolean equality) {
        for (int index = 0; index < needles; index++) {
            if (index > 0) sql.append(" OR ");
            sql.append(textView).append(equality ? " = " : " LIKE ").append(searchNeedleSql());
            if (!equality) sql.append(" ESCAPE '!'");
        }
    }

    /** How the search self-test binds one text value. */
    protected String searchSelfTestTextSql() {
        return "?";
    }

    /**
     * Lane xn (review-01 MINOR-1). SQL that is true when a stored text expression contains one literal
     * {@link #literalLikePattern} pattern, bound through its one placeholder: the {@code name:} prefilter term.
     * It may answer true for more texts than a byte search would (SQLite's LIKE folds ASCII case), never for
     * fewer, because the Java check decides every candidate. Lookups ({@link #appendExactNamePredicate}) and the
     * startup self-test ({@link #exactNameSelfTestStatement()}) both build it here, so the self-test runs the
     * lookup's SQL form; a backend on which that form misses a literal match sends every text filter to the Java
     * check. The self-test runs the form over bound text ({@link #searchSelfTestTextSql()}), not over
     * {@code extra_data}, so it does not exercise a collation the operator set on that column (lane xn r3,
     * re-check NIT-C). That matters on PostgreSQL only: MySQL's form is byte-wise whatever the column's
     * collation; on PostgreSQL a nondeterministic column collation makes LIKE fail loudly before version 18 and
     * match a superset (more candidates only) from 18. The default is the plain LIKE (SQLite; PostgreSQL, whose
     * deterministic collations compare LIKE exactly).
     */
    protected String exactNameLikeSql(String textExpression) {
        return textExpression + " LIKE ? ESCAPE '!'";
    }

    /** Null when lookup text filters run as designed; otherwise why every text filter is checked in Java. */
    public final String searchTextLimitation() {
        return searchTextLimitation;
    }

    /** From now on every text filter is decided by the Java check: still exact, but it reads more rows. */
    final void disableSearchSql(String reason) {
        searchSqlUsable = false;
        searchTextLimitation = "lookup text filters are checked in Java on this " + getBackendName()
                + " database because " + reason;
        LOGGER.warn("EventTrail {}. Lookup results stay exact; text-filtered lookups read more rows.",
                searchTextLimitation);
    }

    /**
     * Fix F-A: positive cases on pure ASCII text, run after {@link SearchFold#SELF_TESTS} (as cases 8 and 9),
     * so the ELSE branch of {@link #appendAsciiNeedleTerms} is proven to lower 'I' and 'K' to ASCII and to
     * match literal '_' and '%' (SELF_TESTS' ASCII texts only expect "no match").
     */
    static final List<SearchFold.SelfTest> ASCII_BRANCH_SELF_TESTS = List.of(
            new SearchFold.SelfTest("PLAIN Item KIT", SearchFold.SelfTestForm.EQUALS, "plain item kit", true),
            new SearchFold.SelfTest("x MINE_ITEM%1 IK y", SearchFold.SelfTestForm.CONTAINS, "mine_item%1 ik", true));
    static final List<SearchFold.SelfTest> FOLD_BRANCH_SELF_TESTS = List.of(
            new SearchFold.SelfTest("\u0130tem ", SearchFold.SelfTestForm.EQUALS, "item", false),
            new SearchFold.SelfTest("\u0130 mineitemX1", SearchFold.SelfTestForm.CONTAINS, "mineitem_1", false));

    /** The startup self-test statement; {@code tests.get(n)} is answered by result column n + 1. */
    record SearchSelfTestStatement(String sql, List<Object> params, List<SearchFold.SelfTest> tests) {
        SearchSelfTestStatement {
            params = Collections.unmodifiableList(new ArrayList<>(params));
            tests = List.copyOf(tests);
        }
    }

    /**
     * Builds the startup self-test over {@link SearchFold#SELF_TESTS} then {@link #ASCII_BRANCH_SELF_TESTS}:
     * EQUALS and CONTAINS cases through {@link #appendAsciiNeedleTerms} (the production form, both branches),
     * NON_ASCII cases through {@link #nonAsciiTextSql} (the production guard and candidate term).
     */
    final SearchSelfTestStatement searchSelfTestStatement() {
        List<SearchFold.SelfTest> tests = new ArrayList<>(SearchFold.SELF_TESTS);
        tests.addAll(ASCII_BRANCH_SELF_TESTS);
        tests.addAll(FOLD_BRANCH_SELF_TESTS);
        StringBuilder sql = new StringBuilder("SELECT ");
        StringBuilder values = new StringBuilder();
        List<Object> params = new ArrayList<>();
        List<Object> texts = new ArrayList<>();
        for (int index = 0; index < tests.size(); index++) {
            SearchFold.SelfTest test = tests.get(index);
            String text = "v.t" + index;
            if (index > 0) {
                sql.append(", ");
                values.append(", ");
            }
            sql.append("CASE WHEN ");
            switch (test.form()) {
                case EQUALS -> appendAsciiNeedleTerms(sql, params, text, List.of(test.needle()), true);
                case CONTAINS -> appendAsciiNeedleTerms(sql, params, text, List.of(test.needle()), false);
                case NON_ASCII -> sql.append(nonAsciiTextSql(text));
            }
            sql.append(" THEN 1 ELSE 0 END");
            values.append(searchSelfTestTextSql()).append(" AS t").append(index);
            texts.add(test.text());
        }
        sql.append(" FROM (SELECT ").append(values).append(") v");
        params.addAll(texts);
        return new SearchSelfTestStatement(sql.toString(), params, tests);
    }

    /** Lane xn r2: an access-payload SNBT name with both quote kinds, '\', '!', '%', '_' and a 4-byte character. */
    static final String EXACT_NAME_SELF_TEST_SNBT_NAME = "Dogs' \"Loot\" \\ !%_ " + Character.toString(0x1F4E6);
    /** Lane xn r2: a binary-payload name one of whose base64url fragments holds both '_' and '-'. */
    static final String EXACT_NAME_SELF_TEST_BINARY_NAME =
            "Xn Self-Test " + Character.toString(0xFF) + "?" + Character.toString(0xFF) + ">";

    /** Lane xn r2: one exact-name self-test case: a stored text and the literal it contains. */
    record ExactNameSelfTest(String text, String literal) {
        ExactNameSelfTest {
            if (!text.contains(literal)) {
                throw new IllegalArgumentException("An exact-name self-test case must contain its literal");
            }
        }
    }

    /**
     * Lane xn r2 (review-01 MINOR-1): the {@code name:} prefilter's needles as lookups build them
     * ({@link LoggedNameFilter}) inside stored-looking text. Positive cases only: the prefilter is a necessary
     * condition, so a backend that answers "contains" for more texts only costs time, while one that misses a
     * literal match would lose rows. Built on each call (not at class load), so loading this class never needs
     * the Minecraft NBT classes.
     */
    static List<ExactNameSelfTest> exactNameSelfTests() {
        List<ExactNameSelfTest> tests = new ArrayList<>();
        String needle = new LoggedNameFilter(EXACT_NAME_SELF_TEST_SNBT_NAME).accessPayloadNeedle();
        tests.add(new ExactNameSelfTest("{actor:\"Xn\",display:" + needle + ",phase:\"open\"}", needle));
        for (String fragment : LoggedNameFilter.fragmentsOf(EXACT_NAME_SELF_TEST_BINARY_NAME)) {
            tests.add(new ExactNameSelfTest("AbC" + fragment + "Q", fragment));
        }
        return List.copyOf(tests);
    }

    /** The exact-name self-test statement; {@code tests.get(n)} is answered by result column n + 1. */
    record ExactNameSelfTestStatement(String sql, List<Object> params, List<ExactNameSelfTest> tests) {
        ExactNameSelfTestStatement {
            params = Collections.unmodifiableList(new ArrayList<>(params));
            tests = List.copyOf(tests);
        }
    }

    /**
     * Lane xn r2: {@code CASE WHEN} {@link #exactNameLikeSql} {@code THEN 1 ELSE 0 END} per case over the texts
     * bound as {@link #searchSelfTestTextSql()}; binds every LIKE pattern in case order, then every text.
     */
    final ExactNameSelfTestStatement exactNameSelfTestStatement() {
        List<ExactNameSelfTest> tests = exactNameSelfTests();
        StringBuilder sql = new StringBuilder("SELECT ");
        StringBuilder values = new StringBuilder();
        List<Object> params = new ArrayList<>();
        List<Object> texts = new ArrayList<>();
        for (int index = 0; index < tests.size(); index++) {
            if (index > 0) {
                sql.append(", ");
                values.append(", ");
            }
            sql.append("CASE WHEN ").append(exactNameLikeSql("v.t" + index)).append(" THEN 1 ELSE 0 END");
            params.add(literalLikePattern(tests.get(index).literal()));
            values.append(searchSelfTestTextSql()).append(" AS t").append(index);
            texts.add(tests.get(index).text());
        }
        sql.append(" FROM (SELECT ").append(values).append(") v");
        params.addAll(texts);
        return new ExactNameSelfTestStatement(sql.toString(), params, tests);
    }

    /**
     * T31-R4 startup self-test, after the schema and before reads are admitted: runs this backend's exact
     * production forms ({@link #searchSelfTestStatement()}), then the exact-name prefilter's form (lane xn r2,
     * {@link #exactNameSelfTestStatement()}). Never throws. A failure or a wrong answer sends every text filter,
     * {@code name:} included, to the Java check ({@link #disableSearchSql(String)}).
     */
    final void verifySearchTextSql() {
        String problem = null;
        try {
            SearchSelfTestStatement selfTest = searchSelfTestStatement();
            ExactNameSelfTestStatement nameTest = exactNameSelfTestStatement();
            try (Connection connection = connection()) {
                problem = selfTestProblem(connection, selfTest.sql(), selfTest.params(),
                        selfTest.tests().stream().map(SearchFold.SelfTest::expected).toList(), "");
                if (problem == null) {
                    problem = selfTestProblem(connection, nameTest.sql(), nameTest.params(),
                            Collections.nCopies(nameTest.tests().size(), Boolean.TRUE), "exact-name ");
                }
            }
        } catch (SQLException | RuntimeException failure) {
            problem = "its self-test failed (" + EventTrailDiagnostics.safeFailureSummary(failure) + ")";
        }
        if (problem != null) disableSearchSql(problem);
    }

    /** Runs one self-test statement; null when every result column gives its expected answer. */
    private static String selfTestProblem(Connection connection, String sql, List<Object> params,
                                          List<Boolean> expected, String kind) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(5);
            bind(statement, params);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return "its " + kind + "self-test returned no row";
                for (int index = 0; index < expected.size(); index++) {
                    if ((result.getInt(index + 1) == 1) != expected.get(index)) {
                        return kind + "self-test case " + index + " answered wrongly";
                    }
                }
            }
        }
        return null;
    }

    private SchemaState establishSchema(Connection connection) throws SQLException {
        for (int failedAttempts = 0; ; failedAttempts++) {
            try {
                return establishSchemaAttempt(connection);
            } catch (SQLException failure) {
                if (!prepareSchemaRetry(failure, failedAttempts + 1)) {
                    throw failure;
                }
            }
        }
    }

    /**
     * Gives a backend bounded opportunities to retry an entire rolled-back
     * schema attempt. The default remains fail-fast because external backends
     * serialize initialization with advisory locks.
     */
    protected boolean prepareSchemaRetry(SQLException failure, int failedAttempts)
            throws SQLException {
        return false;
    }

    private SchemaState establishSchemaAttempt(Connection connection) throws SQLException {
        prepareSchemaConnection(connection);
        boolean originalAutoCommit = connection.getAutoCommit();
        boolean schemaLockAcquired = false;
        Throwable failure = null;
        try {
            if (originalAutoCommit) connection.setAutoCommit(false);
            acquireSchemaLock(connection);
            schemaLockAcquired = true;
            boolean versionTableExists = findTable(connection, SCHEMA_VERSION_TABLE) != null;
            boolean logTableExists = findTable(connection, tableName()) != null;

            if (versionTableExists != logTableExists) {
                throw new SQLException(
                        "EventTrail database schema is partial: its schema-version and log tables must either both exist or both be absent."
                                + partialSchemaAdvice());
            }

            // A key or names table left without its log and version tables would be adopted by the fresh path with
            // keys for rows that are gone; it is a partial schema too (never repaired).
            if (!versionTableExists && (findTable(connection, thingKeyTableName()) != null
                    || findTable(connection, thingNameTableName()) != null)) {
                throw new SQLException(
                        "EventTrail database schema is partial: its searchable-name table exists without the schema-version and log tables."
                                + partialSchemaAdvice());
            }
            if (!versionTableExists) {
                for (LogList list : activeLists()) {
                    if (findTable(connection, listTableName(list)) != null) {
                        throw new SQLException("EventTrail database schema is partial: its name list '"
                                + listTableName(list) + "' exists without the schema-version and log tables."
                                + partialSchemaAdvice());
                    }
                }
            }

            SchemaState state;
            if (!versionTableExists) {
                // Advisor MINOR-2: whatever the backend must have to create every table is checked before the first
                // CREATE, so a server that lacks it is refused with nothing made (MySQL cannot roll DDL back).
                checkBeforeFreshSchema(connection);
                createSchemaVersionTable(connection);
                try (Statement statement = connection.createStatement()) {
                    statement.execute(createLogTableSql());
                    statement.execute(createThingNameTableSql());
                    statement.execute(createThingKeyTableSql());
                    for (LogList list : activeLists()) statement.execute(createListTableSql(list));
                }
                validateSchemaVersionTable(connection);
                validateCurrentSchema(connection);
                ensureSchemaIndexes(connection);
                ensureIndexes(connection, thingKeyTableName(), thingKeyIndexes());
                validateSchemaIndexes(connection);
                validateThingKeyIndexes(connection);
                recordSchemaVersion(connection, CURRENT_SCHEMA_VERSION);
                recordThingKeyRulesVersion(connection);
                state = SchemaState.FRESH;
            } else {
                // Read-only until the version is known: a version 1 database is refused before any DDL.
                validateSchemaVersionTable(connection);
                Integer recordedVersion = readSchemaVersion(connection);
                // Own check M1: a version table without the 'logs' marker is never repaired either; the refusal
                // says the same next step as a partial schema.
                if (recordedVersion == null) {
                    throw new SQLException(MISSING_SCHEMA_MARKER_MESSAGE + partialSchemaAdvice());
                }
                validateRecordedSchemaVersion(recordedVersion);
                validateCurrentSchema(connection);
                validateSchemaIndexes(connection);
                validateThingKeyIndexes(connection);
                validateThingKeyRulesVersion(readComponentVersion(connection, THING_KEYS_COMPONENT));
                state = SchemaState.CURRENT;
            }

            connection.commit();
            return state;
        } catch (SQLException | RuntimeException schemaFailure) {
            failure = schemaFailure;
            try {
                if (!connection.getAutoCommit()) connection.rollback();
            } catch (SQLException rollbackFailure) {
                schemaFailure.addSuppressed(rollbackFailure);
            }
            throw schemaFailure;
        } finally {
            SQLException cleanupFailure = null;
            if (schemaLockAcquired) {
                try {
                    releaseSchemaLock(connection);
                } catch (SQLException releaseFailure) {
                    cleanupFailure = releaseFailure;
                }
            }
            try {
                if (connection.getAutoCommit() != originalAutoCommit) {
                    connection.setAutoCommit(originalAutoCommit);
                }
            } catch (SQLException restorationFailure) {
                if (cleanupFailure == null) cleanupFailure = restorationFailure;
                else cleanupFailure.addSuppressed(restorationFailure);
            }
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    /** Optional schema serialization for backends whose catalog DDL can race. */
    protected void acquireSchemaLock(Connection connection) throws SQLException {
        // External backends use advisory locks. SQLite relies on its file lock
        // and a bounded retry of the complete rolled-back schema attempt.
    }

    /** Releases a session-scoped schema lock; implementations without one are no-ops. */
    protected void releaseSchemaLock(Connection connection) throws SQLException {
        // MySQL releases its session advisory lock here.
    }

    /**
     * Advisor MINOR-2: a read-only check, on a database with no EventTrail tables, that the server has what every
     * table needs, run before the first CREATE. A refusal here leaves the database untouched. Default: nothing.
     */
    protected void checkBeforeFreshSchema(Connection connection) throws SQLException {
        // MySQL checks for the utf8mb4_0900_bin collation; SQLite and PostgreSQL ("C") always have theirs.
    }

    /**
     * Advisor MINOR-2: the plain next step after a partial-schema refusal, appended to its message. EventTrail never
     * repairs a partial schema; the admin starts it with a new, empty database.
     */
    protected String partialSchemaAdvice() {
        return " EventTrail storage stays off: start EventTrail with a new, empty database.";
    }

    private void createSchemaVersionTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(schemaVersionTableSql());
        }
    }

    void validateSchemaVersionTable(Connection connection) throws SQLException {
        TableIdentity table = findTable(connection, SCHEMA_VERSION_TABLE);
        if (table == null) {
            throw new SQLException("EventTrail database schema-version table is missing.");
        }

        Map<String, Integer> columns = readColumnTypes(connection, SCHEMA_VERSION_TABLE);
        Set<String> required = Set.of("component", "version", "updated_at");
        Set<String> missing = new LinkedHashSet<>(required);
        missing.removeAll(columns.keySet());
        if (!missing.isEmpty()) {
            throw new SQLException(
                    "EventTrail database schema-version table is missing required column(s): "
                            + String.join(", ", missing) + ".");
        }
        if (!isNumericJdbcType(columns.get("version"))
                || !isNumericJdbcType(columns.get("updated_at"))) {
            throw new SQLException(
                    "EventTrail database schema-version columns 'version' and 'updated_at' must be numeric.");
        }
        if (!hasSingleColumnUniqueKey(connection, table, "component")) {
            throw new SQLException(
                    "EventTrail database schema-version column 'component' must be a primary or unique key.");
        }
    }

    static String schemaVersionTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_schema_version (
                    component  VARCHAR(64) PRIMARY KEY,
                    version    INTEGER NOT NULL,
                    updated_at BIGINT NOT NULL
                )
                """;
    }

    private Integer readSchemaVersion(Connection connection) throws SQLException {
        return readComponentVersion(connection, SCHEMA_COMPONENT);
    }

    private Integer readComponentVersion(Connection connection, String component) throws SQLException {
        String sql = "SELECT version FROM " + SCHEMA_VERSION_TABLE + " WHERE component = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, component);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                int version = result.getInt(1);
                if (result.wasNull()) {
                    throw new SQLException("EventTrail database schema version is NULL.");
                }
                if (result.next()) {
                    throw new SQLException("EventTrail database contains duplicate "
                            + (SCHEMA_COMPONENT.equals(component) ? "log" : component) + " schema version rows.");
                }
                return version;
            }
        }
    }

    /** The refusal of a schema-version table without the 'logs' row (startup adds the partial-schema advice). */
    static final String MISSING_SCHEMA_MARKER_MESSAGE =
            "EventTrail database schema marker for component 'logs' is missing.";

    static void validateRecordedSchemaVersion(Integer version) throws SQLException {
        if (version == null) {
            throw new SQLException(MISSING_SCHEMA_MARKER_MESSAGE);
        }
        if (version == 1) {
            throw new SQLException(OLD_FORMAT_MESSAGE);
        }
        if (version < CURRENT_SCHEMA_VERSION) {
            throw new SQLException("EventTrail database schema version " + version + " is invalid.");
        }
        if (version > CURRENT_SCHEMA_VERSION) {
            throw new SQLException(
                    "EventTrail database schema version " + version
                            + " is newer than this build supports (" + CURRENT_SCHEMA_VERSION
                            + "). Update EventTrail before using this database.");
        }
    }

    /** The key-rule version row on a database with a key table: exactly {@link #THING_KEY_RULES_VERSION}. */
    static void validateThingKeyRulesVersion(Integer version) throws SQLException {
        if (version == null) {
            throw new SQLException("EventTrail database is missing its searchable-name rules version; it is"
                    + " incomplete and must be recreated.");
        }
        if (version > THING_KEY_RULES_VERSION) {
            throw new SQLException("EventTrail database searchable-name rules version " + version
                    + " is newer than this build supports (" + THING_KEY_RULES_VERSION
                    + "). Update EventTrail before using this database.");
        }
        if (version != THING_KEY_RULES_VERSION) {
            throw new SQLException("EventTrail database searchable-name rules version " + version + " is invalid.");
        }
    }

    private void recordThingKeyRulesVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(schemaVersionUpsertSql())) {
            statement.setString(1, THING_KEYS_COMPONENT);
            statement.setInt(2, THING_KEY_RULES_VERSION);
            statement.setLong(3, System.currentTimeMillis());
            statement.executeUpdate();
        }
        validateThingKeyRulesVersion(readComponentVersion(connection, THING_KEYS_COMPONENT));
    }

    /**
     * The key table (schema version 2): present, with its columns' families and nullability and its primary key.
     * Any difference is an incomplete database, refused with {@link #MISSING_KEY_TABLE_MESSAGE} or a column
     * message; it is never repaired.
     */
    void validateThingKeyTable(Connection connection) throws SQLException {
        TableIdentity names = findTable(connection, thingNameTableName());
        if (names == null) throw new SQLException(MISSING_KEY_TABLE_MESSAGE);
        Map<String, SchemaColumn> nameColumns = readSchemaColumns(connection, names);
        requireKeyColumn(nameColumns, "name_id", ColumnFamily.NUMERIC);
        requireKeyColumn(nameColumns, "thing_key", ColumnFamily.TEXT);
        if (usesServerIdColumn()) requireKeyColumn(nameColumns, "server_id", ColumnFamily.TEXT);
        if (!readPrimaryKey(connection, names).equals(List.of("name_id"))) {
            throw new SQLException("EventTrail database searchable-name table has the wrong primary key; it is"
                    + " incomplete and must be recreated.");
        }
        if (!hasOrderedUniqueKey(connection, names, thingNameUniqueKey())) {
            throw new SQLException("EventTrail database searchable-name table is missing its unique key; it is"
                    + " incomplete and must be recreated.");
        }
        validateThingKeyCollation(connection, names.schema(), names.name());
        if (usesServerIdColumn()) validateThingNameServerCollation(connection, names.schema(), names.name());
        validateThingNameIdsNeverReused(connection, names.name());

        TableIdentity table = findTable(connection, thingKeyTableName());
        if (table == null) throw new SQLException(MISSING_KEY_TABLE_MESSAGE);
        Map<String, SchemaColumn> columns = readSchemaColumns(connection, table);
        requireKeyColumn(columns, "log_id", ColumnFamily.NUMERIC);
        requireKeyColumn(columns, "name_id", ColumnFamily.NUMERIC);
        requireKeyColumn(columns, "timestamp", ColumnFamily.NUMERIC);
        if (!readPrimaryKey(connection, table).equals(thingKeyPrimaryKey())) {
            throw new SQLException("EventTrail database searchable-name table has the wrong primary key; it is"
                    + " incomplete and must be recreated.");
        }
    }

    /**
     * Own check MINOR-2: the dictionary's {@code thing_key} collation, checked at start like the log table's
     * {@code server_id}. Equality, the key ranges and the unique key go by code point, with case, accents and
     * trailing spaces all counting, only under the collation EventTrail creates (MySQL utf8mb4_0900_bin, which is
     * NO PAD, Owner 1:05 AM 12-03; PostgreSQL "C"); any other one is refused with
     * {@link #thingKeyCollationMessage}, never changed. This default checks nothing: SQLite's {@code thing_key} is
     * created without a collation clause (BINARY), and the test backends use the portable form.
     */
    protected void validateThingKeyCollation(Connection connection, String schema, String table) throws SQLException {
    }

    /**
     * Advisor condition C2: the dictionary's {@code server_id} compares byte for byte like the six list columns
     * (MySQL utf8mb4_0900_bin, NO PAD; PostgreSQL "C"), so "Survival", "survival" and "Survival " are three servers'
     * names, never one; any other collation is refused with {@link #thingNameServerCollationMessage}, never changed.
     * Read-only. This default (test backends) checks nothing.
     */
    protected void validateThingNameServerCollation(Connection connection, String schema, String table)
            throws SQLException {
    }

    /** The plain refusal of a dictionary whose {@code server_id} collation is not {@code required}. */
    static String thingNameServerCollationMessage(String table, String found, String required) {
        return "EventTrail cannot use this database: its searchable-name table '" + table + "' compares server ids"
                + " with the collation " + (found == null ? "(none)" : "'" + found + "'") + ", but EventTrail needs '"
                + required + "' there, so that every server id is compared exactly, letter for letter (\"Survival\","
                + " \"survival\" and \"Survival \" are three different servers). The table was changed outside"
                + " EventTrail or made by an earlier build. EventTrail storage stays off: start EventTrail with a new,"
                + " empty database.";
    }

    /**
     * Advisor condition C1: a dictionary id must never be handed out again once a name is removed, like a list id
     * ({@link #validateListIdsNeverReused}). MySQL AUTO_INCREMENT and PostgreSQL SERIAL never reuse one, so this
     * default checks nothing; SQLite overrides it to refuse a dictionary made without AUTOINCREMENT (read-only).
     */
    protected void validateThingNameIdsNeverReused(Connection connection, String table) throws SQLException {
    }

    /** The plain refusal of a dictionary whose {@code thing_key} collation is not {@code required}. */
    static String thingKeyCollationMessage(String table, String found, String required) {
        return "EventTrail cannot use this database: its searchable-name table '" + table + "' compares names with"
                + " the collation " + (found == null ? "(none)" : "'" + found + "'") + ", but EventTrail needs '"
                + required + "' there, so that every name is compared exactly, letter for letter. The table was"
                + " changed outside EventTrail. EventTrail storage stays off: set that table's thing_key column back"
                + " to '" + required + "', or start EventTrail with a new, empty database.";
    }

    private static List<String> readPrimaryKey(Connection connection, TableIdentity table) throws SQLException {
        TreeMap<Short, String> primary = new TreeMap<>();
        try (ResultSet result = connection.getMetaData().getPrimaryKeys(
                table.catalog(), table.schema(), table.name())) {
            while (result.next()) {
                String column = result.getString("COLUMN_NAME");
                if (column != null) primary.put(result.getShort("KEY_SEQ"), column.toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(primary.values());
    }

    /** True when some unique index of {@code table} has exactly {@code columns}, in that order. */
    private static boolean hasOrderedUniqueKey(Connection connection, TableIdentity table, List<String> columns)
            throws SQLException {
        Map<String, TreeMap<Short, String>> unique = new HashMap<>();
        try (ResultSet result = connection.getMetaData().getIndexInfo(
                table.catalog(), table.schema(), table.name(), true, false)) {
            while (result.next()) {
                String index = result.getString("INDEX_NAME");
                String column = result.getString("COLUMN_NAME");
                if (index == null || column == null || result.getBoolean("NON_UNIQUE")) continue;
                unique.computeIfAbsent(index.toLowerCase(Locale.ROOT), ignored -> new TreeMap<>())
                        .put(result.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
            }
        }
        for (TreeMap<Short, String> index : unique.values()) {
            if (List.copyOf(index.values()).equals(columns)) return true;
        }
        return false;
    }

    private static void requireKeyColumn(Map<String, SchemaColumn> columns, String name, ColumnFamily family)
            throws SQLException {
        SchemaColumn column = columns.get(name);
        if (column == null || !family.accepts(column.jdbcType())
                || column.nullability() != DatabaseMetaData.columnNoNulls) {
            throw new SQLException("EventTrail database searchable-name table column '" + name
                    + "' is missing or has the wrong type; the database is incomplete and must be recreated.");
        }
    }

    /** The key table's lookup index, required on every start. */
    private void validateThingKeyIndexes(Connection connection) throws SQLException {
        try {
            requireIndexes(connection, thingKeyTableName(), thingKeyIndexes());
        } catch (SQLException missing) {
            throw new SQLException("EventTrail database searchable-name index is missing or wrong ("
                    + missing.getMessage() + "); the database is incomplete and must be recreated.", missing);
        }
    }

    final void recordSchemaVersion(Connection connection, int version) throws SQLException {
        long updatedAt = System.currentTimeMillis();
        try (PreparedStatement statement = connection.prepareStatement(schemaVersionUpsertSql())) {
            statement.setString(1, SCHEMA_COMPONENT);
            statement.setInt(2, version);
            statement.setLong(3, updatedAt);
            statement.executeUpdate();
        }

        Integer recorded = readSchemaVersion(connection);
        validateRecordedSchemaVersion(recorded);
        if (recorded == null || recorded < version) {
            throw new SQLException(
                    "EventTrail database schema version could not be recorded as " + version + ".");
        }
    }

    private void validateCurrentSchema(Connection connection) throws SQLException {
        TableIdentity table = findTable(connection, tableName());
        if (table == null) {
            throw new SQLException(
                    "EventTrail database schema is incompatible: required table '" + tableName() + "' is missing.");
        }

        Map<String, Integer> columns = readColumnTypes(connection, tableName());
        Set<String> missing = new LinkedHashSet<>(requiredSchemaColumns(usesServerIdColumn()));
        missing.removeAll(columns.keySet());
        if (missing.contains("action_ref") && columns.containsKey("action_type")) {
            // The text-in-the-row layout of the builds before DB size A: refused plainly, never changed.
            throw new SQLException(EARLIER_LAYOUT_MESSAGE);
        }
        if (!missing.isEmpty()) {
            throw new SQLException(
                    "EventTrail database schema is incompatible: table '" + tableName()
                            + "' is missing required column(s): " + String.join(", ", missing) + ".");
        }

        Integer idType = columns.get("id");
        if (idType == null || !isNumericJdbcType(idType)) {
            throw new SQLException(
                    "EventTrail database schema is incompatible: column 'id' must be numeric.");
        }
        if (!hasSingleColumnUniqueKey(connection, table, "id")) {
            throw new SQLException(
                    "EventTrail database schema is incompatible: column 'id' must be a single-column primary or unique key.");
        }
        // DB size A: the lists first, so a backend's contract check may read the server list.
        validateListTables(connection);
        validateStorageSchemaContract(connection);
        validateThingKeyTable(connection);
    }

    /** The log table's columns (DB size A: list ids in place of the texts). */
    static Set<String> requiredSchemaColumns(boolean external) {
        LinkedHashSet<String> columns = new LinkedHashSet<>(List.of(
                "id", "timestamp", "action_ref", "player_ref",
                "world_ref", "pos_x", "pos_y", "pos_z", "block_ref", "extra_data"));
        if (external) columns.add("server_ref");
        return Collections.unmodifiableSet(columns);
    }

    private Map<String, Integer> readColumnTypes(Connection connection, String table) throws SQLException {
        Map<String, Integer> columns = new HashMap<>();
        String sql = "SELECT * FROM " + table + " WHERE 1 = 0";
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            ResultSetMetaData metadata = result.getMetaData();
            for (int i = 1; i <= metadata.getColumnCount(); i++) {
                columns.put(metadata.getColumnName(i).toLowerCase(Locale.ROOT), metadata.getColumnType(i));
            }
        }
        return columns;
    }

    private static boolean isNumericJdbcType(int jdbcType) {
        return switch (jdbcType) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT,
                    Types.NUMERIC, Types.DECIMAL -> true;
            default -> false;
        };
    }

    protected final void validateExternalColumnContract(Connection connection) throws SQLException {
        TableIdentity table = findTable(connection, tableName());
        if (table == null) {
            throw new SQLException(
                    "EventTrail external database schema is incompatible: required log table is missing.");
        }
        Map<String, SchemaColumn> columns = readSchemaColumns(connection, table);
        validateExternalColumnContract(columns);
        if (!hasSingleColumnPrimaryKey(connection, table, "id")) {
            throw new SQLException(
                    "EventTrail external database schema is incompatible: id must be the single-column primary key.");
        }
    }

    static void validateExternalColumnContract(Map<String, SchemaColumn> columns) throws SQLException {
        Set<String> missing = new LinkedHashSet<>(requiredSchemaColumns(true));
        missing.removeAll(columns.keySet());
        if (!missing.isEmpty()) {
            throw new SQLException(
                    "EventTrail external database schema is missing required column(s): "
                            + String.join(", ", missing) + ".");
        }

        requireColumn(columns, "id", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "server_ref", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "timestamp", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "action_ref", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "player_ref", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "world_ref", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "pos_x", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "pos_y", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "pos_z", ColumnFamily.NUMERIC, false);
        requireColumn(columns, "block_ref", ColumnFamily.NUMERIC, true);
        requireColumn(columns, "extra_data", ColumnFamily.TEXT, true);
    }

    private static void requireColumn(
            Map<String, SchemaColumn> columns,
            String name,
            ColumnFamily family,
            boolean nullable) throws SQLException {
        SchemaColumn column = columns.get(name);
        if (column == null || !family.accepts(column.jdbcType())) {
            throw new SQLException(
                    "EventTrail external database schema column '" + name
                            + "' has an incompatible SQL type.");
        }
        int expectedNullability = nullable
                ? DatabaseMetaData.columnNullable
                : DatabaseMetaData.columnNoNulls;
        if (column.nullability() != expectedNullability) {
            throw new SQLException(
                    "EventTrail external database schema column '" + name
                            + "' has incompatible nullability.");
        }
    }

    private Map<String, SchemaColumn> readSchemaColumns(
            Connection connection, TableIdentity table) throws SQLException {
        Map<String, SchemaColumn> columns = new HashMap<>();
        DatabaseMetaData metadata = connection.getMetaData();
        try (ResultSet result = metadata.getColumns(
                table.catalog(), table.schema(), table.name(), null)) {
            while (result.next()) {
                String name = result.getString("COLUMN_NAME");
                if (name == null) continue;
                columns.put(name.toLowerCase(Locale.ROOT), new SchemaColumn(
                        result.getInt("DATA_TYPE"),
                        result.getInt("NULLABLE"),
                        result.getString("TYPE_NAME"),
                        result.getString("COLUMN_DEF"),
                        result.getString("IS_AUTOINCREMENT"),
                        result.getString("IS_GENERATEDCOLUMN"),
                        result.getLong("COLUMN_SIZE")));
            }
        }
        return columns;
    }

    private boolean hasSingleColumnPrimaryKey(
            Connection connection, TableIdentity table, String requiredColumn) throws SQLException {
        TreeMap<Short, String> primaryColumns = new TreeMap<>();
        try (ResultSet result = connection.getMetaData().getPrimaryKeys(
                table.catalog(), table.schema(), table.name())) {
            while (result.next()) {
                String column = result.getString("COLUMN_NAME");
                if (column == null) continue;
                primaryColumns.put(
                        result.getShort("KEY_SEQ"), column.toLowerCase(Locale.ROOT));
            }
        }
        return isSingleColumnPrimaryKey(List.copyOf(primaryColumns.values()), requiredColumn);
    }

    static boolean isSingleColumnPrimaryKey(List<String> orderedColumns, String requiredColumn) {
        return orderedColumns.size() == 1
                && requiredColumn.equalsIgnoreCase(orderedColumns.getFirst());
    }

    private boolean hasSingleColumnUniqueKey(
            Connection connection, TableIdentity table, String requiredColumn) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> primaryColumns = new ArrayList<>();
        try (ResultSet result = metadata.getPrimaryKeys(table.catalog(), table.schema(), table.name())) {
            while (result.next()) {
                String column = result.getString("COLUMN_NAME");
                if (column != null) primaryColumns.add(column.toLowerCase(Locale.ROOT));
            }
        }
        if (primaryColumns.size() == 1 && requiredColumn.equals(primaryColumns.getFirst())) return true;

        Map<String, Set<String>> uniqueIndexes = new HashMap<>();
        try (ResultSet result = metadata.getIndexInfo(
                table.catalog(), table.schema(), table.name(), true, false)) {
            while (result.next()) {
                String index = result.getString("INDEX_NAME");
                String column = result.getString("COLUMN_NAME");
                if (index == null || column == null) continue;
                uniqueIndexes.computeIfAbsent(index, ignored -> new HashSet<>())
                        .add(column.toLowerCase(Locale.ROOT));
            }
        }
        return uniqueIndexes.values().stream().anyMatch(columns -> columns.equals(Set.of(requiredColumn)));
    }

    private static TableIdentity findTable(Connection connection, String expectedName) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = currentSchema(connection);
        TableIdentity found = findTable(metadata, catalog, schema, expectedName);
        if (found == null && schema != null) found = findTable(metadata, catalog, null, expectedName);
        return found;
    }

    private static TableIdentity findTable(
            DatabaseMetaData metadata, String catalog, String schema, String expectedName) throws SQLException {
        for (String pattern : List.of(
                expectedName, expectedName.toUpperCase(Locale.ROOT), expectedName.toLowerCase(Locale.ROOT))) {
            try (ResultSet result = metadata.getTables(catalog, schema, pattern, new String[]{"TABLE"})) {
                while (result.next()) {
                    String name = result.getString("TABLE_NAME");
                    if (name != null && name.equalsIgnoreCase(expectedName)) {
                        return new TableIdentity(
                                result.getString("TABLE_CAT"), result.getString("TABLE_SCHEM"), name);
                    }
                }
            }
        }
        return null;
    }

    private static String currentSchema(Connection connection) {
        try {
            return connection.getSchema();
        } catch (SQLException | AbstractMethodError ignored) {
            return null;
        }
    }

    private void logSchemaState(SchemaState state) {
        switch (state) {
            case FRESH -> LOGGER.info("EventTrail schema initialized at version {}.", CURRENT_SCHEMA_VERSION);
            case CURRENT -> LOGGER.info(
                    "EventTrail database schema version {} is current.", CURRENT_SCHEMA_VERSION);
        }
    }

    private enum SchemaState {
        FRESH,
        CURRENT
    }

    private record TableIdentity(String catalog, String schema, String name) {}

    record SchemaColumn(
            int jdbcType,
            int nullability,
            String typeName,
            String defaultValue,
            String autoIncrement,
            String generated,
            /** The driver's COLUMN_SIZE: characters for VARCHAR, bytes for MySQL TEXT types; 0 when not reported. */
            long columnSize) {
        SchemaColumn(int jdbcType, int nullability, String typeName, String defaultValue, String autoIncrement,
                     String generated) {
            this(jdbcType, nullability, typeName, defaultValue, autoIncrement, generated, 0L);
        }
    }

    protected record IndexSpec(String name, List<String> columns) {
        protected IndexSpec {
            name = name.toLowerCase(Locale.ROOT);
            columns = columns.stream()
                    .map(column -> column.toLowerCase(Locale.ROOT))
                    .toList();
        }

        String normalizedName() {
            return name.toLowerCase(Locale.ROOT);
        }
    }

    private enum ColumnFamily {
        NUMERIC {
            @Override
            boolean accepts(int jdbcType) {
                return isNumericJdbcType(jdbcType);
            }
        },
        TEXT {
            @Override
            boolean accepts(int jdbcType) {
                return switch (jdbcType) {
                    case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR,
                            Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR,
                            Types.CLOB, Types.NCLOB -> true;
                    default -> false;
                };
            }
        },
        /** The block list's hash (MySQL BINARY, PostgreSQL bytea, SQLite BLOB). */
        BINARY {
            @Override
            boolean accepts(int jdbcType) {
                return switch (jdbcType) {
                    case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> true;
                    default -> false;
                };
            }
        };

        abstract boolean accepts(int jdbcType);
    }

    protected void configureConnection(Connection connection) throws SQLException {
        // Optional backend-specific connection tuning.
    }

    protected void discardFailedConnection(HikariDataSource source, Connection connection) throws SQLException {}

    protected int consistentReadTransactionIsolation() {
        // MySQL and PostgreSQL both provide repeatable-read snapshots.
        return Connection.TRANSACTION_REPEATABLE_READ;
    }

    protected void afterAdvancedCount(Connection connection, long total) throws Exception {
        // Optional instrumentation hook invoked inside the consistent read transaction.
    }

    protected void onRetentionBatchCommitted(int deleted) {
        // Deterministic instrumentation hook; no row data is loaded into memory.
    }

    protected long retentionNanoTime() {
        return System.nanoTime();
    }

    protected void afterRetentionMaintenance(long deleted) throws Exception {
        // Optional backend maintenance must not change the committed delete count.
    }

    protected final Connection connection() throws SQLException {
        return connection(dataSource);
    }

    private Connection connection(HikariDataSource source) throws SQLException {
        if (source == null) throw new SQLException("EventTrail datasource is not initialized");
        Connection connection = source.getConnection();
        try {
            configureConnection(connection);
            if (connection.isClosed()) {
                throw new SQLException("EventTrail connection closed during configuration", "08003");
            }
            forgetCachedIdsOnNewPhysicalConnection(connection);
            return connection;
        } catch (SQLException | RuntimeException | Error setupFailure) {
            // Ownership transfers only after setup and the open-handle check.
            // Closing the logical handle keeps all physical cleanup pool-owned.
            try {
                discardFailedConnection(source, connection);
            } catch (Throwable evictionFailure) {
                if (evictionFailure != setupFailure) setupFailure.addSuppressed(evictionFailure);
            }
            try {
                connection.close();
            } catch (Throwable cleanupFailure) {
                if (cleanupFailure != setupFailure) setupFailure.addSuppressed(cleanupFailure);
            }
            throw setupFailure;
        }
    }

    /** Performs the live database ping used by /eventtrail status. */
    public final void verifyConnection(int queryTimeoutSeconds) throws SQLException {
        try {
            runRead(() -> {
                try (Connection connection = connection();
                     Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(Math.max(1, queryTimeoutSeconds));
                    return withActiveReadStatement(statement, Math.max(1, queryTimeoutSeconds), () -> {
                        try (ResultSet result = statement.executeQuery("SELECT 1")) {
                            if (!result.next()) {
                                throw new SQLException("Database health query returned no result");
                            }
                            return null;
                        }
                    });
                }
            });
        } catch (EventTrailQueryException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof SQLException sqlFailure) throw sqlFailure;
            throw new SQLException("EventTrail database health query failed", failure);
        }
    }

    /**
     * sqlite-timeout-01: runs one read statement's work (execute and read its rows) under {@code seconds}, the time
     * limit its caller just set with setQueryTimeout. MySQL and PostgreSQL leave the limit to the driver's query
     * timeout; SQLite overrides this, because its driver's query timeout is a busy timeout only. Lookup and inspect
     * reads, the explosion-part, high-water and newest-time reads and the status ping pass through here, and so do a
     * keyed search's names-dictionary read ({@code resolveKeyedFamilies}), its marker probe
     * ({@code probeUnreadableKeys}) and its key count; no write does. Startup self-tests, schema, index and
     * maintenance reads and the writer's own rereads do not (they are small or bounded).
     */
    protected <T> T runBoundedReadStatement(Statement statement, int seconds, Callable<T> work) throws Exception {
        return work.call();
    }

    /** sqlite-timeout-01: sets the configured lookup time limit on a read statement and returns it. */
    private static int lookupReadTimeLimit(Statement statement) throws SQLException {
        int seconds = EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get();
        statement.setQueryTimeout(seconds);
        return seconds;
    }

    private <T> T withActiveReadStatement(Statement statement, int seconds, CheckedSupplier<T> unbounded)
            throws Exception {
        CheckedSupplier<T> action = () -> runBoundedReadStatement(statement, seconds, unbounded::get);
        ReadOperation operation = currentReadOperation.get();
        if (operation == null) return action.get();

        operation.register(statement);
        try {
            JdbcShutdownDiagnostics.Execution execution = operation.diagnosticExecution(statement);
            if (execution == null) return action.get();
            // Reads carry only their enclosing scope, so they can be excluded as
            // different physical cancellation targets; they cannot earn write proof.
            JdbcShutdownDiagnostics.enter(execution, 0);
            try {
                T value = action.get();
                JdbcShutdownDiagnostics.returned(execution, null);
                return value;
            } catch (Exception | Error failure) {
                JdbcShutdownDiagnostics.returned(execution, failure);
                throw failure;
            }
        } finally {
            operation.clear(statement);
        }
    }

    private void cancelActiveReads() {
        List<ReadOperation> operations;
        synchronized (readLifecycleLock) {
            acceptingReads = false;
            operations = List.copyOf(activeReadOperations);
        }
        operations.forEach(ReadOperation::cancel);
        readExecutor.shutdownNow();
    }

    private boolean awaitReadExecutorShutdown() {
        try {
            return readExecutor.awaitTermination(READ_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void finishReadOperation(ReadOperation operation) {
        activeReadOperations.remove(operation);
        if (currentReadOperation.get() == operation) {
            currentReadOperation.remove();
        }
        backendOperationFinished();
    }

    private void logReadShutdownResult(boolean terminated) {
        if (!terminated) {
            LOGGER.warn(
                    "EventTrail {} database read workers did not terminate within {} seconds; " +
                            "the old storage datasource will be closed and late results cannot be published.",
                    getBackendName(), READ_SHUTDOWN_TIMEOUT_SECONDS);
        }
        int remaining = activeReadOperations.size();
        if (remaining > 0) {
            LOGGER.warn("EventTrail {} storage closed with {} read operation(s) still terminating",
                    getBackendName(), remaining);
        }
    }

    private boolean admitReadOperation(ReadOperation operation) {
        synchronized (readLifecycleLock) {
            if (!acceptingReads || !isReady() || readExecutor.isShutdown()) return false;
            activeReadOperations.add(operation);
            return true;
        }
    }

    private <T> Future<T> submitReadOperation(ReadOperation operation, CheckedSupplier<T> supplier) {
        synchronized (readLifecycleLock) {
            if (!acceptingReads || !isReady() || readExecutor.isShutdown()) {
                activeReadOperations.remove(operation);
                throw new RejectedExecutionException("EventTrail JDBC read executor is unavailable");
            }
            FutureTask<T> future = new FutureTask<>(() -> {
                if (!isReady() || operation.isCanceled()) {
                    throw EventTrailQueryException.storageUnavailable(
                            new SQLException("EventTrail storage stopped before the query began", "08003"));
                }
                return supplier.get();
            });
            operation.attach(future);
            Runnable queuedTask = () -> {
                // 6 b: QUEUED -> STARTED. If the waiting caller already gave this read up (QUEUED -> EXPIRED), it
                // has removed the tracking and released the backend itself, so the worker drops it untouched.
                if (!operation.tryStart()) return;
                operation.markWorkerStarted();
                currentReadOperation.set(operation);
                try {
                    future.run();
                } finally {
                    operation.markWorkerFinished();
                    finishReadOperation(operation);
                }
            };
            operation.attachQueuedTask(queuedTask);
            try {
                readExecutor.execute(queuedTask);
            } catch (RejectedExecutionException rejected) {
                future.cancel(false);
                activeReadOperations.remove(operation);
                throw rejected;
            }
            return future;
        }
    }

    @Override
    public final void log(AuditRecord record) {
        tryLog(record);
    }

    @Override
    public final boolean tryLog(AuditRecord record) {
        if (record == null) return false;
        // A single row is a group of one (writer-01 2.5).
        return tryLogAll(List.of(record));
    }

    /**
     * Q370 B timing seam, tests only: told, on the calling thread, when {@link #tryLogAll} reaches each point below,
     * so a test can split a slow hand-off call into its steps (encoding, the wait for {@code writeLifecycleLock}, the
     * time it is held and the spool staging and queue offer inside it, the lines after it, and the second lock in
     * {@link #publishWriteObservation}). Production never sets it: no configuration key and no command reach it, so
     * each call reads one null field and does nothing else.
     */
    interface AdmissionTiming {
        int START = 0;
        int ENCODED = 1;
        int LOCKED = 2;
        int STAGE_BEGIN = 3;
        int STAGE_END = 4;
        int OFFER_BEGIN = 5;
        int OFFER_END = 6;
        int UNLOCKED = 7;
        int PUBLISH_BEGIN = 8;
        int END = 9;
        int POINTS = 10;

        void at(int point);
    }

    /** Q370 B seam: null in production; set and cleared only by tests. */
    static volatile AdmissionTiming admissionTimingForTest;

    /**
     * Q405 re-check MINOR-C seam for {@link #tryLogAllWhenRoom}: {@code START} after its first lock (before the
     * encode) and {@code ENCODED} after the disk bytes are worked out. Null in production; its own field, so the Q370 B
     * timing tests of tryLogAll see no extra points.
     */
    static volatile AdmissionTiming whenRoomTimingForTest;

    /**
     * Admits every row of one action to the write queue, or none (writer-01 2.5; adapter design-r3 3.3 B). Every
     * row is encoded first; one malformed row rejects the group. Under {@code writeLifecycleLock}: the open check,
     * every row within the single-entry limit, the group within {@link #MAX_ROWS_PER_ACTION} rows and within the
     * whole pending-payload limit (both size refusals), all n row permits or none, and the summed payload within
     * the room left; then the group is offered as ONE queue element,
     * so the writer can only ever take it whole. Accounting stays per row; a rejected group counts its n rows in
     * the matching rejection counter and leaves every reservation as it was. A null or empty list, or a null
     * element, admits nothing and returns false.
     */
    @Override
    public final boolean tryLogAll(List<AuditRecord> records) {
        if (records == null || records.isEmpty()) return false;
        AdmissionTiming timing = admissionTimingForTest;
        if (timing != null) timing.at(AdmissionTiming.START);
        refreshBackendRestriction();

        int rowCount = records.size();
        List<SchemaV1Row> rows = new ArrayList<>(rowCount);
        long largestRowBytes = 0L;
        long groupBytes = 0L;
        for (AuditRecord record : records) {
            if (record == null) return false;
            final SchemaV1Row row;
            try {
                row = SchemaV1RowCodec.encode(record);
            } catch (IllegalArgumentException invalid) {
                // A row that fails its own encode check: the whole action is not stored. Counted with the per-row
                // refusals, so status shows it under "Dropped before admission", and warned about by action kind.
                rejectedOversizedWrites.addAndGet(rowCount);
                warnInvalidRow(record.action(), rowCount);
                return false;
            }
            long rowBytes = SchemaV1RowCodec.retainedBytes(row);
            largestRowBytes = Math.max(largestRowBytes, rowBytes);
            groupBytes = saturatedAdd(groupBytes, rowBytes);
            rows.add(row);
        }
        // Q370 B item 5: the work that grows with rows is done before writeLifecycleLock. List.copyOf of this
        // immutable copy returns it, so PendingGroup's own copy under the lock is O(1); the spool's smallest row
        // timestamp is read once here (it depends on the rows only) when a spool is set.
        List<SchemaV1Row> frozen = List.copyOf(rows);
        boolean minRowTsRead = spool != null;
        long minRowTs = minRowTsRead ? SpoolFrameCodec.minTimestamp(frozen) : 0L;
        // Owner Q397 A: the action's exact disk bytes for the spool's cap test (its frame length), worked out here,
        // before writeLifecycleLock: one pass over the rows' chars, no allocation. Only when a spool is set. Owner
        // Q405 A (check-q397 MINOR-1): -1 means "not counted"; if a spool is set by the time the lock is held (the
        // startup race), the length is worked out under it (spoolStageLocked), never taken as 0.
        long diskBytes = minRowTsRead ? SpoolFrameCodec.encodedLength(frozen) : -1L;
        if (timing != null) timing.at(AdmissionTiming.ENCODED);

        WritePressureReason pressure = null;
        DiskSpool spoolLines = null;
        try {
        synchronized (writeLifecycleLock) {
            if (timing != null) timing.at(AdmissionTiming.LOCKED);
            if (!acceptingWrites) {
                rejectedClosedWrites.addAndGet(rowCount);
                return false;
            }
            if (largestRowBytes > maxSingleEntryRetainedBytes()) {
                rejectedOversizedWrites.addAndGet(rowCount);
                pressure = WritePressureReason.OVERSIZED_ENTRY;
                return false;
            }
            if (rowCount > MAX_ROWS_PER_ACTION) {
                rejectedOversizedWrites.addAndGet(rowCount);
                pressure = WritePressureReason.OVERSIZED_ACTION;
                return false;
            }
            // An action above the whole pending-payload limit can never fit, even into an empty buffer: a size
            // refusal like the row limit above, never buffer saturation (writer-01 Advisor review AD-1).
            if (groupBytes > maxPendingPayloadBytes()) {
                rejectedOversizedWrites.addAndGet(rowCount);
                pressure = WritePressureReason.OVERSIZED_ACTION_PAYLOAD;
                return false;
            }
            // writer-spool design-02 4.3: while actions wait on disk or in staging (the latch), a new action is
            // staged behind them when the spool can take it; no SQLite call and no file I/O here (S-4).
            DiskSpool diskSpool = spool;
            boolean latched = diskSpool != null && spoolLatchedLocked(diskSpool);
            // D-563 (the B2 mislabel): the spool's answer for this action, read once; a refusal is counted from it.
            String spoolRefusal = null;
            if (latched) {
                spoolRefusal = spoolStageLocked(diskSpool, frozen, groupBytes, diskBytes, minRowTsRead, minRowTs,
                        timing);
                if (spoolRefusal == null) {
                    spoolLines = diskSpool;
                    return true;
                }
            }
            // Built before any permit is taken, so a constructor failure cannot leak permits (review-01 NIT-5).
            // Item 5: `frozen` is already an immutable copy, so this copies nothing under the lock.
            PendingGroup pending = new PendingGroup(frozen, groupBytes, latched);
            if (!pendingWriteSlots.tryAcquire(rowCount)) {
                // design-02 4.3: memory has no room; the spool may start an episode instead of refusing.
                if (!latched && diskSpool != null) {
                    spoolRefusal = spoolStageLocked(diskSpool, frozen, groupBytes, diskBytes, minRowTsRead, minRowTs,
                            timing);
                    if (spoolRefusal == null) {
                        spoolLines = diskSpool;
                        return true;
                    }
                }
                rejectedFullWrites.addAndGet(rowCount);
                spoolLines = countSpoolRefusalLocked(diskSpool, spoolRefusal, rowCount);
                pressure = WritePressureReason.COUNT_CAPACITY;
                return false;
            }

            long currentPayload = pendingPayloadBytes.get();
            long payloadLimit = maxPendingPayloadBytes();
            if (groupBytes > payloadLimit - currentPayload) {
                pendingWriteSlots.release(rowCount);
                if (!latched && diskSpool != null) {
                    spoolRefusal = spoolStageLocked(diskSpool, frozen, groupBytes, diskBytes, minRowTsRead, minRowTs,
                            timing);
                    if (spoolRefusal == null) {
                        spoolLines = diskSpool;
                        return true;
                    }
                }
                rejectedPayloadWrites.addAndGet(rowCount);
                spoolLines = countSpoolRefusalLocked(diskSpool, spoolRefusal, rowCount);
                pressure = WritePressureReason.PAYLOAD_CAPACITY;
                return false;
            }

            pendingPayloadBytes.addAndGet(groupBytes);
            pendingWrites.addAndGet(rowCount);
            acceptedWrites.addAndGet(rowCount);
            // design-02 4.3 row 4: the spool could not take it while actions wait, memory could (the order exception).
            if (latched) {
                diskSpool.admittedPastActions.incrementAndGet();
                diskSpool.markFullIfFull(spoolRefusal);
                spoolLines = diskSpool;
                pendingAdmittedPastGroups.incrementAndGet();
            }
            if (timing != null) timing.at(AdmissionTiming.OFFER_BEGIN);
            boolean offered = offerPendingWrite(pending);
            if (timing != null) timing.at(AdmissionTiming.OFFER_END);
            if (!offered) {
                // The row permits bound the element count below the queue's capacity. This path is
                // defensive in case their state ever becomes inconsistent: the group is rejected whole.
                if (latched) pendingAdmittedPastGroups.decrementAndGet();
                acceptedWrites.addAndGet(-rowCount);
                pendingWrites.addAndGet(-rowCount);
                pendingPayloadBytes.addAndGet(-groupBytes);
                pendingWriteSlots.release(rowCount);
                rejectedFullWrites.addAndGet(rowCount);
                pressure = WritePressureReason.COUNT_CAPACITY;
                return false;
            }
            return true;
        }
        } finally {
            if (timing != null) timing.at(AdmissionTiming.UNLOCKED);
            // Do not call listeners or logging while admission/accounting is locked.
            try {
                if (spoolLines != null) spoolLines.flushAdmissionLines();
                if (pressure != null) logWritePressure(pressure);
                if (pressure == WritePressureReason.COUNT_CAPACITY || pressure == WritePressureReason.PAYLOAD_CAPACITY) {
                    warnDropsIfDue(false);
                }
            } finally {
                if (timing != null) timing.at(AdmissionTiming.PUBLISH_BEGIN);
                publishWriteObservation();
                if (timing != null) timing.at(AdmissionTiming.END);
            }
        }
    }

    /**
     * {@link #spoolStageLocked(DiskSpool, List, long, long, boolean, long)} with the Q370 B seam's two points around
     * it.
     */
    private String spoolStageLocked(DiskSpool diskSpool, List<SchemaV1Row> rows, long groupBytes, long diskBytes,
                                    boolean minRowTsRead, long minRowTs, AdmissionTiming timing) {
        if (timing == null) return spoolStageLocked(diskSpool, rows, groupBytes, diskBytes, minRowTsRead, minRowTs);
        timing.at(AdmissionTiming.STAGE_BEGIN);
        try {
            return spoolStageLocked(diskSpool, rows, groupBytes, diskBytes, minRowTsRead, minRowTs);
        } finally {
            timing.at(AdmissionTiming.STAGE_END);
        }
    }

    /** Under writeLifecycleLock; m-8: a Throwable from spool code turns the spool off and today's path applies. */
    private boolean spoolLatchedLocked(DiskSpool diskSpool) {
        try {
            return diskSpool.latched();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            diskSpool.failInAdmission(failure);
            return false;
        }
    }

    /**
     * Under writeLifecycleLock: decided from the spool's mirrors, read under its leaf stagingLock (Q383 A; no I/O),
     * then a pointer move into staging (design-02 4.3).
     * Returns null when staged, else the spool's reason, read once (D-563: the refusal is counted from this answer,
     * never from a second read). A Throwable from spool code turns the spool off, so its reason is "off".
     */
    private String spoolStageLocked(DiskSpool diskSpool, List<SchemaV1Row> rows, long groupBytes, long diskBytes) {
        return spoolStageLocked(diskSpool, rows, groupBytes, diskBytes, false, 0L);
    }

    /**
     * {@link #spoolStageLocked(DiskSpool, List, long, long)}; Q370 B item 5: when {@code minRowTsRead},
     * {@code minRowTs} is the rows' smallest timestamp, read before writeLifecycleLock, so the spool does not scan the
     * rows under it. Owner Q397 A: {@code diskBytes} is the rows' exact frame length, worked out before
     * writeLifecycleLock too ({@link SpoolFrameCodec#encodedLength}); the cap test counts it. Owner Q405 A
     * (check-q397 MINOR-1): a negative {@code diskBytes} is "not counted" (no spool was set before the lock); it is
     * worked out here, under writeLifecycleLock and before the cap test, so the startup race cannot let an action pass
     * the cap as 0 bytes.
     */
    private String spoolStageLocked(DiskSpool diskSpool, List<SchemaV1Row> rows, long groupBytes, long diskBytes,
                                    boolean minRowTsRead, long minRowTs) {
        try {
            if (diskBytes < 0L) diskBytes = SpoolFrameCodec.encodedLength(rows);
            String reason = diskSpool.refusal(groupBytes, diskBytes);
            if (reason != null) return reason;
            reason = diskSpool.stageOrRefusal(rows, groupBytes, diskBytes, minRowTsRead, minRowTs,
                    System.currentTimeMillis());
            if (reason != null) return reason;
            acceptedWrites.addAndGet(rows.size());
            return null;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            diskSpool.failInAdmission(failure);
            return "off";
        }
    }

    /**
     * Under writeLifecycleLock: the refused rows are already in today's counter; the spool's reason is a breakdown
     * of those same rows, never added on top (design-01 11). Returns the spool when it has a line to write. D-563
     * (the B2 mislabel): {@code reason} is the answer the spool gave when this action was offered to it; the spool is
     * not asked again, so room that came back in between can no longer turn a refusal into "off". An action never
     * offered to the spool (none here) has no reason and counts as "off".
     */
    private DiskSpool countSpoolRefusalLocked(DiskSpool diskSpool, String reason, int rowCount) {
        if (diskSpool == null) return null;
        try {
            // The Owner's rule (Q413 A, 4:03 PM 11-25): "Actions are dropped only when the disk spool is full, when the
            // drive it is on has less than 512 MiB free, or when they arrive faster than the disk can take them for
            // long enough to fill the memory set aside for them. Each case has its own WARN." The disk cap and the
            // sequence limit are counted as "disk spool full", the floor as "drive low on space", the waiting room
            // ("behind") as "waiting memory full"; the cap, the floor and the waiting room each note their own WARN.
            if (reason == null || "off".equals(reason)) diskSpool.refusedOffRows.addAndGet(rowCount);
            else if (DiskSpool.REFUSED_FLOOR.equals(reason)) diskSpool.refusedFloorRows.addAndGet(rowCount);
            else if (DiskSpool.countsAsDiskFull(reason)) diskSpool.refusedFullRows.addAndGet(rowCount);
            else if (DiskSpool.REFUSED_WAITING_ROOM.equals(reason)) diskSpool.refusedBehindRows.addAndGet(rowCount);
            else diskSpool.refusedUnwritableRows.addAndGet(rowCount);
            diskSpool.markFullIfFull(reason);
            diskSpool.markWaitingRoomIfFull(reason);
            return diskSpool;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            diskSpool.failInAdmission(failure);
            return null;
        }
    }

    private boolean spoolHintLocked() {
        DiskSpool diskSpool = spool;
        if (diskSpool == null) return false;
        try {
            return diskSpool.canAcceptHint();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            diskSpool.failInAdmission(failure);
            return false;
        }
    }

    /**
     * Explosion split (design-02 2.1; Advisor M-3, M-5 b, m-3 and answer 2): the non-counting admission of one part.
     * Decided under {@code writeLifecycleLock}; room for the rows AND the payload, plus the headroom, is tested before
     * any permit is taken. NO_ROOM changes nothing (no counter, no saturation flag, no WARN) and is answered from the
     * caller's exact estimate {@code retainedBytes} before any row is encoded, so it does no per-row work. REFUSED
     * (closed, more than {@link #MAX_ROWS_PER_ACTION} rows, a part that could not fit even an empty buffer with the
     * headroom, a null or unencodable row, a row above the single-row limit, the defensive offer-failed branch) counts
     * nothing either: the publisher counts every part not stored once, in its own figure (condition 4).
     * {@link #tryLogAll} is unchanged. Row permits and payload are only ever taken under the lock held here and only
     * given back elsewhere, so room tested under the lock stays room until the permits are taken.
     */
    @Override
    public final OfferResult tryLogAllWhenRoom(
            List<AuditRecord> records, long retainedBytes, int headroomRows, long headroomBytes) {
        if (records == null || records.isEmpty() || retainedBytes < 0L || headroomRows < 0 || headroomBytes < 0L) {
            return OfferResult.REFUSED;
        }
        refreshBackendRestriction();
        int rowCount = records.size();
        DiskSpool spoolLines = null;
        try {
            synchronized (writeLifecycleLock) {
                OfferResult early = whenRoomLocked(rowCount, retainedBytes, headroomRows, headroomBytes);
                // No-drop item 2 (Owner Q330 A, the explosion backlog): a part memory has no room for may still go to
                // the disk spool, so it is encoded when the spool could take it.
                // Owner Q397 A: before encoding the part's disk bytes are not known; this early test counts none (it
                // only asks whether the disk is already full), and the test after encoding counts them exactly.
                if (early == OfferResult.NO_ROOM
                        && !spoolPartRoomLocked(spool, retainedBytes, 0L, headroomRows, headroomBytes)) {
                    return early;
                }
                if (early == OfferResult.REFUSED) return early;
            }
            AdmissionTiming timing = whenRoomTimingForTest;
            if (timing != null) timing.at(AdmissionTiming.START);
            List<SchemaV1Row> rows = new ArrayList<>(rowCount);
            long largestRowBytes = 0L;
            long groupBytes = 0L;
            for (AuditRecord record : records) {
                if (record == null) return OfferResult.REFUSED;
                final SchemaV1Row row;
                try {
                    row = SchemaV1RowCodec.encode(record);
                } catch (IllegalArgumentException invalid) {
                    return OfferResult.REFUSED;
                }
                long rowBytes = SchemaV1RowCodec.retainedBytes(row);
                largestRowBytes = Math.max(largestRowBytes, rowBytes);
                groupBytes = saturatedAdd(groupBytes, rowBytes);
                rows.add(row);
            }
            // Owner Q397 A: the part's exact disk bytes (its frame length), before writeLifecycleLock; only when a
            // spool is set. Owner Q405 A (check-q397 MINOR-1): -1 is "not counted", worked out under the lock below if
            // a spool is set by then.
            long diskBytes = spool != null ? SpoolFrameCodec.encodedLength(rows) : -1L;
            if (timing != null) timing.at(AdmissionTiming.ENCODED);
            synchronized (writeLifecycleLock) {
                if (largestRowBytes > maxSingleEntryRetainedBytes()) return OfferResult.REFUSED;
                // Re-tested with the encoded size: another producer may have taken room since the first test.
                OfferResult now = whenRoomLocked(rowCount, groupBytes, headroomRows, headroomBytes);
                if (now == OfferResult.REFUSED) return now;
                DiskSpool diskSpool = spool;
                boolean latched = diskSpool != null && spoolLatchedLocked(diskSpool);
                if (diskBytes < 0L && diskSpool != null && (latched || now == OfferResult.NO_ROOM)) {
                    diskBytes = SpoolFrameCodec.encodedLength(rows);
                }
                // No-drop item 2 (Owner Q330 A, the explosion backlog): while actions wait on disk the part waits
                // behind them, as any action does; with nothing waiting it goes to disk only when memory has no room
                // for it plus the headroom. The disk hand-off keeps the same headroom free for other actions.
                if ((latched || now == OfferResult.NO_ROOM)
                        && spoolPartRoomLocked(diskSpool, groupBytes, diskBytes, headroomRows, headroomBytes)
                        && spoolStageLocked(diskSpool, rows, groupBytes, diskBytes) == null) {
                    spoolLines = diskSpool;
                    return OfferResult.ADMITTED;
                }
                if (now != null) return now;
                // MAJOR-1 / MINOR-9: a part admitted to memory while actions wait on disk overtakes them (S3, M-7,
                // decides its spool path); it counts toward the starvation bound like the exception row.
                PendingGroup pending = new PendingGroup(rows, groupBytes, latched);
                if (!pendingWriteSlots.tryAcquire(rowCount)) return OfferResult.NO_ROOM;
                pendingPayloadBytes.addAndGet(groupBytes);
                pendingWrites.addAndGet(rowCount);
                acceptedWrites.addAndGet(rowCount);
                if (latched) pendingAdmittedPastGroups.incrementAndGet();
                if (!offerPendingWrite(pending)) {
                    if (latched) pendingAdmittedPastGroups.decrementAndGet();
                    // Defensive, as in tryLogAll: the part is refused whole and every reservation given back.
                    acceptedWrites.addAndGet(-rowCount);
                    pendingWrites.addAndGet(-rowCount);
                    pendingPayloadBytes.addAndGet(-groupBytes);
                    pendingWriteSlots.release(rowCount);
                    return OfferResult.REFUSED;
                }
                return OfferResult.ADMITTED;
            }
        } finally {
            try {
                if (spoolLines != null) spoolLines.flushAdmissionLines();
            } finally { publishWriteObservation(); }
        }
    }

    /**
     * Under writeLifecycleLock (no-drop item 2): could the disk spool take an explosion part of {@code bytes} and still
     * leave the part's headroom free in the disk hand-off ({@code headroomRows} actions and {@code headroomBytes})?
     * The spool's mirrors, read under its leaf stagingLock (Q383 A; no I/O). A part never takes the hand-off's last
     * room, so other actions still find it. Owner Q397 A: {@code diskBytes} is the part's exact disk bytes; the
     * headroom is kept free on both sides, the hand-off's memory ({@code bytes}, retained) and the disk's room.
     */
    private boolean spoolPartRoomLocked(DiskSpool diskSpool, long bytes, long diskBytes, int headroomRows,
                                        long headroomBytes) {
        if (diskSpool == null) return false;
        try {
            return diskSpool.refusal(bytes, diskBytes) == null
                    && diskSpool.handOffFreeActions() - 1L >= headroomRows
                    && diskSpool.handOffFreeBytes() - bytes >= headroomBytes
                    && diskSpool.diskFreeBytes() - diskBytes >= headroomBytes;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            diskSpool.failInAdmission(failure);
            return false;
        }
    }

    /**
     * Under {@code writeLifecycleLock}: REFUSED when the part can never be admitted, NO_ROOM when there is no room
     * for it plus the headroom now, null when there is. Reads only; takes nothing.
     */
    private OfferResult whenRoomLocked(int rowCount, long groupBytes, int headroomRows, long headroomBytes) {
        if (!acceptingWrites) return OfferResult.REFUSED;
        if (rowCount > MAX_ROWS_PER_ACTION) return OfferResult.REFUSED;
        long payloadLimit = maxPendingPayloadBytes();
        if ((long) rowCount + headroomRows > WRITE_BUFFER_CAPACITY
                || headroomBytes > payloadLimit
                || groupBytes > payloadLimit - headroomBytes) {
            return OfferResult.REFUSED;
        }
        if (pendingWriteSlots.availablePermits() - rowCount < headroomRows) return OfferResult.NO_ROOM;
        long room = payloadLimit - pendingPayloadBytes.get();
        if (groupBytes > room - headroomBytes) return OfferResult.NO_ROOM;
        return null;
    }

    /**
     * af-2 R-M2: rows the READY runtime refused because this storage reported not ready (for example after an
     * in-run SQLite ownership failure) are counted with the rows this storage refused itself after its writer
     * stopped, so the status and the shutdown summary state them with that cause. Count only.
     */
    @Override
    public final boolean recordRefusedWhileUnavailable(int rows) {
        if (rows > 0) rejectedClosedWrites.addAndGet(rows);
        return true;
    }

    @Override
    public final boolean hasWriteCapacityHint() {
        refreshBackendRestriction();
        synchronized (writeLifecycleLock) {
            // L8 / design-01 2.2: spool-aware; the spool's part reads its mirrors under the leaf stagingLock (Q383 A;
            // no I/O), read only when memory's own hint says no.
            return acceptingWrites && (hasBufferCapacityHintLocked() || spoolHintLocked());
        }
    }

    private boolean hasBufferCapacityHintLocked() {
        return pendingWriteSlots.availablePermits() > 0
                && pendingPayloadBytes.get() <= maxPendingPayloadBytes() - MIN_CAPACITY_HINT_BYTES;
    }

    protected long maxPendingPayloadBytes() {
        return MAX_PENDING_PAYLOAD_BYTES;
    }

    protected long maxSingleEntryRetainedBytes() {
        return MAX_SINGLE_ENTRY_RETAINED_BYTES;
    }

    /** Non-negative sum that stops at Long.MAX_VALUE instead of wrapping (an over-limit group is then refused). */
    private static long saturatedAdd(long total, long addend) {
        return addend > Long.MAX_VALUE - total ? Long.MAX_VALUE : total + addend;
    }

    /** Seam: the single offer of one admitted group, called under {@code writeLifecycleLock}. */
    boolean offerPendingWrite(PendingGroup pending) {
        return writeQueue.offer(pending);
    }

    /**
     * Seam (no-op): called by the writer thread with each assembled batch (whole groups, admission order) just
     * before it is persisted. The list is the live batch and is emptied as its groups resolve; copy it to keep it.
     */
    void batchAssembled(List<PendingGroup> batch) {
    }

    // ==== disk spool (writer-spool design-02) ================================================================

    /**
     * Gives this storage its disk spool folder {@code <eventTrailDirectory>/spool/} (design-02 2.1; all three
     * backends; L10 keys read at init). Called by the storage factory before {@link #init()}; without it the
     * storage has no spool and behaves exactly as before.
     */
    public final void useDiskSpool(Path eventTrailDirectory) {
        useDiskSpool(eventTrailDirectory, null);
    }

    /** Test seam: the spool with explicit settings (clock, probes, connection factory). */
    final void useDiskSpool(Path eventTrailDirectory, DiskSpool.Settings settings) {
        synchronized (writeLifecycleLock) {
            if (initializationStarted) throw new IllegalStateException("EventTrail disk spool must be set before init");
            spoolBaseDirectory = java.util.Objects.requireNonNull(eventTrailDirectory, "eventTrailDirectory");
            spoolSettingsOverride = settings;
        }
    }

    /** Status lines of design-02 11.2 (plain text); empty without a spool. */
    public final List<String> spoolStatusLines() {
        DiskSpool diskSpool = spool;
        if (diskSpool == null) return List.of();
        List<String> lines = DiskSpool.statusLines(diskSpool.stats(), diskSpool.settings());
        String refused = diskSpool.lateRefusal();
        if (refused == null) return lines;
        List<String> all = new java.util.ArrayList<>(lines);
        all.add(Math.min(1, all.size()), refused);
        return List.copyOf(all);
    }

    /** Actions waiting on disk or in staging (the "Audit logging: Backlogged" line, design-01 11); 0 without a spool. */
    public final long spoolWaitingActions() {
        DiskSpool diskSpool = spool;
        if (diskSpool == null) return 0L;
        return diskSpool.waitingFrames() + diskSpool.stagedActions();
    }

    final DiskSpool diskSpoolForTest() {
        return spool;
    }

    /** R-10/R-15 (r9), tests only: the database refused the M-2 session limit for this run. */
    final boolean spoolSessionLimitRefusedForTest() {
        return spoolSessionLimitRefused;
    }

    /** R-15 (r9), tests only: the database refused the advance's short lock wait for this run. */
    final boolean spoolAdvanceLockBoundRefusedForTest() {
        return spoolAdvanceLockBoundRefused;
    }

    final DiskSpool.SpoolStats spoolStatsOrNull() {
        DiskSpool diskSpool = spool;
        return diskSpool == null ? null : diskSpool.stats();
    }

    /** The backend code bound into the spool's meta row (1 SQLite, 2 MySQL, 3 PostgreSQL). */
    protected int spoolBackendCode() {
        return DiskSpool.BACKEND_SQLITE;
    }

    /** M-1 (design-02 6.3): the version table must be transactional. Only MySQL/MariaDB can answer false. */
    protected boolean spoolVersionTableTransactional(Connection connection) throws SQLException {
        return true;
    }

    /** M-2 step 1: set right after the switch to transaction mode of a spool transaction. */
    protected void spoolApplySessionLimit(Connection connection) throws SQLException {}

    /** M-2 step 1: restores what {@link #spoolApplySessionLimit} changed; false when it could not. Never throws. */
    protected boolean spoolRestoreSessionLimit(Connection connection) {
        return true;
    }

    /** M-2 step 2: a short lock bound for the start-up position check, inside its transaction. */
    protected void spoolApplyInitLockBound(Connection connection) throws SQLException {}

    /**
     * M-2 step 2: restores what {@link #spoolApplyInitLockBound} changed; false when it could not (r5: the connection
     * is then evicted and the check step fails, see {@link #spoolInitTransaction}). Never throws.
     */
    protected boolean spoolRestoreInitLockBound(Connection connection) {
        return true;
    }

    /**
     * MAJOR-4 (r2), design-02 6.4 step 3: the same 2 s lock bound as the start-up check, for the advance statement
     * only, so a lock held on the position row ends as a lock wait (replay paused) well before the write query
     * timeout. Inside the spool transaction, right before the advance.
     */
    protected void spoolApplyAdvanceLockBound(Connection connection) throws SQLException {}

    /**
     * MAJOR-4 (r2): right after the advance, before the rows, so the row INSERT keeps the backend's own lock
     * behaviour. False when a session value could not be restored (the connection is then evicted).
     */
    protected boolean spoolEndAdvanceLockBound(Connection connection) throws SQLException {
        return true;
    }

    /** MAJOR-4 (r2): after a failed advance, restores what the bound changed; false when it could not. Never throws. */
    protected boolean spoolRestoreAdvanceLockBound(Connection connection) {
        return true;
    }

    /**
     * r4 (N-1, M-2): the first failure met by {@link #spoolRestoreSessionLimit}, {@link #spoolEndAdvanceLockBound} or
     * {@link #spoolRestoreAdvanceLockBound} (r5: or {@link #spoolRestoreInitLockBound}) since the last call, which
     * clears it; null when none was recorded. Called by the thread that ran the restore, right after it failed (the
     * writer, or the start-up check). Named in the WARN of {@link #evictAfterFailedSpoolRestore}.
     */
    protected SQLException spoolTakeRestoreFailure() {
        return null;
    }

    /** design-02 6.1: true for an SQLite target at synchronous=NORMAL (deletes wait for a full checkpoint). */
    protected boolean spoolCommitNeedsCheckpoint() {
        return false;
    }

    /** design-02 6.1 with m-4: one coordinated PASSIVE checkpoint; true only when it confirmed every frame. */
    protected boolean spoolCheckpointConfirms() throws SQLException {
        return true;
    }

    /** A lock wait, lock timeout or deadlock: on the position row this is "replay paused" (M-2). */
    private boolean isSpoolLockWait(SQLException failure) {
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && (state.equals("40001") || state.equals("40P01") || state.equals("55P03"))) return true;
                int code = sql.getErrorCode();
                if (code == 1205 || code == 1213 || isSpoolBusyResultCode(code)) return true;
                if (isLockContentionWriteFailure(sql)) return true;
            }
        }
        return false;
    }

    /**
     * MINOR-11 (r2): a backend's own busy/locked result code for the spool's lock-wait rule. The default (MySQL,
     * PostgreSQL) has none: a low-byte rule would also match MySQL codes such as 1286, 1541, 1542, 1797 and 1798.
     * SQLite overrides it with SQLITE_BUSY (5) and SQLITE_LOCKED (6) and their extended codes.
     */
    protected boolean isSpoolBusyResultCode(int code) {
        return false;
    }

    /** design-02 5.1: open the spool (bounded) and settle its position; only a target connection failure throws. */
    private void openAndSettleSpool() throws SQLException {
        Path base = spoolBaseDirectory;
        if (base == null) return;
        DiskSpool.Settings settings = spoolSettingsOverride;
        if (settings == null) {
            settings = DiskSpool.Settings.production(EventTrailConfig.DATABASE_SPOOL_ENABLED.get(),
                    EventTrailConfig.DATABASE_SPOOL_MAX_MEGABYTES.get(), EventTrailConfig.LOG_RETENTION_DAYS.get());
        }
        DiskSpool created;
        try {
            created = new DiskSpool(base, new SpoolFile.Binding(spoolBackendCode(), serverId), settings,
                    writeLifecycleLock, getBackendName());
            created.start();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            LOGGER.warn("EventTrail disk spool is off for this run (unexpected-failure); actions the database writer "
                    + "cannot take are refused and counted as before.");
            return;
        }
        spool = created;
        DiskSpool.OpenOutcome outcome = created.awaitOpen(DiskSpool.OPEN_WAIT_MILLIS);
        spoolOpenOutcome = outcome;
        Throwable refusedAtOpen = created.takeRefusal();
        if (refusedAtOpen != null) throw unexpectedSpoolContent(refusedAtOpen);
        if (outcome.disabled()) {
            created.disabledWaiting = Math.max(0L, outcome.disabledWaiting());
            if (outcome.disabledWaiting() > 0) {
                LOGGER.warn("EventTrail disk spool is disabled in the configuration; {}{} actions from an earlier run "
                        + "wait in spool/spool.db and are not written while it stays disabled.",
                        created.disabledWaitingExact ? "" : "at least ", outcome.disabledWaiting());
            } else if (outcome.disabledWaiting() == 0 && !created.disabledWaitingExact) {
                LOGGER.warn("EventTrail disk spool is disabled in the configuration; spool/spool.db was not closed "
                        + "cleanly, so actions from an earlier run may wait in it (the count is known once the spool "
                        + "is enabled). They are not written while it stays disabled.");
            } else {
                LOGGER.info("EventTrail disk spool is disabled in the configuration.");
            }
            return;
        }
        if (!outcome.usable()) return;
        // MAJOR-3 (r2): the open lines come first, whatever the position check does; MINOR-7 (r2): so do the
        // retention deletion of kept sets and failed frames (file side, no target needed) and the kept-set counts.
        try {
            deleteKeptAfterRetention(created);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            LOGGER.warn("EventTrail disk spool could not delete kept data older than retention.days ({}); it is tried "
                    + "again at the next start.", EventTrailDiagnostics.safeFailureSummary(failure));
        }
        countKeptSetsAtOpen(created);
        logSpoolOpenLines(created, outcome);
        try {
            if (settleSpool()) {
                logSpoolReadyLine(created);
                logHeldIfChanged(created);
            }
        } catch (SQLException failure) {
            if (isSpoolLockWait(failure)) {
                // M-2 step 2: replay paused; the writer retries the check every 30 s; init never fails for it.
                spoolSettleRetryNotBeforeNanos = System.nanoTime() + SPOOL_SETTLE_RETRY_NANOS;
                created.markReadyUnsettled();
                LOGGER.warn("EventTrail disk spool: the database position row is locked; replay is paused until the "
                        + "check succeeds. New actions use memory, and wait on disk when memory is full.");
                return;
            }
            if (isConnectionFailure(failure) && !isDefiniteRowRefusal(failure)) throw failure;
            created.turnOff(isDefiniteRowRefusal(failure) || isDatabaseWideWriteRefusal(failure)
                    ? "position-check-refused" : "unexpected-failure", failure);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            created.turnOff(failure instanceof SpoolFile.SpoolOff off ? off.reason : "unexpected-failure", failure);
            Throwable refusal = created.takeRefusal();
            if (refusal != null) throw unexpectedSpoolContent(refusal);
        }
    }

    /** The disk spool's file isn't as EventTrail makes it: recording stays off for this start. */
    private static SQLException unexpectedSpoolContent(Throwable refusal) {
        return new SQLException("EventTrail does not use its disk spool's file: it holds something that EventTrail"
                + " does not make", refusal);
    }

    @FunctionalInterface
    private interface SpoolSqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * r5: the start-up position check's connection. Once {@link #spoolInitTransaction} found its lock bound not
     * restored, the connection is not used again; when it was then evicted from the pool (HikariCP's owner eviction),
     * it is not closed either, because after that a logical close can only fail (see
     * {@link #evictAfterFailedSpoolRestore}). Otherwise {@link #close} closes it as before. One thread at a time.
     */
    private static final class SpoolCheckConnection implements AutoCloseable {
        final Connection connection;
        boolean unusable;
        boolean evicted;

        SpoolCheckConnection(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void close() throws SQLException {
            if (!evicted) connection.close();
        }
    }

    /**
     * One short start-up transaction under the M-2 lock bound (design-02 6.4 step 2). r5: a failed restore of that
     * bound is never ignored. The connection is evicted while still held, with one WARN
     * ({@link #evictAfterFailedSpoolRestore}), and is not used or closed again ({@link SpoolCheckConnection}). The
     * step then fails: with its own failure when it had one (the restore failure added as suppressed), otherwise with
     * the restore failure (its SQLState and code), so the caller's existing rules decide (start-up: a connection
     * failure fails the start, a lock wait pauses replay, anything else turns the spool off; writer retry: retried
     * when retryable, else the spool is turned off). Nothing is retried on that connection.
     */
    private <T> T spoolInitTransaction(SpoolCheckConnection check, SpoolSqlWork<T> work) throws SQLException {
        if (check.unusable) {
            throw new SQLException("EventTrail disk spool: the start-up position check's connection was not usable "
                    + "after a failed restore", "ETSPA");
        }
        Connection connection = check.connection;
        connection.setAutoCommit(false);
        boolean committed = false;
        Throwable primary = null;
        try {
            spoolApplyInitLockBound(connection);
            T result = work.run(connection);
            connection.commit();
            committed = true;
            return result;
        } catch (Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            if (!committed) {
                try { connection.rollback(); } catch (SQLException | RuntimeException ignored) { /* reported by the caller */ }
            }
            if (spoolRestoreInitLockBound(connection)) {
                connection.setAutoCommit(true);
            } else {
                check.unusable = true;
                SQLException restoreFailure = spoolTakeRestoreFailure();
                check.evicted = evictAfterFailedSpoolRestore(connection, "short lock wait of the start-up position check",
                        restoreFailure, "a step of that check", committed
                                ? "That step was committed; the check stops here and is handled as failed."
                                : "That step did not commit; the check stops here and is handled as failed.");
                SQLException failed = restoreFailure == null
                        ? new SQLException("EventTrail disk spool: the start-up position check's connection did not "
                                + "restore its short lock wait", "ETSPA")
                        : new SQLException("EventTrail disk spool: the start-up position check's connection did not "
                                + "restore its short lock wait", restoreFailure.getSQLState(),
                                restoreFailure.getErrorCode(), restoreFailure);
                if (primary != null) {
                    primary.addSuppressed(failed);
                } else {
                    throw failed;
                }
            }
        }
    }

    /**
     * design-02 5.1 step 5 and 6.2-6.4: M-1, the restore of a held set (L18), the 6.2 classification with the m-5
     * hold and the m-2 flag, the exact M-5 count, next = max(H, P) + 1 (S-5), the delete through P (NORMAL: after a
     * checkpoint) and the 2^30 retirement; the Owner's retention deletion (L11 answered) runs at open, before it
     * (MINOR-7, r2). Runs at init or, after a locked check, on the writer thread. Returns false when M-1 turned the
     * spool off (MINOR-8, r2): the callers then log no "ready" or "succeeded" line.
     */
    private boolean settleSpool() throws Exception {
        DiskSpool diskSpool = spool;
        SpoolFile.Meta meta = diskSpool.call(diskSpool::metaOnSpoolThread, SPOOL_CALL_MILLIS);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(5_000L, EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get()));
        try (MutationScope mutation = beginMutation(MutationKind.AUDIT, deadline);
             SpoolCheckConnection check = new SpoolCheckConnection(connection())) {
            Connection connection = check.connection;
            mutation.enterNative();
            if (!spoolVersionTableTransactional(connection)) {
                diskSpool.turnOff("version-table-not-innodb", null);
                return false;
            }
            // L18: restore a held set when its binding and its position row match and the live spool is empty.
            if (meta.waitingFrames() == 0 && meta.unreadableFrames() == 0) {
                // R-8 (r9): the held sets as they are now, after the retention deletion at open, not the open's list.
                for (SpoolFile.KeptSet held : SpoolFile.listSets(diskSpool.directory(), SpoolFile.HELD)) {
                    if (!held.metaReadable() || !bindingMatches(held, diskSpool.binding())) continue;
                    String heldComponent = SpoolPosition.component(held.spoolIdHex());
                    Long heldPosition = spoolInitTransaction(check, c -> SpoolPosition.read(c, heldComponent));
                    if (heldPosition == null) continue;
                    String folder = held.folder().getFileName().toString();
                    DiskSpool.HoldOutcome hold = diskSpool.call(
                            () -> diskSpool.holdLiveAndOpenOnSpoolThread("replaced-by-restore", folder),
                            SPOOL_CALL_MILLIS);
                    meta = hold.meta();
                    if (hold.restored()) {
                        LOGGER.info("EventTrail disk spool restored a held set for this server id and database; its "
                                + "actions will be written.");
                    }
                    break;
                }
            }
            String component = SpoolPosition.component(meta.spoolIdHex());
            Long position = spoolInitTransaction(check, c -> SpoolPosition.read(c, component));
            SpoolPosition.StartCase start = SpoolPosition.classifyStart(position, meta.replayedThrough(),
                    meta.highWater(), meta.positionCreated(), meta.waitingFrames());
            if (start == SpoolPosition.StartCase.HOLD) {
                // m-5: the database was deleted or swapped while actions wait: hold them, start a fresh spool.
                meta = diskSpool.call(() -> diskSpool.holdLiveAndOpenOnSpoolThread("database-changed", null),
                        SPOOL_CALL_MILLIS).meta();
                position = null;
                start = SpoolPosition.StartCase.CREATE;
            }
            // 2^30 retirement (design-01 5): a fresh id at an empty start, the numbers restart.
            long top = Math.max(meta.highWater(), position == null ? 0L : position);
            if (meta.waitingFrames() == 0 && meta.unreadableFrames() == 0 && top > DiskSpool.RETIRE_SEQUENCE) {
                diskSpool.call(() -> { diskSpool.rebindOnSpoolThread(true); return null; }, SPOOL_CALL_MILLIS);
                meta = diskSpool.call(diskSpool::metaOnSpoolThread, SPOOL_CALL_MILLIS);
                position = null;
                start = SpoolPosition.StartCase.CREATE;
            }
            String live = SpoolPosition.component(meta.spoolIdHex());
            long r = meta.replayedThrough();
            long h = meta.highWater();
            long now = System.currentTimeMillis();
            if (start == SpoolPosition.StartCase.CREATE || start == SpoolPosition.StartCase.RECREATE) {
                spoolInitTransaction(check, c -> {
                    SpoolPosition.create(c, schemaVersionUpsertSql(), live, r, now);
                    SpoolPosition.touch(c, live, now);
                    if (SpoolPosition.read(c, live) == null) throw new SQLException("spool position row not created", "ETSP8");
                    return null;
                });
                if (start == SpoolPosition.StartCase.RECREATE) {
                    LOGGER.info("EventTrail disk spool: its position row was missing from the database with nothing "
                            + "waiting; it was created again.");
                }
                position = r;
            } else {
                // design-01 7.2: an UPDATE that keeps the version proves the right to advance it.
                spoolInitTransaction(check, c -> { SpoolPosition.touch(c, live, now); return null; });
            }
            // m-2: only now that the row exists in the database (and whenever it is found present).
            diskSpool.call(() -> { diskSpool.setPositionCreatedOnSpoolThread(); return null; }, SPOOL_CALL_MILLIS);
            long p = position;
            if (p < r) {
                long lost = r - p;
                diskSpool.positionBehindLostActions.addAndGet(lost);
                LOGGER.warn("EventTrail disk spool: the database no longer has {} action(s) the spool had already handed "
                        + "to it (database restored, failed over, or its last commits were lost).", lost);
                long from = p;
                int updated = spoolInitTransaction(check, c -> SpoolPosition.advance(c, live, from, r, now));
                if (updated != 1) throw new SQLException("spool position moved during the start-up check", "ETSP9");
                p = r;
            }
            if (p > h) {
                // n-5: skipped, no WARN; S-5: next = P + 1.
                diskSpool.skippedPastPositionActions.addAndGet(meta.waitingFrames());
                long raise = p;
                diskSpool.call(() -> { diskSpool.raiseHighWaterOnSpoolThread(raise); return null; }, SPOOL_CALL_MILLIS);
                h = p;
            }
            spoolKnownPosition = p;
            spoolCommittedPosition = p;
            if (!spoolCommitNeedsCheckpoint()) {
                long through = p;
                diskSpool.call(() -> { diskSpool.deleteThroughOnSpoolThread(through); return null; }, SPOOL_CALL_MILLIS);
                spoolCheckpointedPosition = p;
            } else {
                spoolCheckpointedPosition = r;
            }
            countKeptSets(diskSpool, check);
            diskSpool.markSettled(Math.max(h, p));
            return true;
        }
    }

    /** MAJOR-3 (r2): the kept-set counts for the open lines; the position lookups are best effort. */
    private void countKeptSetsAtOpen(DiskSpool diskSpool) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(5_000L, EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get()));
        try (MutationScope mutation = beginMutation(MutationKind.AUDIT, deadline);
             SpoolCheckConnection check = new SpoolCheckConnection(connection())) {
            mutation.enterNative();
            countKeptSets(diskSpool, check);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unavailable) {
            countKeptSets(diskSpool, null);
        }
    }

    private static boolean bindingMatches(SpoolFile.KeptSet held, SpoolFile.Binding binding) {
        return Long.toString(binding.backend()).equals(held.props().getProperty("backend"))
                && binding.serverId().equals(held.props().getProperty("server_id", ""));
    }

    /** The Owner's answer to L11 (design-02 18): delete kept data older than retention.days; nothing at 0 days. */
    private void deleteKeptAfterRetention(DiskSpool diskSpool) throws Exception {
        int days = diskSpool.settings().retentionDays();
        if (!diskSpool.settings().deleteKeptAfterRetention() || days <= 0) return;
        long cutoff = diskSpool.settings().clock().getAsLong() - TimeUnit.DAYS.toMillis(days);
        long[] deleted = diskSpool.call(() -> diskSpool.deleteKeptOnSpoolThread(cutoff), SPOOL_CALL_MILLIS);
        if (deleted[3] > 0) {
            // spf1 MINOR-1, ADDENDUM-01: folders without spool.db (a lone -wal is a spool file) in the same WARN.
            LOGGER.warn("EventTrail disk spool deleted {} set-aside or held set(s), {} folder(s) in spool/aside or "
                    + "spool/held without spool.db, and {} stored action(s) that failed their check ({} rows), all "
                    + "older than retention.days ({} days).", deleted[0], deleted[3], deleted[1], deleted[2], days);
        } else if (deleted[0] > 0 || deleted[1] > 0) {
            LOGGER.warn("EventTrail disk spool deleted {} set-aside or held set(s) and {} stored action(s) that failed "
                    + "their check ({} rows), all older than retention.days ({} days).", deleted[0], deleted[1],
                    deleted[2], days);
        }
    }

    /** design-02 7.2 and 7.4: the counts of kept sets (actions = H - max(R, P of the old row) when readable). */
    private void countKeptSets(DiskSpool diskSpool, SpoolCheckConnection check) {
        long sets = 0, bytes = 0, actions = 0, unknown = 0, old = 0;
        int days = diskSpool.settings().retentionDays();
        long cutoff = days > 0 ? diskSpool.settings().clock().getAsLong() - TimeUnit.DAYS.toMillis(days) : Long.MIN_VALUE;
        int lookups = 0;
        for (SpoolFile.KeptSet set : SpoolFile.listSets(diskSpool.directory(), SpoolFile.ASIDE)) {
            sets++;
            bytes += set.bytes();
            if (set.newestWriteMillis() < cutoff) old++;
            long h = set.longValue("high_water");
            long r = set.longValue("replayed_through");
            if (!set.metaReadable() || h < 0 || r < 0) {
                unknown++;
                continue;
            }
            long p = -1L;
            if (check != null && lookups++ < 64) {
                try {
                    // r5: after a failed restore the connection is unusable; the rest are counted from their meta.
                    Long found = spoolInitTransaction(check, c -> SpoolPosition.read(c,
                            SpoolPosition.component(set.spoolIdHex())));
                    if (found != null) p = found;
                } catch (SQLException | RuntimeException unavailable) {
                    // Counted from the set's own meta.
                }
            }
            actions += Math.max(0L, h - Math.max(r, p));
        }
        diskSpool.asideSets = sets;
        diskSpool.asideBytes = bytes;
        diskSpool.asideActions = actions;
        diskSpool.asideUnknownSets = unknown;
        diskSpool.asideOldSets = old;
        long heldSets = 0, heldActions = 0, heldUnknown = 0, heldEmpty = 0;
        for (SpoolFile.KeptSet set : SpoolFile.listSets(diskSpool.directory(), SpoolFile.HELD)) {
            heldSets++;
            // spf1 MINOR-2: unreadable meta (a crash between the move and set.properties) is counted apart, as aside.
            long waiting = set.longValue("waiting_frames");
            if (!set.metaReadable() || waiting < 0) {
                heldUnknown++;
                continue;
            }
            if (waiting == 0) heldEmpty++;
            heldActions += waiting;
        }
        diskSpool.heldSets = heldSets;
        diskSpool.heldActions = heldActions;
        diskSpool.heldUnknownSets = heldUnknown;
        diskSpool.heldEmptySets = heldEmpty;
        // R-9 (r9): folders left by an interrupted move or restore hold no spool.db; they are counted apart. spf1 r3:
        // one scan per kind; links and unreadable entries are kept apart for the start's WARNs.
        SpoolFile.KeptFolderScan asideFolders = SpoolFile.scanKeptFolders(diskSpool.directory(), SpoolFile.ASIDE);
        SpoolFile.KeptFolderScan heldFolders = SpoolFile.scanKeptFolders(diskSpool.directory(), SpoolFile.HELD);
        diskSpool.foldersWithoutDatabase = asideFolders.withoutDatabase().size() + heldFolders.withoutDatabase().size();
        diskSpool.keptFolderScans = List.of(asideFolders, heldFolders);
    }

    /**
     * design-02 11.1, the not-closed-cleanly WARN, with the true most a crash, kill or power loss loses on every
     * backend alike (r8): the spool's staging (the batch being inserted included) and the writer's memory
     * ({@link #WRITE_BUFFER_CAPACITY} rows and {@link #MAX_PENDING_PAYLOAD_BYTES}, held until each group resolves).
     * Every action in memory has at least one row, so the two together are at most {@link #crashWindowActions}
     * actions ({@link #crashWindowMib} MiB). D-563, Owner Q405 A: the hand-off's figures are the waiting room's memory
     * limit ({@link DiskSpool#handOffMaxBytes}, {@link DiskSpool#handOffMaxActions}: that limit, and that over the
     * least bytes an action carries), and the WARN is built from it. R-12 (r9): that bound is
     * for actions the database writer accepted; explosion parts still in the explosion part publisher's backlog
     * ({@code ExplosionSplitLimits.BACKLOG_MAX_ROWS} rows, {@code BACKLOG_MAX_BYTES}) had not reached it.
     */
    static long crashWindowActions(long waitingRoomBytes) {
        return DiskSpool.handOffMaxActions(waitingRoomBytes) + WRITE_BUFFER_CAPACITY;
    }

    static long crashWindowMib(long waitingRoomBytes) {
        return (DiskSpool.handOffMaxBytes(waitingRoomBytes) + MAX_PENDING_PAYLOAD_BYTES) / (1024L * 1024L);
    }

    /**
     * Owner Q405 A: callers pass the waiting room's memory limit in this run as {@code waitingRoomBytes}
     * ({@link DiskSpool.Settings#waitingRoomBytes}, the whole cap unless the startup check lowered it), the bound on
     * what the hand-off holds; before Q405 it was the cap, when the two were the same. The WAL-missing WARN takes the
     * same figure.
     */
    static String spoolNotClosedCleanlyWarn(long waitingRoomBytes) {
        return "EventTrail disk spool was not closed cleanly (crash, kill or "
                + "power loss). Every action it had stored on disk is kept and will be written. Actions the database "
                + "writer had accepted before the stop that had reached neither the disk nor the database are lost and "
                + "cannot be counted: at most "
                + String.format(java.util.Locale.ROOT, "%,d", DiskSpool.handOffMaxActions(waitingRoomBytes))
                + " actions (" + DiskSpool.handOffMaxBytes(waitingRoomBytes) / (1024L * 1024L)
                + " MiB by the writer's estimate)"
                + " waiting to be stored on disk, plus at most "
                + String.format(java.util.Locale.ROOT, "%,d", WRITE_BUFFER_CAPACITY) + " rows ("
                + MAX_PENDING_PAYLOAD_BYTES / (1024L * 1024L) + " MiB) in the database writer's memory; at most "
                + String.format(java.util.Locale.ROOT, "%,d", crashWindowActions(waitingRoomBytes)) + " actions ("
                + crashWindowMib(waitingRoomBytes) + " MiB) in all. Explosion parts still waiting in the explosion part backlog"
                + " (at most 32,768 rows, 96 MiB) had not reached the database writer; they are lost too and cannot be"
                + " counted.";
    }

    /**
     * design-02 11.1, the WAL-missing variant, with R-12 (r9): another program that opened spool.db after the stop
     * folds the WAL into the file (then nothing stored is missing), and the crash window sentence of
     * {@link #spoolNotClosedCleanlyWarn} applies as well.
     */
    static String spoolWalMissingWarn(long waitingRoomBytes) {
        return "EventTrail disk spool was not closed cleanly (crash, kill or power "
                + "loss); its WAL file is missing, so actions stored since its last checkpoint may be lost (count "
                + "unknown). If another program opened spool.db after the stop, it folded the WAL into the file and "
                + "nothing stored is missing. Actions the database writer had accepted before the stop that had reached "
                + "neither the disk nor the database are lost and cannot be counted: at most "
                + String.format(java.util.Locale.ROOT, "%,d", crashWindowActions(waitingRoomBytes)) + " actions ("
                + crashWindowMib(waitingRoomBytes) + " MiB) in all, plus explosion parts still waiting in the explosion part "
                + "backlog.";
    }

    /**
     * design-02 11.1 with MAJOR-3 (r2): the open lines, each once per start, logged right after the open and before
     * the position check, so a paused or refused check never loses them. The "ready" line follows a settled check.
     */
    private void logSpoolOpenLines(DiskSpool diskSpool, DiskSpool.OpenOutcome outcome) {
        // Owner Q405 A: the waiting room, when the startup memory check lowered it, and how to raise it.
        String lowered = DiskSpool.waitingRoomLoweredWarn(diskSpool.settings());
        if (lowered != null) LOGGER.warn(lowered);
        for (SpoolFile.MovedSet moved : outcome.movedNow()) {
            if (!SpoolFile.ASIDE.equals(moved.kind())) continue;
            SpoolFile.Meta m = moved.metaOrNull();
            LOGGER.error("EventTrail disk spool file was {} and was moved to spool/aside/{}; {} waiting actions in it will "
                    + "not be written. A new spool was started.", moved.reason(), moved.folder(),
                    m == null ? "an unknown number of" : Long.toString(m.waitingFrames()));
        }
        if (outcome.notClosedCleanly()) {
            if (outcome.closedUnmarked()) {
                // MINOR-5 (r2): the last run closed it on purpose without the clean mark (its own WARN or ERROR said
                // why); the close checkpointed the -wal, so nothing stored on disk is missing.
                LOGGER.warn("EventTrail disk spool was closed without its clean mark in the last run (the spool had "
                        + "stopped early). Every action it had stored on disk is kept and will be written; the actions "
                        + "it could not store were counted in that run.");
            } else if (outcome.walMissing()) {
                LOGGER.warn(spoolWalMissingWarn(diskSpool.settings().waitingRoomBytes()));
            } else {
                LOGGER.warn(spoolNotClosedCleanlyWarn(diskSpool.settings().waitingRoomBytes()));
            }
        }
        if (diskSpool.asideSets > 0) {
            String counted = diskSpool.asideActions + " actions"
                    + (diskSpool.asideUnknownSets > 0 ? ", plus " + diskSpool.asideUnknownSets + " set(s) with an unknown count" : "");
            int days = diskSpool.settings().retentionDays();
            String keep = diskSpool.settings().deleteKeptAfterRetention() && days > 0
                    ? " They are deleted once older than retention.days (" + days + " days)."
                    : " They are kept until you delete them" + (days <= 0 ? " (retention is off)." : ".");
            String old = diskSpool.asideOldSets > 0 && !(diskSpool.settings().deleteKeptAfterRetention() && days > 0)
                    ? " " + diskSpool.asideOldSets + " of them are older than retention.days (" + days
                    + " days) and hold player data past it." : "";
            LOGGER.warn("EventTrail disk spool: {} set(s) in spool/aside ({} MiB, {}) will never be written.{}{}",
                    diskSpool.asideSets, diskSpool.asideBytes / (1024L * 1024L), counted, keep, old);
        }
        if (diskSpool.foldersWithoutDatabase > 0) {
            // R-9 (r9): not sets: never written or restored. spf1 MINOR-1, ADDENDUM-01: deleted after retention.days
            // with the kept sets when retention is on; else left for the operator.
            // spf1 r3: all are plain folders in a plain spool/<kind>; links and unreadable entries are WARNed below.
            int days = diskSpool.settings().retentionDays();
            String fate = diskSpool.settings().deleteKeptAfterRetention() && days > 0
                    ? "they are not sets and are never written or restored. They are deleted once older than "
                            + "retention.days (" + days + " days)."
                    : "they are not sets, are never written or restored, and are left in place"
                            + (days <= 0 ? " (retention is off)." : ".");
            LOGGER.warn("EventTrail disk spool: {} folder(s) in spool/aside or spool/held hold no spool.db (a move or "
                    + "restore was interrupted); {}", diskSpool.foldersWithoutDatabase, fate);
        }
        // spf1 r3 rulings 1-3: never silent, whatever retention is: one WARN for each spool/<kind> that is not a plain
        // folder or cannot be read, and one for its links and one for its unreadable entries. None is searched for
        // folders without spool.db or deleted by retention; r4: a held set behind a junction can still be restored.
        for (SpoolFile.KeptFolderScan scan : diskSpool.keptFolderScans) {
            if (scan.parentNotPlain()) LOGGER.warn(DiskSpool.KIND_NOT_PLAIN_WARN, scan.kind());
            if (scan.parentUnreadable()) LOGGER.warn(DiskSpool.KIND_UNREADABLE_WARN, scan.kind());
            if (scan.links() > 0) LOGGER.warn(DiskSpool.ENTRY_LINK_WARN, scan.links(), scan.kind());
            if (scan.unreadable() > 0) LOGGER.warn(DiskSpool.ENTRY_UNREADABLE_WARN, scan.unreadable(), scan.kind());
        }
        logHeldIfChanged(diskSpool);
        if (diskSpool.heldEmptySets > 0) {
            // spf1 r2 MINOR-1: the held WARN is for actions to write; held sets with nothing waiting (such as the
            // spool a restore replaced) are counted once per start, so they are never silent either.
            int days = diskSpool.settings().retentionDays();
            String keep = diskSpool.settings().deleteKeptAfterRetention() && days > 0
                    ? " They are deleted once older than retention.days (" + days + " days)."
                    : " They are kept until you delete them" + (days <= 0 ? " (retention is off)." : ".");
            LOGGER.info("EventTrail disk spool: {} held set(s) in spool/held have no waiting actions (such as the "
                    + "spool a restore replaced); nothing in them is written.{}", diskSpool.heldEmptySets, keep);
        }
    }

    /** The held line: at open, and again after a check that held the live spool (m-5) or restored a held set. */
    private void logHeldIfChanged(DiskSpool diskSpool) {
        long sets = diskSpool.heldSets;
        long held = diskSpool.heldActions;
        long unknown = diskSpool.heldUnknownSets;
        // spf1 MINOR-2: keyed on all three counts, so a held set whose count is unknown is never silent. r2 MINOR-1:
        // logged only when there are actions to write or an unknown count; empty held sets get the INFO at open.
        String key = sets + "/" + held + "/" + unknown;
        if (key.equals(spoolLoggedHeld)) return;
        spoolLoggedHeld = key;
        if (held > 0 || unknown > 0) {
            // R-12 (r9): ADDENDUM-01: held sets are deleted after retention.days when retention is on.
            int days = diskSpool.settings().retentionDays();
            String keep = diskSpool.settings().deleteKeptAfterRetention() && days > 0
                    ? " Held sets are deleted once older than retention.days (" + days + " days), written or not."
                    : " They are kept until written or deleted" + (days <= 0 ? " (retention is off)." : ".");
            if (unknown == 0) {
                LOGGER.warn("EventTrail disk spool: {} action(s) captured for another server id or database are held in "
                        + "spool/held; start with those settings against that database to write them.{}", held, keep);
            } else {
                LOGGER.warn("EventTrail disk spool: {} action(s), plus {} set(s) with an unknown count, captured for "
                        + "another server id or database are held in spool/held; start with those settings against "
                        + "that database to write them. A set with an unknown count has no readable set.properties (a "
                        + "move was interrupted) and is never restored.{}", held, unknown, keep);
            }
        }
    }

    /** design-02 11.1: the "ready" line, once the position check has settled (at init or on a later check). */
    private void logSpoolReadyLine(DiskSpool diskSpool) {
        long limit = diskSpool.settings().capBytes() / (1024L * 1024L);
        DiskSpool.SpoolStats stats = diskSpool.stats();
        if (stats.waitingFrames() > 0) {
            LOGGER.info("EventTrail disk spool ready (limit {} MiB); {} actions ({} MiB) from an earlier run are waiting "
                    + "and will be written.", limit, stats.waitingFrames(), stats.waitingBytes() / (1024L * 1024L));
        } else {
            LOGGER.info("EventTrail disk spool ready (limit {} MiB).", limit);
        }
    }

    /**
     * Writer thread, each loop: the paused-check retry (30 s), the NORMAL checkpoint gate (5 s), the paused-replay
     * retry (5 s). Returns true when a spool unit is due. Never throws. Q405 re-check NIT-E: the caller passes the
     * spool it read once, so this never reads a second, different value of the field.
     */
    private boolean spoolWriterHousekeeping(DiskSpool diskSpool) {
        try {
            if (diskSpool.state() != DiskSpool.State.READY) return false;
            long now = System.nanoTime();
            if (!diskSpool.positionSettled()) {
                if (now - spoolSettleRetryNotBeforeNanos >= 0) {
                    spoolSettleRetryNotBeforeNanos = now + SPOOL_SETTLE_RETRY_NANOS;
                    try {
                        if (settleSpool()) {
                            LOGGER.info("EventTrail disk spool: the database position check succeeded; replay resumes.");
                            logSpoolReadyLine(diskSpool);
                            logHeldIfChanged(diskSpool);
                        }
                    } catch (SQLException failure) {
                        if (!isSpoolLockWait(failure) && !isRetryableWriteFailure(failure)) {
                            diskSpool.turnOff("position-check-refused", failure);
                        }
                    } catch (Exception failure) {
                        diskSpool.turnOff("unexpected-failure", failure);
                        diskSpool.tellLateRefusal();
                    }
                }
                return false;
            }
            // design-02 6.1: SQLite target at NORMAL: confirm by a full checkpoint, then the spool may delete.
            if (spoolCommitNeedsCheckpoint() && spoolCommittedPosition > spoolCheckpointedPosition
                    && (now - spoolLastCheckpointNanos >= SPOOL_CHECKPOINT_INTERVAL_NANOS
                    || spoolCommittedPosition >= diskSpool.publishedHighWater())) {
                spoolLastCheckpointNanos = now;
                long x = spoolCommittedPosition;
                try {
                    if (spoolCheckpointConfirms()) {
                        spoolCheckpointedPosition = x;
                        diskSpool.requestDeleteThrough(x);
                    }
                } catch (SQLException | RuntimeException notConfirmed) {
                    // Tried again in 5 s; frames stay.
                }
            }
            if (diskSpool.replayStoppedReason() != null) return false;
            if (diskSpool.replayPaused() && now - spoolRetryNotBeforeNanos < 0) return false;
            return diskSpool.publishedHighWater() > spoolKnownPosition;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (RuntimeException unexpected) {
            diskSpool.stopReplay("unexpected-failure");
            return false;
        }
    }

    /** At stop: staged actions the spool thread has not committed yet (they will be written by the next start). */
    private boolean spoolStagedAwaitingCommit() {
        DiskSpool diskSpool = spool;
        return diskSpool != null && diskSpool.state() == DiskSpool.State.READY && diskSpool.positionSettled()
                && diskSpool.replayStoppedReason() == null && !diskSpool.replayPaused()
                && diskSpool.damagedReason() == null && diskSpool.stagedActions() > 0;
    }

    /** One frame of a spool unit: decoded rows, or null rows when it is unreadable and only advanced past. */
    private record SpoolFrame(long seq, int rowCount, long minRowTs, List<SchemaV1Row> rows, long retainedBytes,
                              boolean thisRun) {}

    /** A spool unit: frames m+1..through (some may have been skipped as unreadable), advanced m -> through. */
    private record SpoolUnit(long from, long through, List<SpoolFrame> frames) {}

    /** Tests only (MAJOR-2): runs on the writer between its one high-water read and the frame read. */
    void beforeSpoolFrameRead() {
    }

    /**
     * Tests only (own check M5): runs on the writer right after the list step, before the row transaction starts; a
     * failure thrown here is retry-safe, as a connection lost between the two steps.
     */
    void afterWriteListStep() throws SQLException {
    }

    /**
     * Tests only (r2, the S2 in-doubt active unit): runs once the commit counts as sent, right before it; a failure
     * thrown here is a commit whose outcome is unknown.
     */
    void beforeWriteCommit(boolean spoolUnit) throws SQLException {
        CommitSeamForTest hook = beforeWriteCommitForTest;
        if (hook != null) hook.beforeCommit(spoolUnit);
    }

    /**
     * R8 tests only (lead decision 1530b): test only; never set in production. When set, {@link #beforeWriteCommit}
     * runs it, so a same-package test can fault the commit of the final MySQL storage class. Null in production, where
     * {@link #beforeWriteCommit} does nothing.
     */
    volatile CommitSeamForTest beforeWriteCommitForTest;

    /** R8 tests only: the {@link #beforeWriteCommitForTest} hook. */
    @FunctionalInterface
    interface CommitSeamForTest {
        void beforeCommit(boolean spoolUnit) throws SQLException;
    }

    /**
     * Tests only (R-16, r9): runs right after the commit returned, before it counts as confirmed; a failure thrown here
     * is a commit that landed but whose caller saw a failure, as when the connection dies after the server committed.
     */
    void afterWriteCommit(boolean spoolUnit) throws SQLException {
    }

    /** design-02 4.5: the next unit (at most 100 rows, or one larger frame alone); null when nothing is readable. */
    private SpoolUnit nextSpoolUnit(DiskSpool diskSpool) throws SQLException {
        long m = spoolKnownPosition;
        // MAJOR-2 (r2): the high-water is read once, before the frame read, and bounds both the read and the
        // advance-only unit below; a frame published in between is read by the next unit, never advanced past.
        long published = diskSpool.publishedHighWater();
        beforeSpoolFrameRead();
        List<SpoolFile.StoredFrame> stored = diskSpool.readFrames(m, published, WRITE_BATCH_SIZE + 1);
        if (stored.isEmpty()) {
            // Every frame in (m, published] is marked unreadable (or none is left): an advance-only transaction moves
            // past them.
            return published > m ? new SpoolUnit(m, published, List.of()) : null;
        }
        List<SpoolFrame> frames = new ArrayList<>();
        int rows = 0;
        long through = m;
        for (SpoolFile.StoredFrame frame : stored) {
            if (spoolKnownUnreadable.contains(frame.seq())) {
                through = frame.seq();
                continue;
            }
            List<SchemaV1Row> decoded = null;
            if (SpoolFrameCodec.crc(frame.seq(), frame.rowCount(), frame.payload()) == frame.crc32c()) {
                try {
                    decoded = SpoolFrameCodec.decode(frame.payload(), frame.rowCount());
                } catch (SpoolFrameCodec.UnreadableFrame unreadable) {
                    decoded = null;
                }
            }
            boolean thisRun = frame.seq() > diskSpool.carriedInThrough;
            if (decoded == null) {
                if (diskSpool.damagedReason() != null) {
                    // L14 with m-5: the first CRC failure ends read-only replay after an in-run failure. R-4 (r9): the
                    // good frames before it are written first; replay stops when the bad frame comes first, i.e. at
                    // once when there are none, or at the next unit once this partial one has resolved.
                    if (frames.isEmpty()) {
                        diskSpool.stopReplay("read-only-check-failed");
                        return null;
                    }
                    return new SpoolUnit(m, through, frames);
                }
                spoolKnownUnreadable.add(frame.seq());
                diskSpool.reportUnreadable(frame.seq(), frame.rowCount(), thisRun);
                through = frame.seq();
                break;
            }
            if (!frames.isEmpty() && rows + decoded.size() > WRITE_BATCH_SIZE) break;
            long retained = 0L;
            for (SchemaV1Row row : decoded) retained += SchemaV1RowCodec.retainedBytes(row);
            // R-5 (r9): the age test uses the decoded rows' own earliest timestamp (inside the CRC), never the stored
            // min_row_ts column, which the CRC does not cover.
            frames.add(new SpoolFrame(frame.seq(), frame.rowCount(), SpoolFrameCodec.minTimestamp(decoded), decoded,
                    retained, thisRun));
            rows += decoded.size();
            through = frame.seq();
            if (rows >= WRITE_BATCH_SIZE) break;
        }
        return through > m ? new SpoolUnit(m, through, frames) : null;
    }

    /** Returns false only when the writer must stop (deadline, forced stop, identified ownership refusal). */
    private boolean replaySpoolUnit(DiskSpool diskSpool) {
        SpoolUnit unit;
        try {
            unit = nextSpoolUnit(diskSpool);
        } catch (SQLException readFailure) {
            // SQLITE_CORRUPT, NOTADB, IOERR on a read: an in-run failure (7.3); the read-only replay ends too.
            diskSpool.requestDamage("read-failed");
            diskSpool.stopReplay("read-failed");
            return true;
        }
        if (unit == null) return true;
        return attemptSpoolUnit(unit, unit.frames().size() > 1);
    }

    private long spoolExpiryCutoff(DiskSpool diskSpool) {
        int days = diskSpool.settings().retentionDays();
        if (days <= 0) return Long.MIN_VALUE;
        return diskSpool.settings().clock().getAsLong() - TimeUnit.DAYS.toMillis(days) - SPOOL_EXPIRY_MARGIN_MILLIS;
    }

    /**
     * design-02 6.4 to 6.7 and design-01 7.2: one spool unit until it is resolved. The age test runs before every
     * attempt (M-4). After any failure or a 0-row advance the position is re-read and classified (M-3): P = m
     * retries exactly the same range, an own late commit resolves through P, anything else is out of step. A lock
     * wait on the advance pauses replay (M-2); a definite refusal of the position statement stops it (m-4); a row
     * refusal isolates the frames and drops a poison frame after the bounded tries (L9).
     */
    private boolean attemptSpoolUnit(SpoolUnit unit, boolean mayIsolate) {
        DiskSpool diskSpool = spool;
        String component = SpoolPosition.component(diskSpool.metaIdHexForWriter());
        int attempts = 0;
        int boundedAttempts = 0;
        long retryDelay = initialRetryDelayMillis();
        int unitRows = 0;
        for (SpoolFrame frame : unit.frames()) unitRows += frame.rowCount();
        while (!forceWriterStop && !shutdownDeadlineExpired()) {
            // M-2/M-3: a stopped replay never keeps the writer from memory units; the frames stay for the next start.
            if (diskSpool.replayStoppedReason() != null) return true;
            attempts++;
            flushDroppedBatchLog(false);
            long cutoff = spoolExpiryCutoff(diskSpool);
            List<PendingGroup> groups = new ArrayList<>();
            Set<Long> expired = new HashSet<>();
            for (SpoolFrame frame : unit.frames()) {
                if (frame.minRowTs() < cutoff) expired.add(frame.seq());
                else groups.add(new PendingGroup(frame.rows(), frame.retainedBytes()));
            }
            try {
                writeBatchTransaction(groups, new SpoolAdvance(component, unit.from(), unit.through()));
                markDatabaseSuccess();
                logWriteRecoveryIfNeeded(attempts, unitRows);
                clearRetryingUnlessParked();
                publishWriteObservation();
                SpoolKillPoint.reach(SpoolKillPoint.AFTER_TARGET_COMMIT);
                resolveSpoolUnit(diskSpool, unit, unit.through(), expired);
                return true;
            } catch (BatchWriteFailure failure) {
                if (forceWriterStop || shutdownDeadlineExpired()) return false;
                var identified = EventTrailFailure.find(failure);
                if (identified.isPresent()) {
                    synchronized (writeLifecycleLock) { writerFailure = identified.get(); }
                    return false;
                }
                SQLException cause = failure.getCause();
                if (failure.commitSent()) {
                    spoolInDoubtEnds.incrementAndGet();
                    spoolOwnInDoubtEnds.add(unit.through());
                    spoolOwnInDoubtExpired.put(unit.through(), Set.copyOf(expired));
                }
                if (cause instanceof SpoolSessionLimitConnectionFailed) {
                    // R-10 (r9): the connection failed while the session limit was being set: an outage, not a
                    // refusal (the limit stays on for the run). The connection was evicted. Only the auto-commit
                    // switch and the limit's own read or SET were sent; no advance, row or commit, so the unit is
                    // retried, with the limit, like any outage.
                    if (!spoolSessionLimitConnectionWarned) {
                        spoolSessionLimitConnectionWarned = true;
                        LOGGER.warn("EventTrail disk spool: the database connection failed while the session time "
                                + "limit for spool writes was being set ({}); the connection is dropped and the spool "
                                + "write is retried. Recording continues.", sqlStateOf(cause.getCause()));
                    }
                    retryingWrites.set(true);
                    publishWriteObservation();
                    logRetryableWriteFailure(unitRows, writeFailureDiagnostic(failure));
                    if (!sleepBeforeRetry(retryDelay)) return false;
                    retryDelay = Math.min(maxRetryDelayMillis(), Math.max(retryDelay + 1L, retryDelay * 2L));
                    continue;
                }
                if (cause instanceof SpoolAdvanceLockBoundConnectionFailed) {
                    // N-2 (r3): the connection failed while the short lock wait was being set: an outage, not a
                    // refusal. The connection was evicted. What the unit had sent by then: the auto-commit switch;
                    // unless the session limit was already refused, the session limit's read and SET (its restore
                    // in the finally can add one more WARN); and the lock wait's own read or SET that failed. No
                    // advance, no row and no commit was sent, so the unit is retried, with the bound, like any
                    // outage.
                    if (!spoolAdvanceLockBoundConnectionWarned) {
                        spoolAdvanceLockBoundConnectionWarned = true;
                        LOGGER.warn("EventTrail disk spool: the database connection failed while the short lock wait "
                                + "for the spool position was being set ({}); the connection is dropped and the "
                                + "spool write is retried. Recording continues.", sqlStateOf(cause.getCause()));
                    }
                    retryingWrites.set(true);
                    publishWriteObservation();
                    logRetryableWriteFailure(unitRows, writeFailureDiagnostic(failure));
                    if (!sleepBeforeRetry(retryDelay)) return false;
                    retryDelay = Math.min(maxRetryDelayMillis(), Math.max(retryDelay + 1L, retryDelay * 2L));
                    continue;
                }
                if (cause instanceof SpoolAdvanceLockBoundRefused) {
                    // N-2 (r3): reached only for a refusal by the database (the connection was still valid).
                    spoolAdvanceLockBoundRefused = true;
                    if (!spoolAdvanceLockBoundWarned) {
                        spoolAdvanceLockBoundWarned = true;
                        LOGGER.warn("EventTrail disk spool: the database did not accept a short lock wait for the spool "
                                + "position ({}); a lock held on it pauses replay only after the write query timeout. "
                                + "Recording continues.", sqlStateOf(cause.getCause()));
                    }
                    continue;
                }
                if (cause instanceof SpoolSessionLimitRefused) {
                    spoolSessionLimitRefused = true;
                    if (!spoolSessionLimitWarned) {
                        spoolSessionLimitWarned = true;
                        LOGGER.warn("EventTrail disk spool: the database did not accept a session time limit ({}); a "
                                + "database session that dies during a spool write can pause replay until the database "
                                + "ends it. Recording continues.", sqlStateOf(cause.getCause()));
                    }
                    continue;
                }
                boolean zeroRows = cause instanceof SpoolZeroRowAdvance;
                // MAJOR-4 (r2): a query timeout on the advance is a lock wait too (a server or proxy that refused the
                // 2 s bound, or a bound longer than it): paused, never retried in place for ever.
                if (failure.inAdvance() && !zeroRows
                        && (isSpoolLockWait(cause) || EventTrailDiagnostics.isTimeout(cause))) {
                    // M-2 step 3: paused; memory units flow first; this unit is retried at most every 5 s.
                    diskSpool.setReplayPaused(true);
                    spoolRetryNotBeforeNanos = System.nanoTime() + SPOOL_PAUSE_RETRY_NANOS;
                    return true;
                }
                // m-4: the position statement itself was refused (a permission refusal on MySQL/PostgreSQL, any other
                // non-retryable refusal on its own row): replay stops; the frames are never charged as poison.
                if (failure.inAdvance() && !zeroRows && !isRetryableWriteFailure(cause)
                        && (isDefiniteRowRefusal(cause) || failure.connectionLostBy() == null)) {
                    diskSpool.stopReplay("position-refused");
                    return true;
                }
                SpoolPosition.Reread reread = rereadSpoolPosition(component);
                if (reread.kind() == SpoolPosition.RereadKind.ABSENT) {
                    // R-1 (r9): the row is gone (a failover to a lagging copy, a restore, the table cleared): not
                    // P = m and not an own end, so out of step (6.5). Replay stops; the frames stay, and the next
                    // start holds them (m-5).
                    diskSpool.stopReplay("out-of-step");
                    return true;
                }
                if (reread.kind() == SpoolPosition.RereadKind.PRESENT) {
                    long p = reread.position();
                    SpoolPosition.Resync resync = SpoolPosition.classifyResync(p, unit.from(), spoolOwnInDoubtEnds);
                    if (resync == SpoolPosition.Resync.OWN_COMMIT_LANDED) {
                        spoolOwnCommitLanded.incrementAndGet();
                        // MINOR-2 (r2): the landed attempt's own expired frames are counted as expired, not written.
                        resolveSpoolUnit(diskSpool, unit, p, spoolOwnInDoubtExpired.getOrDefault(p, Set.of()));
                        return true;
                    }
                    if (resync == SpoolPosition.Resync.OUT_OF_STEP) {
                        diskSpool.stopReplay("out-of-step");
                        return true;
                    }
                }
                String diagnostic = writeFailureDiagnostic(failure);
                // R-1 (r9): only a re-read that did not answer keeps the bounded retry.
                boolean retryable = !failure.retrySafe() || zeroRows
                        || reread.kind() == SpoolPosition.RereadKind.READ_FAILED
                        || isRetryableWriteFailure(cause) || failure.packetLimitTransport()
                        || (failure.connectionLostBy() != null && !isDefiniteRowRefusal(cause));
                if (retryable) {
                    retryingWrites.set(true);
                    publishWriteObservation();
                    logRetryableWriteFailure(unitRows, diagnostic);
                } else if (mayIsolate && unit.frames().size() > 1) {
                    return isolateSpoolUnit(unit);
                } else if (++boundedAttempts < MAX_PERMANENT_ERROR_ATTEMPTS) {
                    retryingWrites.set(true);
                    publishWriteObservation();
                } else if (unit.frames().isEmpty()) {
                    // An advance-only transaction that keeps being refused: nothing to drop; replay stops (m-4).
                    diskSpool.stopReplay("position-refused");
                    return true;
                } else {
                    // L9: a poison action from the spool is dropped and counted as from memory; the position moves
                    // past it (advance-only), so its frame is deleted once X passes it (n-8). MINOR-3 (r2): it is
                    // charged only once that advance has committed; if the advance stops instead (out of step,
                    // refused, the deadline), the frame stays, uncharged, for the next start.
                    resetWriteRetryClock();
                    clearRetryingUnlessParked();
                    publishWriteObservation();
                    boolean keepGoing = attemptSpoolUnit(new SpoolUnit(unit.from(), unit.through(), List.of()), false);
                    if (spoolKnownPosition >= unit.through()) {
                        for (SpoolFrame frame : unit.frames()) {
                            if (frame.thisRun()) {
                                permanentFailedWrites.addAndGet(frame.rowCount());
                                diskSpool.poisonThisRunRows.addAndGet(frame.rowCount());
                            } else {
                                diskSpool.carriedInLostActions.incrementAndGet();
                            }
                        }
                        recordDroppedBatch(unitRows, attempts, DropReason.BOUNDED_TRIES_USED, diagnostic);
                    }
                    return keepGoing;
                }
                if (!sleepBeforeRetry(retryDelay)) return false;
                retryDelay = Math.min(maxRetryDelayMillis(), Math.max(retryDelay + 1L, retryDelay * 2L));
            }
        }
        return false;
    }

    /** writer-01 3 for spool units: each frame alone, in sequence order; then any unreadable tail advance-only. */
    private boolean isolateSpoolUnit(SpoolUnit unit) {
        for (SpoolFrame frame : unit.frames()) {
            if (spool.replayStoppedReason() != null || spool.replayPaused()) return true;
            if (frame.seq() <= spoolKnownPosition) continue;
            SpoolUnit single = new SpoolUnit(spoolKnownPosition, frame.seq(), List.of(frame));
            if (!attemptSpoolUnit(single, false)) return false;
            if (spoolKnownPosition < frame.seq()) return true;
        }
        if (spoolKnownPosition < unit.through()) {
            return attemptSpoolUnit(new SpoolUnit(spoolKnownPosition, unit.through(), List.of()), false);
        }
        return true;
    }

    /** The unit is committed through {@code through}: count, move the position, ask for the delete (6.1). */
    private void resolveSpoolUnit(DiskSpool diskSpool, SpoolUnit unit, long through, Set<Long> expired) {
        long writtenThisRun = 0, expiredActions = 0, expiredRows = 0;
        for (SpoolFrame frame : unit.frames()) {
            if (frame.seq() > through) continue;
            if (expired.contains(frame.seq())) {
                expiredActions++;
                expiredRows += frame.rowCount();
                if (frame.thisRun()) diskSpool.expiredThisRunRows.addAndGet(frame.rowCount());
            } else if (frame.thisRun()) {
                writtenThisRun += frame.rowCount();
            } else {
                diskSpool.carriedInWrittenActions.incrementAndGet();
                diskSpool.carriedInWrittenRows.addAndGet(frame.rowCount());
            }
        }
        if (writtenThisRun > 0) {
            synchronized (writeLifecycleLock) {
                successfulWrites.addAndGet(writtenThisRun);
                successfulWriteBatches.incrementAndGet();
            }
            diskSpool.writtenFromSpoolRows.addAndGet(writtenThisRun);
        }
        if (expiredActions > 0) {
            diskSpool.expiredActions.addAndGet(expiredActions);
            diskSpool.expiredRows.addAndGet(expiredRows);
            if (!spoolExpiredWarned) {
                spoolExpiredWarned = true;
                LOGGER.warn("EventTrail disk spool: {} waiting action(s) ({} rows) were older than retention.days and "
                        + "were not written.", expiredActions, expiredRows);
            }
        }
        spoolKnownPosition = through;
        spoolCommittedPosition = through;
        spoolOwnInDoubtEnds.clear();
        spoolOwnInDoubtExpired.clear();
        spoolKnownUnreadable.removeIf(seq -> seq <= through);
        diskSpool.setReplayPaused(false);
        if (!spoolCommitNeedsCheckpoint()) {
            spoolCheckpointedPosition = through;
            diskSpool.requestDeleteThrough(through);
        }
    }

    /**
     * n-10: the re-read has its own MutationScope, native gate and cancellation registration, as the insert has.
     * R-1 (r9): tri-state: a row found is PRESENT, a read that answered with no row is ABSENT, and a read that failed
     * (or was cancelled) is READ_FAILED; a null no longer means both.
     */
    private SpoolPosition.Reread rereadSpoolPosition(String component) {
        MutationScope mutation = null;
        Connection connection = null;
        try {
            mutation = beginMutation(MutationKind.AUDIT, writerShutdownDeadlineNanos);
            connection = connection();
            mutation.enterNative();
            activeWriteConnection = connection;
            PreparedStatement read = connection.prepareStatement(SpoolPosition.READ_SQL);
            try (read) {
                if (forceWriterStop) activeWriteOperation.cancel();
                activeWriteOperation.register(read, connection);
                read.setQueryTimeout(writeQueryTimeoutSeconds());
                read.setString(1, component);
                try (ResultSet rs = read.executeQuery()) {
                    return rs.next() ? SpoolPosition.Reread.present(rs.getLong(1)) : SpoolPosition.Reread.ABSENT;
                }
            } finally {
                activeWriteOperation.clear(read);
            }
        } catch (SQLException | RuntimeException unavailable) {
            return SpoolPosition.Reread.READ_FAILED;
        } finally {
            activeWriteConnection = null;
            if (connection != null) {
                try { connection.close(); } catch (SQLException | RuntimeException ignored) { /* pool-owned */ }
            }
            if (mutation != null) mutation.close();
        }
    }

    /**
     * N-3 (r3): true when the group at the head of the memory queue was admitted past waiting frames. Groups admitted
     * before the latch (older than every waiting frame) are then all written, so a spool unit may go ahead of the rest.
     * Writer thread only (the only consumer), so the head cannot change under it except by a producer's append.
     */
    private boolean headGroupAdmittedPast() {
        PendingGroup head = writeQueue.peek();
        return head != null && head.admittedPast();
    }

    private static String sqlStateOf(Throwable failure) {
        return failure instanceof SQLException sql && sql.getSQLState() != null ? sql.getSQLState() : "unknown";
    }

    /**
     * The writer's terminal path (S2, design-02 6.8). Stage only groups proved absent, waiting for room until
     * the shutdown deadline. Preserve the uncertainty of the exact attempted unit, separately from unsent groups.
     */
    private int saveOrDiscardPendingAtShutdown(List<PendingGroup> activeBatch) {
        List<PendingGroup> provenAbsentParked = resolveParkedUnitsInDoubtAtStop();
        List<PendingGroup> candidates = new ArrayList<>();
        int lost = 0;
        if (activeBatch != null && !activeBatch.isEmpty()) {
            if (activeUnitProvenAbsent) {
                candidates.addAll(activeBatch);
            } else if (activeUnitInDoubt) {
                // R8 5f [F2] [F9]: an identity storage's uncertain active unit is in doubt, never lost.
                resolveActiveUnitInDoubtAtStop(activeBatch);
            } else {
                lost += rowCount(activeBatch);
                resolvePending(activeBatch, WriteResolution.SHUTDOWN_LOST);
            }
            activeBatch.clear();
        }
        candidates.addAll(provenAbsentParked);
        candidates.addAll(isolatedGroups);
        isolatedGroups.clear();
        writeQueue.drainTo(candidates);
        DiskSpool diskSpool = spool;
        boolean spoolTakes = diskSpool != null && closeStarted && diskSpool.state() == DiskSpool.State.READY
                && diskSpool.positionSettled() && diskSpool.damagedReason() == null;
        if (!spoolTakes) {
            lost += rowCount(candidates);
            resolvePending(candidates, WriteResolution.SHUTDOWN_LOST);
            return lost;
        }
        long deadline = writerShutdownDeadlineNanos;
        for (PendingGroup group : candidates) {
            List<PendingGroup> one = new ArrayList<>(List.of(group));
            boolean saved = false;
            if (spoolTakes) {
                try {
                    saved = diskSpool.stageAtStop(group.rows(), group.retainedBytes(), deadline);
                } catch (RuntimeException failure) {
                    saved = false;
                }
                if (!saved) spoolTakes = false;
            }
            if (saved) {
                resolvePending(one, WriteResolution.SAVED_AT_STOP);
            } else {
                lost += group.size();
                resolvePending(one, WriteResolution.SHUTDOWN_LOST);
            }
        }
        return lost;
    }

    private void runWriter() {
        List<PendingGroup> activeBatch = null;
        Throwable terminalFailure = null;
        try {
            while (!forceWriterStop) {
                // The existing bounded idle poll also observes backend revocation.
                // No storage/native/cancellation lock is held while publishing below.
                if (refreshBackendRestriction() != null) break;
                // R8 5c: the parked units' proof tries (5 s apart, one resolver borrow, at most 1 s per pass). A unit
                // proven gone and absent becomes this pass's active unit at once, so a stop below still finds it.
                if (!parkedUnits.isEmpty()) {
                    ParkedUnit resend = runParkedTries();
                    if (resend != null) {
                        activeBatch = resend.groups;
                        selectProvenAbsentUnit();
                    }
                }
                // design-02 5.2 / L6: at stop the writer replays memory, then the spool, until the deadline.
                DiskSpool loopSpool = spool;
                boolean spoolDue = loopSpool != null && spoolWriterHousekeeping(loopSpool);
                // Parked rows do not hold the stop open. Terminal cleanup preserves completed absence proofs.
                if (writeShutdownRequested && pendingWrites.get() - parkedRows.get() == 0 && !spoolDue
                        && !spoolStagedAwaitingCommit()) break;
                if (shutdownDeadlineExpired()) break;
                // af-1 F7: drops held back by the rate limit are reported once their interval has passed.
                flushDroppedBatchLog(false);
                warnDropsIfDue(false);

                // R8 5c: the resend of a unit proven gone and absent (the landed classification, unchanged).
                if (activeBatch != null) {
                    if (!persistWithRetry(activeBatch)) break;
                    activeBatch = null;
                    continue;
                }
                // R8 5g: while a unit is held past the lease limit the writer takes no new unit (records go to the
                // spool as in an outage); the held unit keeps its tries.
                if (heldUnitPresent()) {
                    try {
                        Thread.sleep(WRITE_QUEUE_POLL_MS);
                    } catch (InterruptedException e) {
                        if (forceWriterStop || shutdownDeadlineExpired()) break;
                    }
                    continue;
                }

                // Finish splitting older memory groups before taking new work. A held lease can arise on
                // any one of these attempts, so return to the resolver and its lease check after each group.
                if (!isolatedGroups.isEmpty()) {
                    activeBatch = new ArrayList<>(List.of(isolatedGroups.removeFirst()));
                    selectProvenAbsentUnit();
                    if (!persistWithRetry(activeBatch)) break;
                    activeBatch = null;
                    continue;
                }

                // design-01 7.1: memory first (it holds the older actions). Only while the group at the head of the
                // memory queue was admitted past waiting frames (the exception row, MAJOR-1; N-3, r3: the queue is
                // FIFO, so every group admitted before the latch is then written) does a spool unit go after 8
                // memory units in a row; otherwise the spool waits for an empty memory queue. A unit is all-memory
                // or all-spool.
                if (spoolDue && (writeQueue.isEmpty() || (pendingAdmittedPastGroups.get() > 0
                        && headGroupAdmittedPast()
                        && memoryUnitsWhileSpoolWaits >= SPOOL_STARVATION_MEMORY_UNITS))) {
                    memoryUnitsWhileSpoolWaits = 0;
                    if (!replaySpoolUnit(loopSpool)) break;
                    continue;
                }

                PendingGroup first;
                try {
                    first = writeQueue.poll(spoolDue ? 0L : WRITE_QUEUE_POLL_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    if (forceWriterStop || shutdownDeadlineExpired()) break;
                    continue;
                }
                if (first == null) continue;
                memoryUnitsWhileSpoolWaits = spoolDue ? memoryUnitsWhileSpoolWaits + 1 : 0;

                // Whole groups only (writer-01 2.5): at most WRITE_BATCH_SIZE rows, or exactly one group that is
                // larger on its own. A group that would cross the limit waits for the next batch.
                activeBatch = new ArrayList<>();
                activeBatch.add(first);
                selectProvenAbsentUnit();
                int batchRows = first.size();
                while (batchRows < WRITE_BATCH_SIZE) {
                    PendingGroup next = writeQueue.peek();
                    if (next == null || next.size() > WRITE_BATCH_SIZE - batchRows) break;
                    PendingGroup taken = writeQueue.poll();
                    // Taken first, so a violation below still resolves (discards) whatever was removed.
                    if (taken != null) activeBatch.add(taken);
                    if (taken != next) {
                        throw new IllegalStateException("EventTrail write queue has a second consumer");
                    }
                    batchRows += taken.size();
                }

                batchAssembled(Collections.unmodifiableList(activeBatch));
                if (!persistWithRetry(activeBatch)) break;
                activeBatch = null;
            }
        } catch (Throwable error) {
            terminalFailure = error;
        } finally {
            // Linearize terminal admission with tryLog before draining. Thread
            // liveness is not admission authority while this finally still runs.
            try {
                EventTrailFailure known;
                synchronized (writeLifecycleLock) {
                    known = backendRestriction != null ? backendRestriction : writerFailure;
                }
                EventTrailFailure terminalReason = known != null ? known : closeStarted ? null
                        : EventTrailFailure.from(terminalFailure, EventTrailFailure.Phase.WRITER, failureBackend);
                synchronized (writeLifecycleLock) {
                    acceptingWrites = false;
                    writerTerminated = true;
                    writerFailure = terminalReason;
                    writerStateVersion++;
                }
                retryingWrites.set(false);
                publishWriteObservation();
                int lost = saveOrDiscardPendingAtShutdown(activeBatch);
                // af-1 F7: no drop of this run stays unreported when the writer ends (outside the rate limit).
                flushDroppedBatchLog(true);
                warnDropsIfDue(true);
                if (terminalFailure != null) {
                    logUnexpectedStorageFailure("run the database writer", terminalFailure);
                }
                if (lost > 0) {
                    LOGGER.error(
                            "EventTrail {} writer stopped with {} accepted audit entr{} not commit-confirmed. " +
                                    "Their in-memory reservations were discarded; an uncertain transaction may still have database rows.",
                            getBackendName(), lost, lost == 1 ? "y" : "ies");
                }
            } finally {
                writerNativeWorkAcknowledged = true;
                backendOperationFinished();
            }
        }
    }

    /** How one unit of whole groups ended (writer-01 3). */
    private enum UnitOutcome {
        /** Every group of the unit was resolved: written, or permanently failed. */
        DONE,
        /** A retry-safe refusal of a batch of several groups: each group is written alone next. */
        ISOLATE,
        /** Shutdown deadline, forced stop or an identified ownership/lifecycle refusal: the unit stays unresolved. */
        STOP
    }

    private void selectProvenAbsentUnit() {
        activeUnitProvenAbsent = true;
        activeUnitInDoubt = false;
        activeUnitUncertain = null;
    }

    /**
     * Returns false only when the writer must stop. Only groups in the current attempt remain in {@code batch}.
     * After a retry-safe batch refusal, attempt the first group alone and hand the absent siblings back to the
     * writer loop in admission order (writer-01 3). The loop honors a held lease before attempting any sibling.
     */
    private boolean persistWithRetry(List<PendingGroup> batch) {
        UnitOutcome outcome = attemptUnit(batch, batch.size() > 1);
        if (outcome != UnitOutcome.ISOLATE) return outcome == UnitOutcome.DONE;
        for (int index = batch.size() - 1; index > 0; index--) {
            isolatedGroups.addFirst(batch.remove(index));
        }
        return attemptUnit(batch, false) == UnitOutcome.DONE;
    }

    /**
     * Writes {@code unit} (whole groups, admission order) until it is resolved or the writer must stop. Outage,
     * lock-wait, time-limit and database-wide refusal failures are retried without limit; so is a retry-safe
     * failure whose rollback failed with a connection outage, unless the failure itself is a definite row refusal
     * (SQLState class 22, 23, 42 or 45 in its chain; fix-03 A). Any other retry-safe
     * failure returns {@link UnitOutcome#ISOLATE} when {@code mayIsolate}, otherwise it is retried a small, bounded
     * number of times so one malformed action cannot stall every later write; only those failures count toward
     * the bound (A1). A failure that is not retry-safe (commit outcome unknown, or an unproven discard) resolves
     * the whole unit as permanently failed at once: it is never isolated or retried. pg9592: a COMMIT the server
     * ended itself whose own ids a lookup proved absent is sent again once for that proof, as an outage retry (no
     * limit); a resend that fails the same way is settled again by a new lookup of its own new ids.
     */
    private UnitOutcome attemptUnit(List<PendingGroup> unit, boolean mayIsolate) {
        // Rows, not groups: the log lines report entries of this unit (writer-01 2.5, WR6).
        int unitRows = rowCount(unit);
        int attempts = 0;
        // Only bounded-path failures count toward MAX_PERMANENT_ERROR_ATTEMPTS; retries without limit do not (A1).
        // It bounds that path only, not the unit: outage retries, the pg9592 proven-absent resends included, never
        // count here.
        int boundedAttempts = 0;
        long retryDelay = initialRetryDelayMillis();

        while (!forceWriterStop && !shutdownDeadlineExpired()) {
            attempts++;
            // af-1 F7: a unit retried for a long time does not hold back the report of earlier drops.
            flushDroppedBatchLog(false);
            try {
                activeUnitProvenAbsent = false;
                activeUnitInDoubt = false;
                activeUnitUncertain = null;
                writeBatchTransaction(unit, null);
                markDatabaseSuccess();
                logWriteRecoveryIfNeeded(attempts, unitRows);
                clearRetryingUnlessParked();
                publishWriteObservation();
                return UnitOutcome.DONE;
            } catch (BatchWriteFailure failure) {
                // S2 (design-02 6.8): proven absent only when the attempt failed retry-safe (rolled back or discarded).
                activeUnitProvenAbsent = failure.retrySafe();
                // R8 5b step 1 [F2] [F9]: before the STOP returns, so a stop that meets the failure gives IN_DOUBT.
                UncertainAttempt uncertain = failure.uncertain();
                activeUnitInDoubt = uncertain != null;
                activeUnitUncertain = uncertain;
                if (forceWriterStop || shutdownDeadlineExpired()) return UnitOutcome.STOP;
                // A positively identified ownership/lifecycle refusal is not a
                // transient connectivity outage and cannot admit more audit data.
                var identified = EventTrailFailure.find(failure);
                if (identified.isPresent()) {
                    synchronized (writeLifecycleLock) { writerFailure = identified.get(); }
                    return UnitOutcome.STOP;
                }
                // Message-free (fix-03 C): states and vendor codes of the chain, and the lost connection if any.
                String diagnostic = writeFailureDiagnostic(failure);
                // R8 5b step 3 [F1]: the immediate proof try, before the landed classification, only with a known
                // identity (an unknown one takes the floor below: in doubt at once, no resend), or when the server
                // itself ended the session at COMMIT (pg9592: the lookup alone).
                boolean retrySafe = failure.retrySafe();
                boolean sessionEndedAbsent = false;
                if (uncertain != null && (uncertain.identity.isKnown() || uncertain.sessionEnded)) {
                    ProofTry proof = immediateProofTry(uncertain);
                    if (proof.outcome() == ProofOutcome.GONE_PRESENT) {
                        activeUnitInDoubt = false;
                        activeUnitUncertain = null;
                        resolvePending(unit, WriteResolution.WRITTEN);
                        markDatabaseSuccess();
                        logInDoubtFoundStored(unitRows, uncertain);
                        logWriteRecoveryIfNeeded(attempts, unitRows);
                        clearRetryingUnlessParked();
                        publishWriteObservation();
                        return UnitOutcome.DONE;
                    }
                    if (proof.outcome() == ProofOutcome.GONE_ABSENT) {
                        // Session and lookup proof make this attempt retry-safe. Classify the original failure
                        // below before choosing the next write attempt.
                        retrySafe = true;
                        sessionEndedAbsent = uncertain.sessionEnded;
                        selectProvenAbsentUnit();
                    } else {
                        // No proof: first what the retry branch does when the failure would be retryable as a
                        // retry-safe one (C5), then set the unit aside (or hold it past the lease limit, 5g).
                        if (wouldRetryAsRetrySafe(failure)) {
                            retryingWrites.set(true);
                            publishWriteObservation();
                            logRetryableWriteFailure(unitRows, diagnostic);
                        }
                        parkUnit(unit, unitRows, uncertain, proof.gone(), failure.commitSent()
                                ? DropReason.COMMIT_OUTCOME_UNKNOWN : DropReason.CONNECTION_NOT_PROVEN_DISCARDED);
                        activeUnitInDoubt = false;
                        activeUnitUncertain = null;
                        return UnitOutcome.DONE;
                    }
                }
                // pg9592, the retry contract for a COMMIT the server ended itself: ONE resend per absence proof, and
                // connection-outage retries without limit (the policy above), so no cap ever drops proven-absent work.
                // Its failure is an outage (57P01/57P02 in the chain), and sessionEndedAbsent keeps that so even if
                // the classifier said otherwise: the unit is resent once for this proof after the outage delay, never
                // isolated and never counted toward MAX_PERMANENT_ERROR_ATTEMPTS. The resend is a new attempt with
                // new ids; failing the same way, it is settled again above by a new lookup of exactly those ids
                // (absent: one more resend; present: WRITTEN; no proof: parked, and a parked unit is resent only after
                // a parked try proves its own ids absent). No resend rides on an earlier attempt's proof.
                boolean retryable = retrySafe && (sessionEndedAbsent || wouldRetryAsRetrySafe(failure));
                if (retryable) {
                    retryingWrites.set(true);
                    publishWriteObservation();
                    logRetryableWriteFailure(unitRows, diagnostic);
                } else if (retrySafe && mayIsolate) {
                    // The failed attempt left nothing (rolled back, or its connection discarded), so writing its
                    // groups again one by one cannot duplicate a row (writer-01 3).
                    return UnitOutcome.ISOLATE;
                } else if (retrySafe && ++boundedAttempts < MAX_PERMANENT_ERROR_ATTEMPTS) {
                    retryingWrites.set(true);
                    publishWriteObservation();
                    if (claimDiagnostic(OperationalDiagnostic.BOUNDED_BATCH_RETRY)) LOGGER.error(
                            "EventTrail write batch failed using {} storage (attempt {}/{}); retrying {} accepted entr{} " +
                                    "after a bounded delay ({}).",
                            getBackendName(), boundedAttempts, MAX_PERMANENT_ERROR_ATTEMPTS, unitRows,
                            unitRows == 1 ? "y" : "ies", diagnostic);
                } else {
                    // R8 5b step 4: an identity storage's uncertain unit whose identity is unknown is in doubt at
                    // once (the floor): never resent, never counted lost.
                    boolean inDoubt = activeUnitInDoubt;
                    String uncertainDetail = inDoubt && uncertain != null ? uncertain.detail(unitRows) : null;
                    resolvePending(unit, inDoubt ? WriteResolution.IN_DOUBT : WriteResolution.PERMANENT_FAILED);
                    activeUnitInDoubt = false;
                    activeUnitUncertain = null;
                    // The unit ended without a commit: a later retry starts its own stall clock (review-01 NIT-3).
                    resetWriteRetryClock();
                    clearRetryingUnlessParked();
                    publishWriteObservation();
                    // af-1 F7: every drop is reported (rate-limited), not only the first of the run.
                    recordDroppedBatch(unitRows, attempts, retrySafe ? DropReason.BOUNDED_TRIES_USED
                            : failure.commitSent() ? DropReason.COMMIT_OUTCOME_UNKNOWN
                            : DropReason.CONNECTION_NOT_PROVEN_DISCARDED, diagnostic, uncertainDetail);
                    return UnitOutcome.DONE;
                }

                if (!sleepBeforeRetry(retryDelay)) return UnitOutcome.STOP;
                retryDelay = Math.min(maxRetryDelayMillis(), Math.max(retryDelay + 1L, retryDelay * 2L));
            }
        }
        return UnitOutcome.STOP;
    }

    /**
     * One transaction of whole groups. With {@code advance} (a spool unit, writer-spool design-01 7.2): the
     * compare-and-set of the position row runs FIRST, then the batch INSERT, then the commit, so the rows and the
     * position commit or roll back together; a spool unit resolves nothing in the memory accounting here.
     */
    private void writeBatchTransaction(List<PendingGroup> batch, SpoolAdvance advance) throws BatchWriteFailure {
        // Name-column design 3: each row's keys come from the same stored row, made before the transaction opens and
        // written in it, so a row and its keys commit or roll back together.
        List<SchemaV1Row> rows = new ArrayList<>(rowCount(batch));
        for (PendingGroup group : batch) rows.addAll(group.rows());
        List<List<String>> keys = thingKeysOf(rows);
        HikariDataSource owner = null;
        Connection connection = null;
        MutationScope mutation = null;
        boolean transactionStarted = false;
        boolean autoCommitOff = false;
        boolean commitStarted = false;
        boolean committed = false;
        boolean inAdvance = false;
        boolean sessionLimitApplied = false;
        boolean advanceLockBoundApplied = false;
        boolean advanceLockBoundRestored = false;
        // N-2 (r3): the connection failed while the bound was being set; the connection is evicted.
        boolean advanceLockBoundConnectionFailed = false;
        // R-10 (r9): the same for the session limit; the connection is evicted too.
        boolean sessionLimitConnectionFailed = false;
        // N-1 (r4): the end of the bound right after the advance failed; it is never retried (see the finally).
        boolean advanceLockBoundEndFailed = false;
        boolean skipConnectionCleanup = false;
        Throwable primaryFailure = null;
        PacketLimitTransportEvidence probeTransport = rows.size() > 1 && multiRowLogInsert()
                ? new PacketLimitTransportEvidence() : null;
        // R8 (items 2, 3, 5a): a writer unit on a storage with session identity keeps an uncertain attempt's state
        // (its identity read at borrow, the unclosed lease, the ids and end rows as sent) for the resolver.
        boolean identityPath = advance == null && supportsSessionIdentity();
        SessionIdentity attemptIdentity = SessionIdentity.UNKNOWN;
        Connection physicalKey = null;
        long[] sentIds = null;
        RowRefs sentRefs = null;

        try {
            mutation = beginMutation(MutationKind.AUDIT, writerShutdownDeadlineNanos);
            owner = dataSource;
            connection = abortBeforeWriteOwnerEviction() ? connection(owner) : soundSqliteConnection(owner);
            mutation.enterNative();
            activeWriteConnection = connection;
            Connection writeConnection = connection;
            NameStatements seam = new NameStatements() {
                @Override
                public void register(PreparedStatement statement) throws SQLException {
                    if (forceWriterStop) activeWriteOperation.cancel();
                    activeWriteOperation.register(statement, writeConnection);
                }

                @Override
                public void clear(PreparedStatement statement) {
                    activeWriteOperation.clear(statement);
                }
            };
            // R8 item 3 (M1): the attempt's identity right after its borrow, before its first statement, in
            // auto-commit mode; never read from the lease after a failure. Spool units keep their position CAS.
            if (advance == null) {
                attemptIdentity = captureSessionIdentity(connection, seam, SESSION_IDENTITY_TIMEOUT_SECONDS);
                physicalKey = recordLiveSessionIdentity(connection, attemptIdentity);
                if (attemptIdentity == null) attemptIdentity = SessionIdentity.UNKNOWN;
            }
            // Ids addendum B.2: the names step commits on its own, in auto-commit mode, before the row transaction;
            // a failure here leaves the transaction state untouched (no row was sent), so it is retry-safe.
            Map<String, Long> nameIds = keys.isEmpty() || !hasThingKeys(keys) ? Map.of()
                    : resolveNameIds(connection, distinctKeys(keys), seam, writeQueryTimeoutSeconds());
            // DB size A: the list step, committed on its own the same way, right after the names step.
            RowRefs refs = rows.isEmpty() ? null : resolveRowRefs(connection, rows, seam, writeQueryTimeoutSeconds());
            sentRefs = refs;
            afterWriteListStep();
            // From here the connection's transaction state may have changed.
            transactionStarted = true;
            connection.setAutoCommit(false);
            // The switch is confirmed only once the driver call returned (writer-01 2.2 step 1).
            autoCommitOff = true;
            if (advance != null) {
                // M-2 (design-02 6.4 step 1): a session limit around spool transactions only.
                if (!spoolSessionLimitRefused) {
                    try {
                        spoolApplySessionLimit(connection);
                        sessionLimitApplied = true;
                    } catch (SQLException refused) {
                        // R-10 (r9): as for the lock bound (N-2), a connection failure is an outage, not a refusal:
                        // the connection is evicted and the unit retried with the limit.
                        if (isSpoolBoundConnectionFailure(connection, refused)) {
                            sessionLimitConnectionFailed = true;
                            throw new SpoolSessionLimitConnectionFailed(refused);
                        }
                        throw new SpoolSessionLimitRefused(refused);
                    }
                }
                inAdvance = true;
                // MAJOR-4 (r2): at most 2 s on the position row's lock; refused once, the spool runs without it.
                if (!spoolAdvanceLockBoundRefused) {
                    try {
                        spoolApplyAdvanceLockBound(connection);
                        advanceLockBoundApplied = true;
                    } catch (SQLException refused) {
                        // N-2 (r3): a connection failure is an outage, not a refusal: the connection is evicted and
                        // the unit retried with the bound. Only a refusal by the database drops it for the run.
                        if (isSpoolBoundConnectionFailure(connection, refused)) {
                            advanceLockBoundConnectionFailed = true;
                            throw new SpoolAdvanceLockBoundConnectionFailed(refused);
                        }
                        throw new SpoolAdvanceLockBoundRefused(refused);
                    }
                }
                PreparedStatement advanceStatement = connection.prepareStatement(SpoolPosition.ADVANCE_SQL);
                try (advanceStatement) {
                    if (forceWriterStop) activeWriteOperation.cancel();
                    activeWriteOperation.register(advanceStatement, connection);
                    advanceStatement.setQueryTimeout(writeQueryTimeoutSeconds());
                    SpoolPosition.bindAdvance(advanceStatement, advance.component(), advance.from(), advance.to(),
                            System.currentTimeMillis());
                    if (advanceStatement.executeUpdate() != 1) throw new SpoolZeroRowAdvance();
                } finally {
                    activeWriteOperation.clear(advanceStatement);
                }
                if (advanceLockBoundApplied) {
                    advanceLockBoundRestored = spoolEndAdvanceLockBound(connection);
                    advanceLockBoundEndFailed = !advanceLockBoundRestored;
                }
                inAdvance = false;
            }
            if (!batch.isEmpty()) {
            int queryTimeoutSeconds = writeQueryTimeoutSeconds();
            // Every row of every group, in admission order: one transaction holds whole groups only. The seam
            // registers each log INSERT statement for cancellation (after the force-stop check), as before.
            long[] ids = insertLogRowParts(connection, rows, refs, seam, activeWriteOperation::diagnosticExecution,
                    queryTimeoutSeconds, probeTransport);
            sentIds = ids;
            if (hasThingKeys(keys)) {
                insertThingKeys(connection, rows, keys, nameIds, ids, seam, queryTimeoutSeconds);
            }
            }

            if (advance != null) SpoolKillPoint.reach(SpoolKillPoint.REPLAY_TRANSACTION);
            commitStarted = true;
            beforeWriteCommit(advance != null);
            connection.commit();
            // R-16 (r9): tests only; a failure here is a commit that landed but reported a failure (in doubt).
            afterWriteCommit(advance != null);
            committed = true;
            // Commit confirmation must survive later cleanup/diagnostic failure.
            // Retire the batch here so terminal draining cannot resolve it twice.
            if (advance == null) resolvePending(batch, WriteResolution.WRITTEN);
        } catch (SQLException | RuntimeException | Error failure) {
            primaryFailure = failure;
            boolean retrySafe = !transactionStarted;
            Throwable rollbackFailure = null;
            // R8: the attempt may have left an open transaction or committed rows behind (failed switch, failed
            // rollback, or a commit whose outcome is unknown).
            boolean uncertainOutcome = false;
            boolean leaseMayHoldSlot = false;
            // pg9592: the server itself ended the session at COMMIT; R8's lookup settles the unit.
            boolean sessionEnded = false;
            if (transactionStarted && !commitStarted) {
                if (autoCommitOff) {
                    try {
                        connection.rollback();
                        retrySafe = true;
                    } catch (SQLException | RuntimeException | Error cleanupFailure) {
                        rollbackFailure = cleanupFailure;
                        primaryFailure = writeCleanupFailure(primaryFailure, cleanupFailure);
                    }
                }
                if (!retrySafe) {
                    uncertainOutcome = true;
                    if (identityPath) {
                        // R8 item 2 [F8] and 5g: not retry-safe whatever the discard gives; abort, then a best-effort
                        // eviction, as hygiene only. No logical close before a gone-proof.
                        skipConnectionCleanup = true;
                        LeaseDiscard discard = discardWriteLease(connection, primaryFailure, true);
                        primaryFailure = discard.failure();
                        leaseMayHoldSlot = discard.mayHoldSlot();
                    } else {
                        // C2: the landed proof by discard (failed switch, failed rollback); the finally still closes
                        // the connection as landed.
                        retrySafe = discardUncertainWriteConnection(connection,
                                uncertainDiscardFailure(primaryFailure, rollbackFailure));
                    }
                }
            } else if (commitStarted && !committed) {
                // The commit may have reached the database. Do not send another transaction command or retry it.
                uncertainOutcome = true;
                if (identityPath) {
                    // R8 5g: no rollback and no abort while the session can still be identified (the resolver ends
                    // it); with an unknown identity there is no resolver, so the session is aborted at once.
                    skipConnectionCleanup = true;
                    LeaseDiscard discard = discardWriteLease(connection, primaryFailure, !attemptIdentity.isKnown());
                    primaryFailure = discard.failure();
                    leaseMayHoldSlot = discard.mayHoldSlot();
                } else if (advance == null && failure instanceof SQLException commitFailure
                        && UncertainAttempt.completeSnapshot(rows, sentIds, sentRefs)
                        && commitFailureEndedSession(commitFailure)) {
                    // pg9592: the server ended the session itself, so no statement is sent on it; the unit is in
                    // doubt until R8's lookup on a fresh connection settles it. An incomplete snapshot keeps C2.
                    sessionEnded = true;
                } else if (!abortBeforeWriteOwnerEviction() && !restartedTransaction(connection)) {
                    // SQLite only, and only when it couldn't be mended: never lent again. The batch is still never sent
                    // again (retrySafe stays false); a spool unit is settled by the re-read of its position, as before.
                    discardUncertainWriteConnection(connection, uncertainDiscardFailure(primaryFailure, null));
                }
                // C2: otherwise as landed, no discard; the finally closes the connection.
            }
            boolean resolverCase = (identityPath || sessionEnded) && uncertainOutcome;
            boolean packetTransport = !commitStarted && probeTransport != null
                    && primaryFailure instanceof SQLException && probeTransport.failure == primaryFailure;
            UncertainAttempt uncertain = null;
            if (resolverCase) {
                uncertain = UncertainAttempt.of(sessionEnded ? SessionIdentity.UNKNOWN : attemptIdentity,
                        sessionEnded ? null : physicalKey, connection, leaseMayHoldSlot, commitStarted, rows, sentIds,
                        sentRefs, sessionEnded);
                // R8 5b step 1 [F9]: set here too, so an unchecked failure that ends the writer still resolves the
                // active unit IN_DOUBT (with its id range), never SHUTDOWN_LOST.
                activeUnitInDoubt = true;
                activeUnitUncertain = uncertain;
                // pg9592: a session-ended lease is closed by the finally as landed, never left unclosed.
                if (!sessionEnded && !attemptIdentity.isKnown()) leaveUnidentifiedLease(leaseMayHoldSlot, commitStarted);
            }
            if (primaryFailure instanceof SQLException sqlFailure) {
                // An outage in a failed rollback can classify an otherwise retry-safe write failure (fix-03 A). R8 5b
                // step 5 [F1]: on identity storages whatever the retry-safety, so the outage is still recognized after
                // a gone-proof; C2 storages keep the landed retrySafe term.
                SQLException connectionLostBy = (retrySafe || resolverCase)
                        && rollbackFailure instanceof SQLException rollbackSql
                        && EventTrailDiagnostics.isConnectionOutage(rollbackSql) ? rollbackSql : null;
                // SQLite only: as long as the switch to a transaction isn't confirmed, the new names of this attempt may
                // stand in an older open transaction. They go with it, and SQLite gives their numbers to the next names.
                if (!autoCommitOff && !abortBeforeWriteOwnerEviction() || isConnectionFailure(sqlFailure)
                        || connectionLostBy != null || (packetTransport && probeTransport.outage)) forgetCachedIds();
                // The pool's closed delegate describes the borrowed lease before finally closes it.
                // It cannot establish transaction absence or change the resolver's decision.
                boolean closedHikariLease = identityPath && !transactionStarted && !commitStarted && retrySafe
                        && !resolverCase && sqlFailure == failure && isClosedHikariLease(connection, sqlFailure);
                // Keep the transport evidence when resolver proof can still establish retry-safety.
                BatchWriteFailure batchFailure = new BatchWriteFailure(sqlFailure, retrySafe, connectionLostBy,
                        commitStarted, inAdvance, (retrySafe || resolverCase) && packetTransport, closedHikariLease);
                batchFailure.uncertain = uncertain;
                throw batchFailure;
            }
            if (primaryFailure instanceof RuntimeException unchecked) throw unchecked;
            throw (Error) primaryFailure;
        } finally {
            activeWriteConnection = null;
            Throwable cleanupPrimary = primaryFailure;
            try {
                if (connection != null && !skipConnectionCleanup) {
                    try {
                        // Preserve the existing session-setting handling on a usable connection.
                        String keptSetting = null;
                        if (sessionLimitApplied && !spoolRestoreSessionLimit(connection)) {
                            keptSetting = "session time limit";
                        }
                        if (advanceLockBoundApplied && !advanceLockBoundRestored
                                && (advanceLockBoundEndFailed || !spoolRestoreAdvanceLockBound(connection))) {
                            keptSetting = keptSetting == null ? "short lock wait for the spool position"
                                    : "short lock wait for the spool position and session time limit";
                        }
                        if (keptSetting != null) {
                            skipConnectionCleanup = evictAfterFailedSpoolRestore(connection, keptSetting, committed);
                        }
                        if (!skipConnectionCleanup && (advanceLockBoundConnectionFailed || sessionLimitConnectionFailed)) {
                            try { evictFromPool(connection); }
                            catch (SQLException | RuntimeException ignored) { /* closed below */ }
                        }
                    } catch (RuntimeException | Error cleanupFailure) {
                        cleanupPrimary = writeCleanupFailure(cleanupPrimary, cleanupFailure);
                        skipConnectionCleanup = true;
                        cleanupPrimary = discardWriteLease(connection, cleanupPrimary, false).failure();
                    }
                    if (!skipConnectionCleanup) {
                        try {
                            connection.close();
                        } catch (SQLException closeFailure) {
                            if (cleanupPrimary != null) {
                                addWriteCleanupSuppressed(cleanupPrimary, closeFailure);
                            } else if (committed) {
                                LOGGER.warn("EventTrail write committed, but its {} connection did not close cleanly ({}).",
                                        getBackendName(), EventTrailDiagnostics.safeFailureSummary(closeFailure));
                            }
                        } catch (RuntimeException | Error closeFailure) {
                            cleanupPrimary = writeCleanupFailure(cleanupPrimary, closeFailure);
                        }
                    }
                }
            } finally {
                if (mutation != null) {
                    try {
                        mutation.close();
                    } catch (RuntimeException | Error releaseFailure) {
                        cleanupPrimary = writeCleanupFailure(cleanupPrimary, releaseFailure);
                    }
                }
            }
            if (cleanupPrimary != primaryFailure) {
                if (cleanupPrimary instanceof RuntimeException unchecked) throw unchecked;
                if (cleanupPrimary instanceof Error error) throw error;
            }
        }
    }

    /**
     * SQLite only: a connection for a save, on which no transaction is open. An earlier use can leave one open while the
     * driver says auto-commit (a search whose time limit runs out in its last step), or the other way round. Such a
     * connection leaves the pool, and another one is borrowed in the same attempt, three at most, as many as the pool
     * holds. Nothing has been sent by then, so after the third the attempt fails as one that is simply made again.
     */
    private Connection soundSqliteConnection(HikariDataSource owner) throws SQLException {
        SQLException unsound = null;
        for (int loan = 1; loan <= 3; loan++) {
            Connection connection = connection(owner);
            boolean sound = false;
            try {
                sound = soundForSave(connection);
                if (sound) return connection;
            } finally {
                if (!sound) {
                    unsound = new SQLTransientException("EventTrail was lent a SQLite connection that isn't between two "
                            + "transactions", "ETTXO");
                    // Once it has left the pool, a logical close could only fail.
                    if (!discardUncertainWriteConnection(connection, unsound)) {
                        try {
                            connection.close();
                        } catch (SQLException | RuntimeException closeFailure) {
                            addSuppressedFailure(unsound, closeFailure);
                        }
                    }
                }
            }
        }
        throw unsound;
    }

    /**
     * SQLite takes a BEGIN exactly when no transaction is open; neither statement touches the file or takes a lock.
     * executeUpdate, not execute: only that hands the text straight to SQLite. After execute the driver would send a BEGIN
     * and a COMMIT of its own, and those are what can leave a transaction open. The driver's auto-commit stays as it was.
     */
    boolean soundForSave(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            if (!connection.getAutoCommit()) return false;
            statement.executeUpdate("BEGIN");
            statement.executeUpdate("ROLLBACK");
            return true;
        } catch (SQLException | RuntimeException refused) {
            return false;
        }
    }

    /**
     * SQLite only, after a COMMIT that failed. With a full disk or a disk error SQLite has rolled back by itself, but the
     * driver keeps auto-commit off with no transaction open. The pool's rollback would be refused, and the next save on
     * that connection would store every row by itself. So SQLite and the driver are brought back in step: whatever is
     * still open ends (after BUSY), and one new transaction without any lock begins, which the pool then rolls back as
     * always. Only the BEGIN proves it: SQLite takes it exactly when no transaction is open. False: not proven.
     */
    private static boolean restartedTransaction(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            try {
                statement.execute("ROLLBACK");
            } catch (SQLException nothingOpen) {
                // Usual here. If it was refused for another reason, the BEGIN is refused, too.
            }
            statement.execute("BEGIN");
            return true;
        } catch (SQLException | RuntimeException refused) {
            return false;
        }
    }

    /**
     * Discards a write connection whose transaction state is uncertain (failed switch to transaction mode or
     * failed rollback) and returns true only when it is proven never to be lent again, so the uncommitted batch
     * can be retried without risking a later commit of the failed attempt (writer-01 2.2 step 3). Never throws:
     * it runs inside the writer's {@code catch (SQLException)}, where an escaping RuntimeException would replace
     * the batch failure and end the writer. Every failure it meets is suppressed on {@code failure}; any outcome
     * other than a proven discard returns false (fail closed: dropped, never retried). R8 (item 2): on a storage
     * with {@link #supportsSessionIdentity()} the writer runs this as hygiene only; its result is never the proof.
     */
    protected boolean discardUncertainWriteConnection(Connection connection, SQLException failure) {
        return discardUncertainConnection(connection, failure, false);
    }

    private boolean discardUncertainConnection(Connection connection, Throwable failure, boolean retainCleanupErrors) {
        if (connection == null) return true;
        try {
            if (takesPoolBranch(connection)) {
                // A HikariCP proxy: close() is only a logical return, so the guarantee is eviction. The abort is
                // best effort (ends a live server session at once) and its outcome is not part of the proof.
                try {
                    connection.abort(Runnable::run);
                } catch (SQLException | RuntimeException abortFailure) {
                    addSuppressedFailure(failure, abortFailure);
                } catch (Error abortFailure) {
                    if (!retainCleanupErrors) throw abortFailure;
                    addSuppressedFailure(failure, abortFailure);
                }
                try {
                    evictFromPool(connection);
                    return true;
                } catch (SQLException | RuntimeException evictFailure) {
                    addSuppressedFailure(failure, evictFailure);
                    return false;
                }
            }
            // A connection that is not pooled by HikariCP (unit fixtures on a direct subclass): proven only by a
            // verified physical close.
            ConnectionAbortResult result = abortConnectionFailSafe(connection);
            if (!result.closed() && result.failure() != null) addSuppressedFailure(failure, result.failure());
            return result.closed();
        } catch (RuntimeException unexpected) {
            addSuppressedFailure(failure, unexpected);
            return false;
        } catch (Error cleanupError) {
            if (!retainCleanupErrors) throw cleanupError;
            addSuppressedFailure(failure, cleanupError);
            return false;
        }
    }

    /**
     * G2 for a retention batch: {@code connection} may still hold an open delete transaction (a failed rollback) or
     * an unknown auto-commit mode (a failed restore), so it is never logically closed; it goes through the backend's
     * {@link #discardUncertainWriteConnection} (SQLite: eviction under the native scope; MySQL and PostgreSQL:
     * abort, then eviction). The SQLException handed to it is {@code failure} when it is one, else
     * {@code cleanupFailure} when that is one, else a new one with {@code unconfirmedMessage}, suppressed on
     * {@code failure}. When the discard is not confirmed, one ERROR line; the pass still ends as its failure says.
     */
    private void discardUncertainRetentionConnection(Connection connection, Throwable failure, Throwable cleanupFailure,
                                                     String unconfirmedMessage, String notDiscardedLog) {
        SQLException sqlFailure;
        if (failure instanceof SQLException batchSql) {
            sqlFailure = batchSql;
        } else if (cleanupFailure instanceof SQLException cleanupSql) {
            sqlFailure = cleanupSql;
        } else {
            sqlFailure = new SQLException(unconfirmedMessage);
            addSuppressedFailure(failure, sqlFailure);
        }
        boolean discarded;
        try {
            discarded = discardUncertainWriteConnection(connection, sqlFailure);
        } catch (Error discardError) {
            // The generic discard lets an Error escape; the batch failure stays visible on it.
            addSuppressedFailure(discardError, failure);
            throw discardError;
        }
        if (!discarded) LOGGER.error(notDiscardedLog, EventTrailDiagnostics.safeFailureSummary(failure));
    }

    /** SQLite delegates physical retirement to its owner without issuing inline abort. */
    protected boolean abortBeforeWriteOwnerEviction() {
        return true;
    }

    /**
     * R8 5g and item 8: the cleanup of an uncertain lease (failed switch, failed rollback, or a commit whose outcome
     * is unknown). Aborts it first when {@code abortFirst}, then asks the pool once to evict it when it is a pool
     * lease. It is never closed logically here and never sent a statement. Neither step is ever proof of anything.
     * Every cleanup failure is merged onto {@code failure} ({@link #writeCleanupFailure}): a VirtualMachineError is
     * promoted with the earlier failures kept on it, anything else is suppressed on the primary failure.
     */
    private LeaseDiscard discardWriteLease(Connection connection, Throwable failure, boolean abortFirst) {
        List<Throwable> cleanupFailures = new ArrayList<>(3);
        if (abortFirst) {
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException | Error abortFailure) {
                cleanupFailures.add(abortFailure);
            }
        }
        boolean pooled = false;
        try {
            pooled = takesPoolBranch(connection);
        } catch (RuntimeException | Error branchFailure) {
            cleanupFailures.add(branchFailure);
        }
        boolean removed = false;
        if (pooled) {
            try {
                evictFromPool(connection);
                removed = true;
            } catch (SQLException | RuntimeException | Error evictFailure) {
                cleanupFailures.add(evictFailure);
            }
        }
        for (Throwable cleanupFailure : cleanupFailures) {
            failure = writeCleanupFailure(failure, cleanupFailure);
        }
        return new LeaseDiscard(failure, pooled, removed);
    }

    /**
     * The outcome of {@link #discardWriteLease}: the (possibly promoted) primary failure, whether the lease was a
     * pool lease, and whether its eviction returned. A pool lease whose eviction threw may still hold a slot (5g).
     */
    private record LeaseDiscard(Throwable failure, boolean pooled, boolean evicted) {
        boolean mayHoldSlot() {
            return pooled && !evicted;
        }
    }

    // ------------------------------------------------------------------ R8: in-doubt writer batches (G1-G3)

    /**
     * R8 item 3 [R8-8] [R8-9]: the one capture statement. Every value comes from one statement start; it binds no
     * parameter, and its only literal is the variable name. Columns: id, server uuid, user, uptime seconds, boot
     * seconds (computed on the server).
     */
    static final String SESSION_IDENTITY_SQL = "SELECT CONNECTION_ID(), @@GLOBAL.server_uuid, CURRENT_USER(), "
            + "CAST(VARIABLE_VALUE AS UNSIGNED), UNIX_TIMESTAMP() - CAST(VARIABLE_VALUE AS UNSIGNED) "
            + "FROM performance_schema.global_status WHERE VARIABLE_NAME = 'Uptime'";
    /** R8 item 3: the capture's query timeout, in seconds. */
    static final int SESSION_IDENTITY_TIMEOUT_SECONDS = 5;
    private static final java.util.regex.Pattern SERVER_UUID = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** MySQL ER_NO_SUCH_THREAD: the KILL found no such session (gone). */
    private static final int ER_NO_SUCH_THREAD = 1094;
    /** MySQL ER_KILL_DENIED_ERROR: not the owner (never a proof). */
    private static final int ER_KILL_DENIED = 1095;
    /** R8 item 4 step 3: the process-list reads after a KILL that returned, 100 ms apart. */
    private static final int KILL_FOLLOW_UP_READS = 10;
    private static final long KILL_FOLLOW_UP_PAUSE_MILLIS = 100L;
    /** R8 decision 7: resolver time per writer pass (a try started before it ends is completed). */
    private static final long RESOLVER_PASS_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** R8 item 4 step 4: ids per lookup statement. */
    private static final int LOOKUP_IDS_PER_STATEMENT = 500;

    /** R8 5c/5d seams (package-private so a same-package test can shrink them on a final storage class). */
    volatile long parkedTrySpacingNanosSetting = TimeUnit.SECONDS.toNanos(5);
    volatile long inDoubtBudgetNanosSetting = TimeUnit.SECONDS.toNanos(60);

    /** R8 5c: the least time between two proof tries of one parked unit. */
    long parkedTrySpacingNanos() {
        return parkedTrySpacingNanosSetting;
    }

    /** R8 5d: resolver time, counted only while the database answers, after which a unit is held as in doubt. */
    long inDoubtBudgetNanos() {
        return inDoubtBudgetNanosSetting;
    }

    /**
     * R8 item 2 [F8]: true when this storage can identify a writer attempt's server session, so an uncertain
     * attempt is resolved by a gone-proof (KILL, then gone) and a lookup instead of by eviction. Separate from a
     * capture that returned UNKNOWN, which never changes it. False by default (C2: landed paths).
     */
    protected boolean supportsSessionIdentity() {
        return false;
    }

    /**
     * pg9592: true only when {@code failure}, thrown at a writer unit's COMMIT, carries the database server's own
     * statement that it ended the attempt's session (PostgreSQL: a server FATAL 57P01 or 57P02), so no transaction of
     * that session can commit later. The unit is then settled by R8's lookup on a fresh connection instead of a
     * gone-proof. Never a clean retry by itself. False by default (the landed paths, MySQL and SQLite included).
     */
    protected boolean commitFailureEndedSession(SQLException failure) {
        return false;
    }

    /**
     * pg9592 MF-1: an expression read in the same statement as each lookup count, on the node that answered it, that
     * is true when that node is a standby still in recovery (PostgreSQL: {@code pg_is_in_recovery()}). A standby's
     * count can lag the primary, so true, NULL or any error there is no proof: the unit parks and is never resent.
     * Null by default: no column is added and the lookup SQL of MySQL and SQLite is unchanged.
     */
    protected String lookupRecoveryExpression() {
        return null;
    }

    /**
     * R8 item 3 hook: the server session behind {@code connection}, read right after its borrow, in auto-commit
     * mode, before its first statement. The default returns UNKNOWN and runs no statement. An override never
     * throws for a SQLException or RuntimeException (UNKNOWN instead); {@code seam} registers the statement for
     * cancellation.
     */
    protected SessionIdentity captureSessionIdentity(Connection connection, NameStatements seam, int timeoutSeconds) {
        return SessionIdentity.UNKNOWN;
    }

    /**
     * R8 item 3: runs {@link #SESSION_IDENTITY_SQL} and validates it ([R8-8]: exactly one row; id &gt; 0; a server
     * uuid in 8-4-4-4-12 hex form; a non-empty user; uptime &gt;= 0 and boot &gt; 0). Anything else, and every
     * SQLException or RuntimeException, gives UNKNOWN; an Error propagates as from any other statement. The
     * statement and its result set close in try-with-resources. The returned identity holds
     * {@code System.nanoTime()} taken when the statement returned.
     */
    protected final SessionIdentity readSessionIdentity(Connection connection, NameStatements seam, int timeoutSeconds) {
        if (connection == null || timeoutSeconds < 1) return SessionIdentity.UNKNOWN;
        try (PreparedStatement statement = connection.prepareStatement(SESSION_IDENTITY_SQL)) {
            try {
                if (seam != null) seam.register(statement);
                statement.setQueryTimeout(timeoutSeconds);
                try (ResultSet result = statement.executeQuery()) {
                    long returned = System.nanoTime();
                    if (!result.next()) return SessionIdentity.UNKNOWN;
                    long id = result.getLong(1);
                    if (result.wasNull()) return SessionIdentity.UNKNOWN;
                    String uuid = result.getString(2);
                    String user = result.getString(3);
                    long uptime = result.getLong(4);
                    if (result.wasNull()) return SessionIdentity.UNKNOWN;
                    long boot = result.getLong(5);
                    if (result.wasNull()) return SessionIdentity.UNKNOWN;
                    if (result.next()) return SessionIdentity.UNKNOWN;
                    if (id <= 0L || uuid == null || !SERVER_UUID.matcher(uuid).matches()
                            || user == null || user.isEmpty() || uptime < 0L || boot <= 0L) {
                        return SessionIdentity.UNKNOWN;
                    }
                    return new SessionIdentity(id, uuid.toLowerCase(Locale.ROOT), user, uptime, boot, returned);
                }
            } finally {
                if (seam != null) seam.clear(statement);
            }
        } catch (SQLException | RuntimeException unavailable) {
            return SessionIdentity.UNKNOWN;
        }
    }

    /**
     * R8 item 3: records a known identity in the live map under the physical connection, taken now while the
     * lease is healthy; returns that physical key, or null when the identity is unknown or the unwrap failed.
     */
    private Connection recordLiveSessionIdentity(Connection connection, SessionIdentity identity) {
        if (connection == null || identity == null || !identity.isKnown()) return null;
        Connection physical;
        try {
            physical = connection.unwrap(Connection.class);
        } catch (SQLException | RuntimeException unwrapFailure) {
            return null;
        }
        if (physical == null) return null;
        liveSessionIdentities.put(physical, identity);
        return physical;
    }

    /**
     * R8 item 3: a server session as read by {@link #SESSION_IDENTITY_SQL}, with the writer's monotonic time when
     * the statement returned. {@link #UNKNOWN} when no valid identity was read.
     */
    protected record SessionIdentity(long connectionId, String serverUuid, String user, long uptimeSeconds,
                                     long bootSeconds, long capturedNanos) {
        public static final SessionIdentity UNKNOWN = new SessionIdentity(0L, null, null, -1L, 0L, 0L);

        public boolean isKnown() {
            return connectionId > 0L && serverUuid != null && user != null;
        }
    }

    /** R8 [F7]: one end row of a unit as sent (its id, then the values the lookup compares). */
    private record SentRow(long id, long server, long timestamp, long actionRef, int x, int y, int z) {}

    /**
     * R8 5a: what an uncertain writer attempt left for the resolver: its identity read at borrow, the physical key
     * captured with it, the unclosed lease, the ids if INSERT ids came back, the two end rows as sent, and the time
     * range of its rows.
     */
    private static final class UncertainAttempt {
        private final SessionIdentity identity;
        private final Connection physicalKey;
        private final Connection lease;
        private final boolean leaseMayHoldSlot;
        private final boolean commitSent;
        private final long[] ids;
        private final SentRow first;
        private final SentRow last;
        private final long minTimestamp;
        private final long maxTimestamp;
        /**
         * pg9592: the server ended the session at COMMIT (its own FATAL), so the session is gone without a gone-proof
         * and only the lookup runs; no identity, and the lease was closed by the writer's finally as landed.
         */
        private final boolean sessionEnded;
        private boolean leaseClosed;

        private UncertainAttempt(SessionIdentity identity, Connection physicalKey, Connection lease,
                                 boolean leaseMayHoldSlot, boolean commitSent, long[] ids, SentRow first, SentRow last,
                                 long minTimestamp, long maxTimestamp, boolean sessionEnded) {
            this.identity = identity;
            this.physicalKey = physicalKey;
            this.lease = lease;
            this.leaseMayHoldSlot = leaseMayHoldSlot;
            this.commitSent = commitSent;
            this.ids = ids;
            this.first = first;
            this.last = last;
            this.minTimestamp = minTimestamp;
            this.maxTimestamp = maxTimestamp;
            this.sessionEnded = sessionEnded;
            this.leaseClosed = sessionEnded;
        }

        /** R8 5a: the sent ids and row refs are complete for {@code rows}, so the lookup can use them. */
        private static boolean completeSnapshot(List<SchemaV1Row> rows, long[] ids, RowRefs refs) {
            return ids != null && refs != null && ids.length == rows.size() && !rows.isEmpty()
                    && refs.action().length == rows.size();
        }

        private static UncertainAttempt of(SessionIdentity identity, Connection physicalKey, Connection lease,
                                           boolean leaseMayHoldSlot, boolean commitSent, List<SchemaV1Row> rows,
                                           long[] ids, RowRefs refs, boolean sessionEnded) {
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (SchemaV1Row row : rows) {
                min = Math.min(min, row.timestamp());
                max = Math.max(max, row.timestamp());
            }
            if (rows.isEmpty()) {
                min = 0L;
                max = 0L;
            }
            long[] sent = null;
            SentRow first = null;
            SentRow last = null;
            if (completeSnapshot(rows, ids, refs)) {
                sent = ids.clone();
                int end = rows.size() - 1;
                first = new SentRow(sent[0], refs.server(), rows.get(0).timestamp(), refs.action()[0],
                        rows.get(0).x(), rows.get(0).y(), rows.get(0).z());
                last = new SentRow(sent[end], refs.server(), rows.get(end).timestamp(), refs.action()[end],
                        rows.get(end).x(), rows.get(end).y(), rows.get(end).z());
            }
            return new UncertainAttempt(identity == null ? SessionIdentity.UNKNOWN : identity, physicalKey, lease,
                    leaseMayHoldSlot, commitSent, sent, first, last, min, max, sessionEnded);
        }

        /** Item 7: the rows, the id range or "no ids", and the time range. */
        private String detail(int rows) {
            long firstId = Long.MAX_VALUE;
            long lastId = Long.MIN_VALUE;
            if (ids != null) {
                for (long id : ids) {
                    firstId = Math.min(firstId, id);
                    lastId = Math.max(lastId, id);
                }
            }
            return rows + (rows == 1 ? " entry, " : " entries, ")
                    + (ids == null || ids.length == 0 ? "no ids" : "ids " + firstId + "-" + lastId)
                    + ", times " + minTimestamp + "-" + maxTimestamp;
        }
    }

    /** R8 5a: a unit set aside without a gone-proof; owned by the writer thread. */
    private static final class ParkedUnit {
        private final List<PendingGroup> groups;
        private final int rows;
        private final UncertainAttempt attempt;
        private final DropReason reason;
        private long lastTryNanos;
        /** 5d: the reference point of the next charge (parking, or the unit's last try). */
        private long chargeFromNanos;
        private long budgetUsedNanos;
        private boolean reported;
        /** 5g: past the lease limit; the writer takes no new unit while one is held. */
        private boolean held;
        /** A gone-proof was found (a partial lookup left it parked): later tries only look up. */
        private boolean goneProven;
        /** N3: proven gone and absent, waiting for its turn as the pass's active unit (no new try). */
        private boolean provenAbsent;

        private ParkedUnit(List<PendingGroup> groups, int rows, UncertainAttempt attempt, DropReason reason,
                           long now) {
            this.groups = groups;
            this.rows = rows;
            this.attempt = attempt;
            this.reason = reason;
            this.lastTryNanos = now;
            this.chargeFromNanos = now;
        }
    }

    /** R8 item 4: how one proof try ended. */
    private enum ProofOutcome { NO_PROOF, GONE_PRESENT, GONE_ABSENT }

    /**
     * R8 item 4: one proof try. {@code reached}: false when the borrow, the resolver's own capture or a later
     * statement met an 08xxx state or a timeout, or a stop came between steps (5c ends the pass's tries and 5d
     * charges nothing); {@code gone}: the old session was proven gone (also when the lookup was partial).
     */
    private record ProofTry(ProofOutcome outcome, boolean reached, boolean gone) {
        private static final ProofTry NOT_REACHED = new ProofTry(ProofOutcome.NO_PROOF, false, false);
        private static final ProofTry NO_PROOF = new ProofTry(ProofOutcome.NO_PROOF, true, false);
    }

    /** The resolver's work on its borrow, after its own capture succeeded. Never throws a checked exception. */
    private interface ResolverWork {
        void run(Connection connection, SessionIdentity own, NameStatements seam);
    }

    /**
     * R8 item 4 "Stop and cancel" [F3]: one resolver borrow from the same pool on the writer thread, in auto-commit,
     * as {@link #rereadSpoolPosition}: its own MutationScope, {@code activeWriteConnection} set and cleared, each
     * statement registered after the forceWriterStop check that cancels. Step 1: the resolver's own identity,
     * captured now, never cached. Returns false when the try did not reach the database (the borrow or that capture
     * failed, or no time was left).
     */
    private boolean withResolverConnection(ResolverWork work) {
        if (forceWriterStop || resolverTimeoutSeconds() < 1) return false;
        MutationScope mutation = null;
        Connection connection = null;
        try {
            mutation = beginMutation(MutationKind.AUDIT, writerShutdownDeadlineNanos);
            connection = connection();
            mutation.enterNative();
            activeWriteConnection = connection;
            Connection resolverConnection = connection;
            NameStatements seam = new NameStatements() {
                @Override
                public void register(PreparedStatement statement) throws SQLException {
                    if (forceWriterStop) activeWriteOperation.cancel();
                    activeWriteOperation.register(statement, resolverConnection);
                }

                @Override
                public void clear(PreparedStatement statement) {
                    activeWriteOperation.clear(statement);
                }
            };
            int timeoutSeconds = resolverTimeoutSeconds();
            if (timeoutSeconds < 1 || forceWriterStop) return false;
            // pg9592: a storage without session identity (PostgreSQL) runs no capture; its only resolver work is the
            // lookup of a session-ended attempt (proofTry gives NO_PROOF for any other attempt).
            SessionIdentity own = SessionIdentity.UNKNOWN;
            if (supportsSessionIdentity()) {
                own = captureSessionIdentity(connection, seam, timeoutSeconds);
                if (own == null || !own.isKnown()) return false;
                recordLiveSessionIdentity(connection, own);
            }
            work.run(connection, own, seam);
            return true;
        } catch (SQLException | RuntimeException unavailable) {
            return false;
        } finally {
            activeWriteConnection = null;
            if (connection != null) {
                try { connection.close(); } catch (SQLException | RuntimeException ignored) { /* pool-owned */ }
            }
            if (mutation != null) mutation.close();
        }
    }

    /** R8 item 4: min(5 s, the whole seconds left to the shutdown deadline); below 1 no statement starts. */
    private int resolverTimeoutSeconds() {
        if (!writeShutdownRequested) return SESSION_IDENTITY_TIMEOUT_SECONDS;
        long left = writerShutdownDeadlineNanos - System.nanoTime();
        if (left <= 0L) return 0;
        return (int) Math.min(SESSION_IDENTITY_TIMEOUT_SECONDS, TimeUnit.NANOSECONDS.toSeconds(left));
    }

    /** R8 item 4: the forceWriterStop and deadline check between steps; when either holds, no proof. */
    private boolean resolverMustStop() {
        return forceWriterStop || shutdownDeadlineExpired();
    }

    /** R8 5b step 3: the immediate proof try on its own resolver borrow. */
    private ProofTry immediateProofTry(UncertainAttempt attempt) {
        ProofTry[] result = {ProofTry.NOT_REACHED};
        boolean reached = withResolverConnection((connection, own, seam) ->
                result[0] = proofTry(connection, own, seam, attempt, false));
        if (!reached) return ProofTry.NOT_REACHED;
        if (result[0].gone()) closeProvenLease(attempt);
        return result[0];
    }

    /**
     * R8 item 4 steps 2-4 on an open resolver connection whose own identity is {@code own}. Never sends a statement
     * on the failed lease, and never reuses a snapshot from before the proof (each lookup is a new auto-commit
     * statement). {@code goneAlready}: an earlier try proved the old session gone, so only the lookup runs after
     * confirming the resolver is on the original server.
     */
    private ProofTry proofTry(Connection connection, SessionIdentity own, NameStatements seam,
                              UncertainAttempt attempt, boolean goneAlready) {
        if (resolverMustStop()) return ProofTry.NOT_REACHED;
        if (attempt.sessionEnded) {
            // pg9592: the server's own FATAL at COMMIT ended the old session, so there is no identity or gone step;
            // the lookup runs on this separate connection. Without the sent ids there is never a resend.
            traceResolver("try session-ended");
            if (attempt.ids == null) {
                traceResolver("lookup no-ids refused");
                return ProofTry.NO_PROOF;
            }
            return traceLookup(lookUpUnit(connection, seam, attempt));
        }
        SessionIdentity old = attempt.identity;
        // Step 2: the lookup must reach the original server even when its old session is already proven gone.
        if (!old.isKnown() || !own.isKnown() || !old.serverUuid().equals(own.serverUuid())) return ProofTry.NO_PROOF;
        boolean gone = goneAlready;
        if (gone) traceResolver("try old=" + old.connectionId() + " gone-already");
        if (!gone) {
            long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(own.capturedNanos() - old.capturedNanos());
            boolean bootMoved = Math.abs(own.bootSeconds() - old.bootSeconds()) >= 2L;
            boolean uptimeShowsRestart = own.uptimeSeconds() + 2L <= elapsedSeconds;
            boolean usersEqual = old.user().equals(own.user());
            traceResolver("try old=" + old.connectionId() + " own=" + own.connectionId() + " boot="
                    + (bootMoved && uptimeShowsRestart ? "new" : bootMoved ? "moved" : "same"));
            if (bootMoved && uptimeShowsRestart) {
                // (a) and (b): a restart has ended the old session; no KILL.
                gone = true;
            } else if (bootMoved) {
                // [F6] (a) without (b): the process-list read alone, no KILL (the new boot may have given the id
                // to another session, which the live map does not cover).
                int listed = sessionListed(connection, seam, old.connectionId());
                if (listed == LIST_UNREACHED) return ProofTry.NOT_REACHED;
                if (listed != 0 || !usersEqual) return ProofTry.NO_PROOF;
                gone = true;
            } else {
                // Same boot (a difference of 0 or 1): the KILL path. A refusal is never a proof of gone.
                if (old.connectionId() == own.connectionId() || liveSessionRefuses(attempt, own)) {
                    traceResolver("refuse " + old.connectionId());
                    return ProofTry.NO_PROOF;
                }
                if (resolverMustStop()) return ProofTry.NOT_REACHED;
                int kill = killSession(connection, seam, old.connectionId());
                if (kill == KILL_UNREACHED) return ProofTry.NOT_REACHED;
                if (kill == KILL_NO_PROOF) return ProofTry.NO_PROOF;
                if (kill == KILL_UNKNOWN_THREAD) {
                    gone = true;
                } else {
                    for (int read = 0; read < KILL_FOLLOW_UP_READS && !gone; read++) {
                        if (read > 0 && !pauseResolver(KILL_FOLLOW_UP_PAUSE_MILLIS)) return ProofTry.NOT_REACHED;
                        int listed = sessionListed(connection, seam, old.connectionId());
                        if (listed == LIST_UNREACHED) return ProofTry.NOT_REACHED;
                        if (listed == LIST_FAILED) return ProofTry.NO_PROOF;
                        if (listed == 0) {
                            // A non-admin user sees only its own threads [R8-5].
                            if (!usersEqual) return ProofTry.NO_PROOF;
                            gone = true;
                        }
                    }
                    if (!gone) return ProofTry.NO_PROOF;
                }
            }
        }
        traceResolver("gone " + attempt.identity.connectionId());
        if (resolverMustStop()) return new ProofTry(ProofOutcome.NO_PROOF, false, true);
        // Step 4: the lookup, after gone. With no ids [R8-3] the gone-proof alone allows the resend.
        if (attempt.ids == null) {
            traceResolver("lookup no-ids");
            return new ProofTry(ProofOutcome.GONE_ABSENT, true, true);
        }
        return traceLookup(lookUpUnit(connection, seam, attempt));
    }

    private ProofTry traceLookup(ProofTry lookup) {
        traceResolver("lookup " + (lookup.outcome() == ProofOutcome.GONE_PRESENT ? "present"
                : lookup.outcome() == ProofOutcome.GONE_ABSENT ? "absent" : lookup.reached() ? "partial" : "unreached"));
        return lookup;
    }

    /**
     * R8 tests only: receives one line per resolver step ("try old=A own=B boot=same|moved|new", "refuse A",
     * "kill A -> killed|1094|1095|error|unreached", "list A -> n", "gone A", "lookup present|absent|partial|...").
     * Null in production.
     */
    volatile Consumer<String> resolverTraceForTest;

    private void traceResolver(String event) {
        Consumer<String> trace = resolverTraceForTest;
        if (trace != null) trace.accept(event);
    }

    private static final int KILL_KILLED = 0;
    private static final int KILL_UNKNOWN_THREAD = 1;
    private static final int KILL_NO_PROOF = 2;
    private static final int KILL_UNREACHED = 3;
    private static final int LIST_FAILED = -1;
    private static final int LIST_UNREACHED = -2;

    /**
     * R8 item 4 step 3: {@code KILL CONNECTION <id>}, the id a validated long from the old identity (never bound,
     * never text read back). 1094: gone; success: killed (the caller reads the list); 1095 or any other error: no
     * proof; an 08xxx state or a timeout: the try did not reach the database.
     */
    private int killSession(Connection connection, NameStatements seam, long id) {
        int result = killSessionOnce(connection, seam, id);
        String outcome = switch (result) {
            case KILL_KILLED -> "killed";
            case KILL_UNKNOWN_THREAD -> "1094";
            case KILL_UNREACHED -> "unreached";
            default -> "no-proof";
        };
        traceResolver("kill " + id + " -> " + outcome);
        return result;
    }

    private int killSessionOnce(Connection connection, NameStatements seam, long id) {
        int timeoutSeconds = resolverTimeoutSeconds();
        if (timeoutSeconds < 1 || forceWriterStop) return KILL_UNREACHED;
        try (PreparedStatement statement = connection.prepareStatement("KILL CONNECTION " + id)) {
            try {
                seam.register(statement);
                statement.setQueryTimeout(timeoutSeconds);
                statement.execute();
                return KILL_KILLED;
            } finally {
                seam.clear(statement);
            }
        } catch (SQLException failure) {
            if (failure.getErrorCode() == ER_NO_SUCH_THREAD) return KILL_UNKNOWN_THREAD;
            if (failure.getErrorCode() == ER_KILL_DENIED) return KILL_NO_PROOF;
            return resolverConnectionFailed(failure) ? KILL_UNREACHED : KILL_NO_PROOF;
        } catch (RuntimeException failure) {
            return KILL_NO_PROOF;
        }
    }

    /**
     * R8 item 4: {@code SELECT COUNT(*) FROM performance_schema.processlist WHERE ID = <id>}. Returns 0 (not
     * listed), 1 (listed), {@link #LIST_FAILED} (no proof) or {@link #LIST_UNREACHED} (an 08xxx state or a
     * timeout).
     */
    private int sessionListed(Connection connection, NameStatements seam, long id) {
        int listed;
        try {
            long count = resolverCount(connection, seam,
                    "SELECT COUNT(*) FROM performance_schema.processlist WHERE ID = " + id);
            listed = count == 0L ? 0 : 1;
        } catch (SQLException failure) {
            listed = resolverConnectionFailed(failure) ? LIST_UNREACHED : LIST_FAILED;
        } catch (RuntimeException failure) {
            listed = LIST_FAILED;
        }
        traceResolver("list " + id + " -> " + listed);
        return listed;
    }

    /** One resolver statement that answers a single count, registered for cancellation, with the resolver timeout. */
    private long resolverCount(Connection connection, NameStatements seam, String sql) throws SQLException {
        return resolverCount(connection, seam, sql, false);
    }

    /**
     * As above; with {@code readsRecovery} (pg9592 MF-1) the statement's second column is
     * {@link #lookupRecoveryExpression()}, read with the count, and true or NULL there throws, so a count answered by
     * a standby in recovery is never used.
     */
    private long resolverCount(Connection connection, NameStatements seam, String sql, boolean readsRecovery)
            throws SQLException {
        int timeoutSeconds = resolverTimeoutSeconds();
        if (timeoutSeconds < 1 || forceWriterStop) {
            throw new SQLTimeoutException("EventTrail resolver has no time left before the shutdown deadline");
        }
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            try {
                seam.register(statement);
                statement.setQueryTimeout(timeoutSeconds);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) throw new SQLException("EventTrail resolver count returned no row");
                    long count = result.getLong(1);
                    if (result.wasNull()) throw new SQLException("EventTrail resolver count returned NULL");
                    if (readsRecovery) {
                        boolean inRecovery = result.getBoolean(2);
                        if (result.wasNull() || inRecovery) {
                            throw new SQLException("EventTrail resolver count was answered by a server in recovery");
                        }
                    }
                    return count;
                }
            } finally {
                seam.clear(statement);
            }
        }
    }

    /**
     * R8 item 4 step 4 [F7] (decision 6): counts the unit's own ids and reads its two end rows, in new auto-commit
     * statements after the gone-proof. Present: every own id is there and both end rows equal what was sent. Absent:
     * none of the own ids is there. Anything else is a partial match: no proof, never resent, never counted written.
     * pg9592 MF-1: where {@link #lookupRecoveryExpression()} is set, each count statement also reads it, and a count
     * answered in recovery (true or NULL) is no proof.
     */
    private ProofTry lookUpUnit(Connection connection, NameStatements seam, UncertainAttempt attempt) {
        try {
            long found = 0L;
            long[] ids = attempt.ids;
            String recovery = lookupRecoveryExpression();
            for (int from = 0; from < ids.length; from += LOOKUP_IDS_PER_STATEMENT) {
                int to = Math.min(ids.length, from + LOOKUP_IDS_PER_STATEMENT);
                StringBuilder sql = new StringBuilder("SELECT COUNT(*)");
                if (recovery != null) sql.append(", ").append(recovery);
                sql.append(" FROM ").append(tableName()).append(" WHERE id IN (");
                for (int index = from; index < to; index++) sql.append(index == from ? "" : ", ").append(ids[index]);
                found += resolverCount(connection, seam, sql.append(')').toString(), recovery != null);
            }
            if (found == 0L) return new ProofTry(ProofOutcome.GONE_ABSENT, true, true);
            if (found != ids.length || attempt.first == null || attempt.last == null
                    || !endRowsMatch(connection, seam, attempt)) {
                return new ProofTry(ProofOutcome.NO_PROOF, true, true);
            }
            return new ProofTry(ProofOutcome.GONE_PRESENT, true, true);
        } catch (SQLException failure) {
            return new ProofTry(ProofOutcome.NO_PROOF, !resolverConnectionFailed(failure), true);
        } catch (RuntimeException failure) {
            return new ProofTry(ProofOutcome.NO_PROOF, true, true);
        }
    }

    /** [F7]: both end rows' server, timestamp, action reference and position equal what the unit sent. */
    private boolean endRowsMatch(Connection connection, NameStatements seam, UncertainAttempt attempt)
            throws SQLException {
        int timeoutSeconds = resolverTimeoutSeconds();
        if (timeoutSeconds < 1 || forceWriterStop) {
            throw new SQLTimeoutException("EventTrail resolver has no time left before the shutdown deadline");
        }
        String sql = "SELECT id, " + (usesServerIdColumn() ? "server_ref" : "0")
                + ", timestamp, action_ref, pos_x, pos_y, pos_z FROM " + tableName()
                + " WHERE id IN (" + attempt.first.id() + ", " + attempt.last.id() + ")";
        Map<Long, SentRow> seen = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            try {
                seam.register(statement);
                statement.setQueryTimeout(timeoutSeconds);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        long id = result.getLong(1);
                        seen.put(id, new SentRow(id, result.getLong(2), result.getLong(3), result.getLong(4),
                                result.getInt(5), result.getInt(6), result.getInt(7)));
                    }
                }
            } finally {
                seam.clear(statement);
            }
        }
        return sameRow(seen.get(attempt.first.id()), attempt.first) && sameRow(seen.get(attempt.last.id()), attempt.last);
    }

    private boolean sameRow(SentRow stored, SentRow sent) {
        return stored != null && stored.id() == sent.id() && stored.timestamp() == sent.timestamp()
                && stored.actionRef() == sent.actionRef() && stored.x() == sent.x() && stored.y() == sent.y()
                && stored.z() == sent.z() && (!usesServerIdColumn() || stored.server() == sent.server());
    }

    /**
     * R8 item 4 step 3 refusal (decision 9, N6): an id equal to a live-map identity's id, other than the failed
     * attempt's own (by the physical key captured at borrow), with the same server uuid and a boot within 1 s of
     * boot_now.
     */
    private boolean liveSessionRefuses(UncertainAttempt attempt, SessionIdentity own) {
        long id = attempt.identity.connectionId();
        synchronized (liveSessionIdentities) {
            for (Map.Entry<Connection, SessionIdentity> entry : liveSessionIdentities.entrySet()) {
                if (attempt.physicalKey != null && entry.getKey() == attempt.physicalKey) continue;
                SessionIdentity live = entry.getValue();
                if (live != null && live.connectionId() == id && own.serverUuid().equals(live.serverUuid())
                        && Math.abs(live.bootSeconds() - own.bootSeconds()) <= 1L) {
                    return true;
                }
            }
        }
        return false;
    }

    /** An 08xxx state or a timeout: the try did not reach the database (5c ends the pass's tries). */
    private static boolean resolverConnectionFailed(SQLException failure) {
        String state = failure.getSQLState();
        return failure instanceof SQLTimeoutException || (state != null && state.startsWith("08"))
                || isConnectionFailure(failure);
    }

    /** The KILL follow-up pause; false when the writer must stop (no proof on this try). */
    private boolean pauseResolver(long millis) {
        if (resolverMustStop()) return false;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            return false;
        }
        return !resolverMustStop();
    }

    /**
     * R8 5g: after the gone-proof a logical close returns the slot. A SQLException or RuntimeException is logged at
     * DEBUG (a close after eviction can throw); an Error propagates, as at the writer's own close.
     */
    private void closeProvenLease(UncertainAttempt attempt) {
        if (attempt.leaseClosed || attempt.lease == null) return;
        attempt.leaseClosed = true;
        try {
            attempt.lease.close();
        } catch (SQLException | RuntimeException closeFailure) {
            LOGGER.debug("EventTrail {} connection of a resolved unconfirmed save did not close cleanly ({})",
                    getBackendName(), EventTrailDiagnostics.safeFailureSummary(closeFailure));
        }
    }

    /** HikariCP 7.0.2 throws a plain SQLException from its own closed delegate, with no SQLState or vendor code. */
    private static boolean isClosedHikariLease(Connection connection, SQLException failure) {
        if (!(connection instanceof ProxyConnection proxy) || failure.getClass() != SQLException.class
                || failure.getSQLState() != null || failure.getErrorCode() != 0
                || failure.getCause() != null || failure.getNextException() != null
                || !"Connection is closed".equals(failure.getMessage())) {
            return false;
        }
        StackTraceElement[] trace = failure.getStackTrace();
        if (trace.length == 0 || !"com.zaxxer.hikari.pool.ProxyConnection$ClosedConnection".equals(trace[0].getClassName())
                || !"lambda$getClosedConnection$0".equals(trace[0].getMethodName())) {
            return false;
        }
        try {
            return proxy.isClosed();
        } catch (SQLException unavailable) {
            return false;
        }
    }

    /**
     * R8 5b: what the retry test gives with retry-safety taken as true: a pre-transaction closed Hikari lease,
     * packet-limit transport failure, outage, lock wait, time limit or database-wide refusal, or a lost connection
     * in the rollback unless the failure is a definite row refusal.
     */
    private boolean wouldRetryAsRetrySafe(BatchWriteFailure failure) {
        return failure.closedHikariLease() || failure.packetLimitTransport() || isRetryableWriteFailure(failure.getCause())
                || (failure.connectionLostBy() != null && !isDefiniteRowRefusal(failure.getCause()));
    }

    /**
     * R8 5b step 6 and 5g: sets a unit without a gone-proof aside. Its groups move into the parked unit's own list
     * and {@code unit} is cleared [F4]: the reservation moves with them and no counter changes. Past the lease limit
     * the unit is held instead (the writer takes no new unit while one is held). Decision 8: publishes the
     * observation; the retry clock is not reset.
     */
    private void parkUnit(List<PendingGroup> unit, int unitRows, UncertainAttempt attempt, boolean goneProven,
                          DropReason reason) {
        ParkedUnit parked = new ParkedUnit(new ArrayList<>(unit), unitRows, attempt, reason, System.nanoTime());
        parked.goneProven = goneProven;
        parked.held = !canPark(parked);
        unit.clear();
        parkedUnits.add(parked);
        parkedRows.addAndGet(unitRows);
        if (parked.held) logHeldUnit(parked);
        // Decision 1: "retrying" stays true while any unit is parked.
        retryingWrites.set(true);
        publishWriteObservation();
    }

    /**
     * R8 5g [F5]: at most {@code getMaximumPoolSize() - 1} uncertain leases that may still hold a slot (an eviction
     * that threw), counting parked and held units with an unclosed lease and unclosed leases of unknown identity.
     * A pool of 1 has a limit of 0. Parking can continue if no uncertain lease holds its sole slot.
     */
    private boolean canPark(ParkedUnit candidate) {
        HikariDataSource source = dataSource;
        if (source == null) return false;
        int limit = source.getMaximumPoolSize() - 1;
        int holding = unknownIdentityLeasesHoldingSlots;
        for (ParkedUnit parked : parkedUnits) {
            if (parked != candidate && parked.attempt.leaseMayHoldSlot && !parked.attempt.leaseClosed) holding++;
        }
        if (candidate.attempt.leaseMayHoldSlot && !candidate.attempt.leaseClosed) holding++;
        return holding <= limit;
    }

    /** R8 5g: true while a unit is held past the lease limit; each call re-checks whether a held unit can park. */
    private boolean heldUnitPresent() {
        boolean held = false;
        for (ParkedUnit parked : parkedUnits) {
            if (parked.held && canPark(parked)) parked.held = false;
            held |= parked.held;
        }
        return held;
    }

    /**
     * R8 5c (decision 7): one pass of proof tries for every parked unit whose last try is at least
     * {@link #parkedTrySpacingNanos()} old, on one resolver borrow, with at most {@link #RESOLVER_PASS_NANOS} of
     * resolver time (a try started before that is completed; the rest wait for the next pass). The first try that
     * does not reach the database ends the pass. Returns the unit proven gone and absent that becomes the pass's
     * active unit (taken out of the list), or null. A unit keeps its absence proof until it can be selected;
     * another unit still holding a slot past the lease limit keeps all resends waiting. Never starts a try after
     * the deadline or a forced stop.
     */
    private ParkedUnit runParkedTries() {
        ParkedUnit waiting = firstProvenAbsent();
        if (waiting != null && !heldUnitPresent()) return unpark(waiting);
        if (resolverMustStop()) return null;
        long now = System.nanoTime();
        List<ParkedUnit> due = new ArrayList<>();
        for (ParkedUnit parked : parkedUnits) {
            if (!parked.provenAbsent && now - parked.lastTryNanos >= parkedTrySpacingNanos()) due.add(parked);
        }
        if (due.isEmpty()) return null;
        int[] next = {0};
        boolean[] unreached = {false};
        boolean reached = withResolverConnection((connection, own, seam) -> {
            long passStart = System.nanoTime();
            while (next[0] < due.size()) {
                if (resolverMustStop()) break;
                if (next[0] > 0 && System.nanoTime() - passStart >= RESOLVER_PASS_NANOS) break;
                ParkedUnit parked = due.get(next[0]++);
                long tryNanos = System.nanoTime();
                parked.lastTryNanos = tryNanos;
                ProofTry proof = proofTry(connection, own, seam, parked.attempt, parked.goneProven);
                // 5d: a try that reached the database adds the time since the previous reference point; one that
                // did not adds nothing and moves the reference point, so the gap before it is never charged.
                if (proof.reached()) parked.budgetUsedNanos += Math.max(0L, tryNanos - parked.chargeFromNanos);
                parked.chargeFromNanos = tryNanos;
                if (proof.gone()) {
                    parked.goneProven = true;
                    closeProvenLease(parked.attempt);
                }
                if (proof.outcome() == ProofOutcome.GONE_PRESENT) {
                    settleParkedWritten(parked);
                } else if (proof.outcome() == ProofOutcome.GONE_ABSENT) {
                    parked.provenAbsent = true;
                } else if (parked.budgetUsedNanos >= inDoubtBudgetNanos() && !parked.reported) {
                    parked.reported = true;
                    logParkedInDoubt(parked);
                }
                if (!proof.reached()) {
                    unreached[0] = true;
                    break;
                }
            }
        });
        if (!reached || unreached[0]) {
            // The database is not answering: the units this pass did not try count as tried without reaching it.
            long after = System.nanoTime();
            for (int index = next[0]; index < due.size(); index++) {
                ParkedUnit parked = due.get(index);
                parked.lastTryNanos = after;
                parked.chargeFromNanos = after;
            }
        }
        ParkedUnit proven = firstProvenAbsent();
        return proven == null || heldUnitPresent() ? null : unpark(proven);
    }

    private ParkedUnit firstProvenAbsent() {
        for (ParkedUnit parked : parkedUnits) {
            if (parked.provenAbsent) return parked;
        }
        return null;
    }

    private ParkedUnit unpark(ParkedUnit parked) {
        parkedUnits.remove(parked);
        parkedRows.addAndGet(-parked.rows);
        return parked;
    }

    /** R8 5e: gone-proof plus lookup present: WRITTEN, once; counts as a success for "retrying" (decision 1). */
    private void settleParkedWritten(ParkedUnit parked) {
        unpark(parked);
        resolvePending(parked.groups, WriteResolution.WRITTEN);
        markDatabaseSuccess();
        logInDoubtFoundStored(parked.rows, parked.attempt);
        clearRetryingUnlessParked();
        publishWriteObservation();
    }

    /**
     * R8 5f: resolve unproved parked/held units IN_DOUBT with their own ids. Return units already proved absent
     * to the ordinary stop-staging path. Writer thread only.
     */
    private List<PendingGroup> resolveParkedUnitsInDoubtAtStop() {
        List<PendingGroup> provenAbsent = new ArrayList<>();
        while (!parkedUnits.isEmpty()) {
            ParkedUnit parked = unpark(parkedUnits.get(0));
            if (parked.provenAbsent) {
                provenAbsent.addAll(parked.groups);
            } else {
                String detail = parked.attempt.detail(parked.rows);
                resolvePending(parked.groups, WriteResolution.IN_DOUBT);
                recordDroppedBatch(parked.rows, 1, parked.reason, "held in doubt at stop", detail);
            }
        }
        return provenAbsent;
    }

    /** R8 5f [F2] [F9]: the active unit of an identity storage whose last attempt was uncertain: IN_DOUBT. */
    private void resolveActiveUnitInDoubtAtStop(List<PendingGroup> activeBatch) {
        int rows = rowCount(activeBatch);
        UncertainAttempt attempt = activeUnitUncertain;
        String detail = attempt == null ? rows + (rows == 1 ? " entry" : " entries") + ", no ids"
                : attempt.detail(rows);
        DropReason reason = attempt != null && attempt.commitSent ? DropReason.COMMIT_OUTCOME_UNKNOWN
                : DropReason.CONNECTION_NOT_PROVEN_DISCARDED;
        resolvePending(activeBatch, WriteResolution.IN_DOUBT);
        activeUnitInDoubt = false;
        activeUnitUncertain = null;
        recordDroppedBatch(rows, 1, reason, "in doubt at stop", detail);
    }

    /** Decision 1: "retrying" clears only when no unit is parked. */
    private void clearRetryingUnlessParked() {
        if (parkedUnits.isEmpty()) retryingWrites.set(false);
    }

    /**
     * C2 (landed discard): the SQLException handed to the landed discard: the batch failure when it is one, else
     * the rollback failure when that is one, else a new one suppressed on the batch failure.
     */
    private static SQLException uncertainDiscardFailure(Throwable primary, Throwable rollbackFailure) {
        if (primary instanceof SQLException sql) return sql;
        if (rollbackFailure instanceof SQLException sql) return sql;
        SQLException uncertain = new SQLException("EventTrail write connection state is uncertain");
        addSuppressedFailure(primary, uncertain);
        return uncertain;
    }

    /**
     * R8 5g: an uncertain lease whose session could not be identified is aborted and evicted, then left unclosed,
     * with one ERROR line per lease; one whose eviction threw counts against the lease limit from now on.
     */
    private void leaveUnidentifiedLease(boolean mayHoldSlot, boolean commitSent) {
        if (mayHoldSlot) unknownIdentityLeasesHoldingSlots++;
        LOGGER.error("EventTrail left one {} connection unclosed after {}: its database session could not be "
                        + "identified, so it was aborted{} and is never used again; the batch is in doubt and never "
                        + "sent again.",
                getBackendName(), commitSent ? "a save whose commit outcome is unknown" : "a save that did not roll back",
                mayHoldSlot ? " (the pool did not confirm its removal, so it may still hold a pool slot)"
                        : " and removed from the pool");
    }

    /** R8 5g: one ERROR line when a unit is held past the lease limit. */
    private void logHeldUnit(ParkedUnit parked) {
        HikariDataSource source = dataSource;
        LOGGER.error("EventTrail is holding {} accepted audit entr{} using {} storage after a save whose outcome is "
                        + "unknown: too many unconfirmed connections may still hold pool slots (limit {}), so the "
                        + "writer takes no new entries (they wait in memory or on disk, as in an outage) until a "
                        + "pending check settles ({}).",
                parked.rows, parked.rows == 1 ? "y" : "ies", getBackendName(),
                source == null ? 0 : Math.max(0, source.getMaximumPoolSize() - 1), parked.attempt.detail(parked.rows));
    }

    /**
     * R8 5d and item 7: the in-doubt line once the budget is used; the unit stays parked and its tries go on. Keeps
     * the landed phrases, so the drop checks treat it as an in-doubt line.
     */
    private void logParkedInDoubt(ParkedUnit parked) {
        LOGGER.error("EventTrail could not confirm persistence of {} accepted audit entr{} using {} storage yet. "
                        + "The transaction outcome could not be proven safe to retry without risking duplicate rows. "
                        + "The batch is held in doubt (may already be stored, never written twice) and checked again "
                        + "every {} s: {}.",
                parked.rows, parked.rows == 1 ? "y" : "ies", getBackendName(),
                Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(parkedTrySpacingNanos())),
                parked.attempt.detail(parked.rows));
    }

    /** R8: an unconfirmed save that the lookup found stored (no resend). */
    private void logInDoubtFoundStored(int rows, UncertainAttempt attempt) {
        LOGGER.info("EventTrail confirmed that an unconfirmed {} save of {} accepted audit entr{} is stored in the "
                        + "database; it is counted written once and not sent again ({}).",
                getBackendName(), rows, rows == 1 ? "y" : "ies", attempt.detail(rows));
    }

    private static boolean isHikariPoolLease(Connection connection) {
        return connection.getClass().getName().startsWith("com.zaxxer.hikari");
    }

    private static Throwable writeCleanupFailure(Throwable primary, Throwable cleanupFailure) {
        if (primary == null) return cleanupFailure;
        if (cleanupFailure instanceof VirtualMachineError && !(primary instanceof VirtualMachineError)) {
            addWriteCleanupSuppressed(cleanupFailure, primary);
            return cleanupFailure;
        }
        addWriteCleanupSuppressed(primary, cleanupFailure);
        return primary;
    }

    private static void addWriteCleanupSuppressed(Throwable primary, Throwable other) {
        if (!writeFailureLinked(primary, other) && !writeFailureLinked(other, primary)) {
            addSuppressedFailure(primary, other);
        }
    }

    /** A bounded identity walk treats an unexamined tail conservatively when considering a new suppression edge. */
    private static boolean writeFailureLinked(Throwable root, Throwable target) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (current == target) return true;
            if (!seen.add(current)) continue;
            if (seen.size() >= 64) return true;
            if (current.getCause() != null) pending.addLast(current.getCause());
            if (current instanceof SQLException sql && sql.getNextException() != null) {
                pending.addLast(sql.getNextException());
            }
            for (Throwable suppressed : current.getSuppressed()) pending.addLast(suppressed);
        }
        return false;
    }

    /** Seam: true when {@code connection} is a HikariCP proxy (the same class test HikariCP applies). */
    boolean takesPoolBranch(Connection connection) {
        return isHikariPoolLease(connection);
    }

    /**
     * Seam: evicts {@code connection} from this storage's pool. Throws when the pool is closed or absent, so the
     * caller cannot count an unevicted proxy as discarded.
     */
    void evictFromPool(Connection connection) throws SQLException {
        EvictionSeamForTest hook = evictFromPoolForTest;
        if (hook != null) hook.beforeEviction(connection);
        HikariDataSource source = dataSource;
        if (source == null || source.isClosed()) {
            throw new SQLException("EventTrail pool closed; uncertain write connection not discarded");
        }
        source.evictConnection(connection);
    }

    /**
     * R8 tests only (lead decision 1530b): test only; never set in production. When set, {@link #evictFromPool} runs
     * it first: a throw refuses the eviction (the exception propagates as an eviction failure), a return lets the
     * eviction go on. Null in production, where {@link #evictFromPool} evicts as before.
     */
    volatile EvictionSeamForTest evictFromPoolForTest;

    /** R8 tests only: the {@link #evictFromPoolForTest} hook. */
    @FunctionalInterface
    interface EvictionSeamForTest {
        void beforeEviction(Connection connection) throws SQLException;
    }

    /**
     * r4 (N-1, M-2): a connection that kept a spool session setting (a failed restore) is never lent again, and this
     * never ends the writer, committed or not. While the writer still holds it, HikariCP's
     * {@code evictConnection} is an owner eviction: the pool entry goes straight from in use to removed, so no other
     * borrower can get it, and HikariCP closes the physical connection itself. The logical {@code close()} is then
     * NOT called: after an owner eviction it can only fail (HikariCP 7.0.2 resets the proxy's changed state on the
     * entry's connection, which the eviction already set to null, and throws a NullPointerException; after a commit
     * that would end the writer). Returns true when the connection was evicted (the caller must not close it); false
     * when it is not a HikariCP proxy or the pool is closed, and the caller closes it as before. One WARN per event,
     * naming the setting and the restore failure. Never throws. r5: the start-up position check uses the same path
     * ({@link #spoolInitTransaction}) with its own wording.
     */
    private boolean evictAfterFailedSpoolRestore(Connection connection, String setting, boolean committed) {
        return evictAfterFailedSpoolRestore(connection, setting, spoolTakeRestoreFailure(), "a spool write", committed
                ? "The spool write was committed. Recording continues."
                : "The spool write did not commit and is handled as a failed write. Recording continues.");
    }

    /**
     * r5: {@link #evictAfterFailedSpoolRestore(Connection, String, boolean)} for any spool step: {@code step} names
     * what ran on the connection and {@code then} says what happens next (the WARN's last sentence).
     */
    private boolean evictAfterFailedSpoolRestore(Connection connection, String setting, SQLException restoreFailure,
            String step, String then) {
        boolean evicted = false;
        Throwable evictFailure = null;
        try {
            if (takesPoolBranch(connection)) {
                evictFromPool(connection);
                evicted = true;
            }
        } catch (SQLException | RuntimeException failure) {
            evictFailure = failure;
        }
        String failureText = restoreFailure == null ? "no failure reported"
                : sqlStateOf(restoreFailure) + ", " + EventTrailDiagnostics.safeFailureSummary(restoreFailure);
        String outcome = evicted ? "the connection was removed from the pool and is closed by the pool"
                : evictFailure != null ? "the connection could not be removed from the pool ("
                        + EventTrailDiagnostics.safeFailureSummary(evictFailure) + ") and is closed"
                : "the connection is not pooled and is closed";
        LOGGER.warn("EventTrail disk spool: the database connection did not restore the {} after {} ({}); {}. {}",
                setting, step, failureText, outcome, then);
        return evicted;
    }

    /** Adds {@code extra} to {@code target}'s suppressed list unless it is absent or the same throwable. */
    static void addSuppressedFailure(Throwable target, Throwable extra) {
        if (target == null || extra == null || extra == target) return;
        target.addSuppressed(extra);
    }

    String insertSql() {
        return insertSql(1);
    }

    /** The log INSERT of {@code rows} rows: one {@code (?, ...)} group per row (more than one only for MySQL). */
    String insertSql(int rows) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(tableName()).append(" (")
                .append(usesServerIdColumn() ? "server_ref, " : "")
                .append("timestamp, action_ref, player_ref, world_ref, pos_x, pos_y, pos_z, block_ref, extra_data) ")
                .append("VALUES ");
        String row = "(" + placeholders(logInsertColumns()) + ")";
        for (int index = 0; index < rows; index++) sql.append(index == 0 ? "" : ", ").append(row);
        return sql.toString();
    }

    /** Bound values per log row (see {@link #bindLogRow}). */
    private int logInsertColumns() {
        return usesServerIdColumn() ? 10 : 9;
    }

    private void resolvePending(List<PendingGroup> writes, WriteResolution resolution) {
        if (writes == null || writes.isEmpty()) return;
        // Per row over whole groups (writer-01 2.5): permits, pending and payload were reserved per row.
        int count = rowCount(writes);
        long retainedBytes = retainedBytes(writes);
        synchronized (writeLifecycleLock) {
            if (pendingWrites.get() < count || pendingPayloadBytes.get() < retainedBytes) {
                throw new IllegalStateException("EventTrail write-buffer reservation accounting underflow");
            }
            for (PendingGroup group : writes) {
                if (group.admittedPast()) pendingAdmittedPastGroups.decrementAndGet();
            }
            switch (resolution) {
                case WRITTEN -> {
                    successfulWrites.addAndGet(count);
                    successfulWriteBatches.incrementAndGet();
                }
                case PERMANENT_FAILED -> permanentFailedWrites.addAndGet(count);
                case IN_DOUBT -> {
                    // C1: inside permanentFailed (the landed figures) and in inDoubt, which every lost figure
                    // subtracts.
                    inDoubtWrites.addAndGet(count);
                    permanentFailedWrites.addAndGet(count);
                }
                case SHUTDOWN_LOST -> shutdownLostWrites.addAndGet(count);
                case SAVED_AT_STOP -> { /* counted by the spool (savedAtStop); now staged, then on disk */ }
            }
            pendingWrites.addAndGet(-count);
            pendingPayloadBytes.addAndGet(-retainedBytes);
            pendingWriteSlots.release(count);
            // Lists are owned by this writer only; terminal finally may still
            // reference the batch after a subsequent unexpected failure.
            writes.clear();
        }
    }

    private static long retainedBytes(List<PendingGroup> writes) {
        long total = 0L;
        for (PendingGroup write : writes) {
            total += write.retainedBytes();
        }
        return total;
    }

    /** Rows held by {@code groups}. */
    private static int rowCount(List<PendingGroup> groups) {
        int rows = 0;
        for (PendingGroup group : groups) {
            rows += group.size();
        }
        return rows;
    }

    private boolean sleepBeforeRetry(long requestedDelayMs) {
        long delay = Math.max(1L, requestedDelayMs);
        if (writeShutdownRequested) {
            long remainingNanos = writerShutdownDeadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) return false;
            delay = Math.min(delay, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        }
        try {
            Thread.sleep(delay);
            return !forceWriterStop && !shutdownDeadlineExpired();
        } catch (InterruptedException e) {
            return !forceWriterStop && !shutdownDeadlineExpired();
        }
    }

    private boolean shutdownDeadlineExpired() {
        return writeShutdownRequested && System.nanoTime() >= writerShutdownDeadlineNanos;
    }

    protected long initialRetryDelayMillis() {
        return INITIAL_RETRY_DELAY_MS;
    }

    protected long maxRetryDelayMillis() {
        return MAX_RETRY_DELAY_MS;
    }

    protected int writeQueryTimeoutSeconds() {
        return Math.max(1, Math.min(30, EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get()));
    }

    protected long writeShutdownTimeoutMillis() {
        long connectionTimeout = EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get();
        long operationTimeout = TimeUnit.SECONDS.toMillis(writeQueryTimeoutSeconds());
        return Math.max(15_000L, connectionTimeout + operationTimeout + 5_000L);
    }

    /**
     * Writer classifier: true when a retry-safe failed batch is retried without limit (outage, lock wait, time
     * limit, database-wide refusal) instead of taking the bounded path. Walks the cause and
     * {@link SQLException#getNextException()} chain (bounded, cycle-safe; writer-01 2.3, 2.4, 2.7).
     */
    final boolean isRetryableWriteFailure(SQLException failure) {
        if (isConnectionFailure(failure)) return true;
        // Time limits (SQLTimeoutException, HYT*, PostgreSQL 57014) are retried like lock waits (writer-01 2.4).
        if (EventTrailDiagnostics.isTimeout(failure)) return true;
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (current instanceof SQLTransientException || current instanceof SQLRecoverableException) return true;
            if (current instanceof SQLException sql && isRetryableWriteSqlCode(sql)) return true;
        }
        return false;
    }

    private boolean isRetryableWriteSqlCode(SQLException sql) {
        String state = sql.getSQLState();
        // 55P03: PostgreSQL lock_not_available (writer-01 2.4).
        if (state != null && (state.startsWith("40") || state.startsWith("HYT") || state.equals("55P03"))) {
            return true;
        }
        if (sql.getErrorCode() == 5 || sql.getErrorCode() == 6) return true;
        // No message text on the shared path: MySQL/PostgreSQL messages can carry the refused row's values.
        return isLockContentionWriteFailure(sql) || isDatabaseWideWriteRefusal(sql);
    }

    /**
     * A lock wait or deadlock that this backend reports in a form the shared SQLState rules above do not already
     * cover, compared only on its own backend (writer-01 review-01 MINOR-1). This default serves MySQL/MariaDB and
     * PostgreSQL and uses vendor codes only, never message text: their driver messages can carry the refused
     * row's bound values (pgjdbc's default {@code logServerErrorDetail} puts the failed batch entry's parameters
     * and the server's "Failing row contains (...)" detail into the message; MySQL echoes values, for example
     * "Duplicate entry '...'" or "Incorrect string value: '...'"), so row text could otherwise turn a refused row
     * into a retry without limit. MySQL 1205 ER_LOCK_WAIT_TIMEOUT and 1213 ER_LOCK_DEADLOCK arrive from
     * Connector/J as SQLState 40001 already; the vendor numbers keep them retried if a server or driver path
     * reports HY000 instead. PostgreSQL 40P01 deadlock_detected, 40001 serialization_failure and 55P03
     * lock_not_available are the SQLState rules above. PostgreSQL reports vendor code 0, so the MySQL numbers
     * cannot match there. SQLite overrides this with its busy/locked text.
     */
    protected boolean isLockContentionWriteFailure(SQLException failure) {
        int code = failure.getErrorCode();
        return code == 1205 || code == 1213;
    }

    /**
     * True when the database refuses every write for a reason an administrator fixes (disk full, out of memory,
     * read-only, table full), so the batch is retried without limit instead of being isolated and dropped
     * (writer-01 2.7, Owner Q5 A). This default serves MySQL/MariaDB and PostgreSQL: PostgreSQL 53100 disk_full,
     * 53200 out_of_memory, 25006 read_only_sql_transaction (MySQL 1792 carries the same SQLState), and MySQL 1021
     * ER_DISK_FULL, 1114 ER_RECORD_FILE_FULL, 1290 ER_OPTION_PREVENTS_STATEMENT (--read-only) and 1792
     * ER_CANT_EXECUTE_IN_READ_ONLY_TRANSACTION. PostgreSQL reports vendor code 0, so the MySQL numbers cannot match
     * there. SQLite overrides this with its own result codes.
     */
    protected boolean isDatabaseWideWriteRefusal(SQLException failure) {
        String state = failure.getSQLState();
        if ("53100".equals(state) || "53200".equals(state) || "25006".equals(state)) return true;
        int code = failure.getErrorCode();
        return code == 1021 || code == 1114 || code == 1290 || code == 1792;
    }

    protected final void insertEntriesBatch(List<AuditRecord> entries) throws SQLException {
        if (entries == null || entries.isEmpty()) return;
        List<SchemaV1Row> rows = new ArrayList<>(entries.size());
        for (AuditRecord record : entries) rows.add(SchemaV1RowCodec.encode(record));
        List<List<String>> keys = thingKeysOf(rows);
        PacketLimitTransportEvidence probeTransport = rows.size() > 1 ? new PacketLimitTransportEvidence() : null;

        try (AuxiliaryMutationOperation operation = admitAuxiliaryMutation();
             MutationScope mutation = beginMutation(MutationKind.DIRECT_INSERT, Long.MAX_VALUE)) {
            HikariDataSource owner = dataSource;
            Connection connection = connection(owner);
            boolean oldAutoCommit = false;
            boolean autoCommitOff = false;
            boolean transactionMayBeActive = false;
            Throwable writeFailure = null;
            try {
                mutation.enterNative();
                NameStatements seam = new NameStatements() {
                    @Override
                    public void register(PreparedStatement statement) throws SQLException {
                        operation.statement.register(statement);
                    }

                    @Override
                    public void clear(PreparedStatement statement) {
                        operation.statement.clear(statement);
                    }
                };
                // R8 item 3: the identity right after the borrow, for the resolver's KILL refusal (live map) only.
                recordLiveSessionIdentity(connection,
                        captureSessionIdentity(connection, seam, SESSION_IDENTITY_TIMEOUT_SECONDS));
                // Ids addendum B.2: the names step, committed on its own before the row transaction.
                Map<String, Long> nameIds = hasThingKeys(keys)
                        ? resolveNameIds(connection, distinctKeys(keys), seam, writeQueryTimeoutSeconds()) : Map.of();
                // DB size A: the list step, committed on its own before the row transaction.
                RowRefs refs = resolveRowRefs(connection, rows, seam, writeQueryTimeoutSeconds());
                oldAutoCommit = connection.getAutoCommit();
                // A failed switch can leave the connection in transaction mode.
                transactionMayBeActive = true;
                connection.setAutoCommit(false);
                autoCommitOff = true;
                int timeoutSeconds = writeQueryTimeoutSeconds();
                for (int from = 0; from < rows.size(); from += DIRECT_INSERT_CHUNK_ROWS) {
                    int to = Math.min(rows.size(), from + DIRECT_INSERT_CHUNK_ROWS);
                    List<SchemaV1Row> part = rows.subList(from, to);
                    List<List<String>> partKeys = keys.subList(from, to);
                    long[] ids = insertLogRowParts(connection, part, refs.slice(from, to), seam, statement -> null,
                            timeoutSeconds, probeTransport);
                    if (!hasThingKeys(partKeys)) continue;
                    insertThingKeys(connection, part, partKeys, nameIds, ids, seam, timeoutSeconds);
                }
                connection.commit();
                transactionMayBeActive = false;
                markDatabaseSuccess();
            } catch (SQLException | RuntimeException | Error failure) {
                writeFailure = failure;
                if (probeTransport != null && probeTransport.failure == failure && probeTransport.outage) {
                    forgetCachedIds();
                }
                // No row may commit without its keys: roll back whatever failed, checked or not.
                if (transactionMayBeActive && autoCommitOff) {
                    try {
                        connection.rollback();
                        transactionMayBeActive = false;
                    } catch (SQLException | RuntimeException | Error rollbackFailure) {
                        writeFailure = writeCleanupFailure(failure, rollbackFailure);
                    }
                }
                if (writeFailure instanceof VirtualMachineError fatal) throw fatal;
                throw failure;
            } finally {
                if (transactionMayBeActive) {
                    // Enabling auto-commit could commit pending rows. Do not return this lease to the pool.
                    discardDirectInsertConnection(owner, connection, writeFailure);
                } else {
                    releaseDirectInsertConnection(owner, connection, autoCommitOff, oldAutoCommit, writeFailure);
                }
            }
        }
    }

    private void releaseDirectInsertConnection(HikariDataSource owner, Connection connection, boolean restoreAutoCommit,
                                               boolean oldAutoCommit, Throwable writeFailure) throws SQLException {
        if (restoreAutoCommit) {
            try {
                connection.setAutoCommit(oldAutoCommit);
            } catch (SQLException | RuntimeException | Error restoreFailure) {
                Throwable failure = writeCleanupFailure(writeFailure, restoreFailure);
                discardDirectInsertConnection(owner, connection, failure);
                if (failure instanceof VirtualMachineError fatal) throw fatal;
                if (writeFailure == null) throw restoreFailure;
                return;
            }
        }
        try {
            connection.close();
        } catch (SQLException | RuntimeException | Error closeFailure) {
            Throwable failure = writeCleanupFailure(writeFailure, closeFailure);
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (writeFailure == null) throw closeFailure;
        }
    }

    /**
     * R8 item 8 (5g, N7): abort (unless the backend delegates retirement to its owner), then one eviction; never a
     * logical close, even with a known identity (the direct path has no resolver), and the reference is dropped.
     */
    private void discardDirectInsertConnection(HikariDataSource owner, Connection connection, Throwable failure) {
        LeaseDiscard discard = discardWriteLease(connection, failure, abortBeforeWriteOwnerEviction());
        if (discard.failure() instanceof VirtualMachineError fatal) throw fatal;
    }

    /** Rows per log INSERT batch of {@link #insertEntriesBatch} (all chunks commit in one transaction). */
    private static final int DIRECT_INSERT_CHUNK_ROWS = 500;

    // ------------------------------------------------------------------ searchable-name keys: writing

    /**
     * How the writer learns the IDs of the log rows it inserts, so it can write their keys in the same transaction.
     * True (PostgreSQL, MySQL): every new ID from getGeneratedKeys of the batch. False, this default (SQLite and the
     * test backends on SQLite): the batch's rows are the newest of the table, so their IDs are the consecutive run
     * ending at {@code last_insert_rowid()} ({@link #lastInsertedIds}).
     */
    protected boolean logIdsFromGeneratedKeys() {
        return false;
    }

    /** Prepares the log INSERT so that the IDs of its new rows can be read ({@link #logIdsFromGeneratedKeys}). */
    protected PreparedStatement prepareLogInsert(Connection connection) throws SQLException {
        return connection.prepareStatement(insertSql());
    }

    /**
     * Prepares the log INSERT for {@code rows} rows. This default (SQLite, PostgreSQL): the one-row INSERT of
     * {@link #prepareLogInsert(Connection)}, run once per row as one JDBC batch. MySQL: one multi-row INSERT.
     */
    protected PreparedStatement prepareLogInsert(Connection connection, int rows) throws SQLException {
        return prepareLogInsert(connection);
    }

    /**
     * True (MySQL): a write's log rows go in as multi-row INSERTs ({@link #logInsertParts}), one statement each, so
     * the server gets one statement per part instead of one per row. Connector/J without rewriteBatchedStatements
     * sends a JDBC batch as one INSERT per row (12-06: about 1,650 rows a second against PostgreSQL's 20,000);
     * EventTrail does not set rewriteBatchedStatements, so the Connector/J settings stay as they were. False, this
     * default: one JDBC batch of one-row INSERTs.
     */
    protected boolean multiRowLogInsert() {
        return false;
    }

    /** At most this many rows per multi-row log INSERT (the writer's own batch size). */
    static final int MULTI_ROW_INSERT_MAX_ROWS = WRITE_BATCH_SIZE;
    /**
     * At most about this many bytes of row text per multi-row log INSERT, by {@link #multiRowInsertBytes}, even on a
     * server whose max_allowed_packet is larger (64 MiB by default); on a smaller one the budget is smaller still
     * ({@link #multiRowPartBudget}). A row larger than the budget goes in alone, as every row did before.
     */
    static final long MULTI_ROW_INSERT_MAX_BYTES = 1024L * 1024L;

    /**
     * The row-text budget of one multi-row log INSERT on a connection whose server takes messages of at most
     * {@code packetLimit} bytes (MySQL's max_allowed_packet, read on that connection by {@link #sessionPacketLimit}):
     * half the limit, and never more than {@link #MULTI_ROW_INSERT_MAX_BYTES}. Zero when the limit is unknown
     * ({@code packetLimit <= 0}), which makes every row its own statement, as before multi-row INSERTs.
     * <p>
     * Why half (Owner OD-20261208-1826, item 1: "Cap each database message by the server's own limit ..., with a
     * margin"): {@link #multiRowInsertBytes} already counts every row as an upper bound of what the driver sends for
     * it (Connector/J sends client-side prepared statements as escaped literals: 3 bytes per UTF-16 unit covers both
     * 3-byte UTF-8 and a doubled escape; the log INSERT binds no binary value; the 256 per row covers its nine other
     * values and its share of the SQL text). The other half is left for what is not counted per row: the INSERT's
     * column list (about 150 bytes) and the protocol's packet header. Half is far more than those need at any limit
     * MySQL allows (1 KiB and up), so the rule stays simple and safe rather than tight. A row over the budget goes
     * alone; if it is too big for the server even alone, it fails exactly as a one-row INSERT did before.
     */
    static long multiRowPartBudget(long packetLimit) {
        if (packetLimit <= 0L) return 0L;
        return Math.min(MULTI_ROW_INSERT_MAX_BYTES, packetLimit / 2L);
    }

    /**
     * The SQL that reads, on the connection that runs the log INSERTs, one row of two values: the server's message size
     * limit and the session's auto_increment_increment (KL-S7). Null in this default: SQLite and PostgreSQL send
     * one-row INSERTs in a JDBC batch, so nothing is read.
     */
    protected String packetLimitSql() {
        return null;
    }

    /** The first unreadable limit of this storage is a warning; later ones are debug lines (see sessionPacketLimit). */
    private final AtomicBoolean packetLimitUnreadWarned = new AtomicBoolean();
    /** KL-S7: the first write of this storage that finds an auto-increment step other than 1 is a warning. */
    private final AtomicBoolean idStepWarned = new AtomicBoolean();
    /**
     * KL-S7 backstop: set when a multi-row INSERT's IDs from the driver did not step by exactly 1. That write is
     * rolled back, and every later write of this storage sends its log rows one per statement.
     */
    private final AtomicBoolean multiRowIdsDisagreed = new AtomicBoolean();
    /** readPacketLimit's value for a session whose auto-increment step is not 1 (or unknown). */
    private static final long ID_STEP_NOT_ONE = Long.MIN_VALUE;

    /**
     * The server's message size limit as {@code connection}'s own session sees it ({@link #packetLimitSql}), read on
     * every multi-row write: one small extra statement per write of two rows or more, in the write's transaction, so
     * the value can never be one taken before this connection was borrowed or from another physical connection.
     * Returns -1 when there is no such SQL, or the read gives no positive value, or the prepare, the read or a close
     * fails (a close failure after a positive value too); the write then goes on with one row per statement
     * ({@link #multiRowPartBudget}). Except: a failure that leaves the connection or the transaction unusable
     * ({@link #packetLimitReadEndsTheWrite}) is thrown, with the other failures of this read suppressed on it, so the
     * caller rolls back and retries exactly as after a failed INSERT. A write that was stopped is still stopped here:
     * the statement is registered with {@code seam} like any other, and a refused registration propagates.
     */
    final long sessionPacketLimit(Connection connection, NameStatements seam, int timeoutSeconds) throws SQLException {
        return sessionPacketLimit(connection, seam, timeoutSeconds, null);
    }

    private long sessionPacketLimit(Connection connection, NameStatements seam, int timeoutSeconds,
                                    PacketLimitTransportEvidence evidence) throws SQLException {
        String sql = packetLimitSql();
        if (sql == null) return -1L;
        PreparedStatement statement;
        try {
            statement = connection.prepareStatement(sql);
        } catch (SQLException failure) {
            return packetLimitUnread(List.of(failure), null, evidence);
        }
        List<Throwable> failures = new ArrayList<>(4);
        Throwable registrationFailure = null;
        long limit = -1L;
        try {
            try {
                seam.register(statement);
            } catch (SQLException | RuntimeException | Error failure) {
                registrationFailure = failure;
                failures.add(failure);
            }
            if (registrationFailure == null) {
                limit = readPacketLimit(statement, timeoutSeconds, failures);
            }
        } finally {
            try {
                seam.clear(statement);
            } catch (RuntimeException | Error failure) {
                failures.add(failure);
            }
            try {
                statement.close();
            } catch (SQLException | RuntimeException | Error failure) {
                failures.add(failure);
            }
        }
        if (failures.isEmpty() && limit > 0L) return limit;
        // KL-S7: a known limit, but multi-row IDs would be wrong: one row per statement (already warned).
        if (failures.isEmpty() && limit == ID_STEP_NOT_ONE) return -1L;
        return packetLimitUnread(failures, registrationFailure, evidence);
    }

    private long readPacketLimit(PreparedStatement statement, int timeoutSeconds, List<Throwable> failures) {
        ResultSet result = null;
        try {
            statement.setQueryTimeout(timeoutSeconds);
            result = statement.executeQuery();
            if (!result.next()) return -1L;
            long limit = result.getLong(1);
            if (result.wasNull()) return -1L;
            // KL-S7: Connector/J reports a multi-row INSERT's IDs as the first ID plus the auto_increment_increment it
            // read when the connection was made; the server steps by the session's value now. Only a step of exactly
            // 1, read here in the write's own transaction, lets a part hold several rows. A one-row INSERT's ID is
            // LAST_INSERT_ID, exact under any step.
            long step = result.getLong(2);
            boolean stepNull = result.wasNull();
            if (stepNull || step != 1L) {
                noteIdStepNotOne(stepNull ? "NULL" : Long.toString(step));
                return ID_STEP_NOT_ONE;
            }
            return limit;
        } catch (SQLException | RuntimeException | Error failure) {
            failures.add(failure);
            return -1L;
        } finally {
            if (result != null) {
                try {
                    result.close();
                } catch (SQLException | RuntimeException | Error failure) {
                    // Keep cleanup separate so transaction-ending SQL remains visible to the writer.
                    failures.add(failure);
                }
            }
        }
    }

    /**
     * True when a failure of the limit read ends the write instead of giving one row per statement: every failure
     * the writer itself retries ({@link #isRetryableWriteFailure}: a lost connection, SQLState class 08 and 40, MySQL
     * 1205 and 1213, time limits, database-wide refusals), and a connection closed for good
     * ({@link SQLNonTransientConnectionException}). After those the transaction may already be rolled back or the
     * connection gone, so going on could commit later rows without the earlier ones.
     */
    final boolean packetLimitReadEndsTheWrite(SQLException failure) {
        if (isRetryableWriteFailure(failure)) return true;
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (current instanceof SQLNonTransientConnectionException) return true;
        }
        return false;
    }

    private long packetLimitUnread(List<Throwable> failures, Throwable registrationFailure,
                                   PacketLimitTransportEvidence evidence) throws SQLException {
        Throwable primary = packetLimitFailureToThrow(failures, registrationFailure);
        if (primary != null) {
            if (primary instanceof SQLException sql && registrationFailure == null && evidence != null) {
                recordPacketLimitTransportEvidence(sql, evidence);
            }
            retainPacketLimitFailures(primary, failures);
            if (primary instanceof SQLException sql) throw sql;
            if (primary instanceof RuntimeException unchecked) throw unchecked;
            throw (Error) primary;
        }
        notePacketLimitUnread(failures.isEmpty() ? null : (SQLException) failures.get(0));
        return -1L;
    }

    private Throwable packetLimitFailureToThrow(List<Throwable> failures, Throwable registrationFailure) {
        SQLException firstTerminal = null;
        Throwable firstUnchecked = null;
        boolean complete = true;
        for (Throwable failure : failures) {
            PacketLimitFailureScan scan = new PacketLimitFailureScan(failure);
            // A fatal VM failure must still escape through the writer's terminal path.
            for (Throwable link : scan.links) {
                if (link instanceof VirtualMachineError) return link;
            }
            if (firstTerminal == null) firstTerminal = terminalPacketLimitFailure(scan);
            if (firstUnchecked == null && !(failure instanceof SQLException)) firstUnchecked = failure;
            complete &= scan.complete;
        }
        if (registrationFailure != null) return registrationFailure;
        if (firstTerminal != null) return firstTerminal;
        if (firstUnchecked != null) return firstUnchecked;
        // A cycle or a traversal limit leaves the transaction outcome unknown. Stop before any INSERT.
        return complete ? null : failures.get(0);
    }

    private SQLException terminalPacketLimitFailure(PacketLimitFailureScan scan) {
        // Classify individual SQL nodes first so the exact terminal exception is selected.
        for (Throwable link : scan.links) {
            if (link instanceof SQLException sql && isTerminalPacketLimitSqlNode(sql)) return sql;
        }

        if (!scan.complete) return null;

        // Keep the existing classification of a socket failure or timeout wrapped by a SQLException.
        SQLException firstSql = null;
        boolean terminalNonSql = false;
        for (Throwable link : scan.links) {
            if (link instanceof SQLException sql) {
                if (firstSql == null) firstSql = sql;
                if (packetLimitReadEndsTheWrite(sql)) return sql;
            } else if (EventTrailDiagnostics.isTimeout(link) || isConnectionFailure(link)) {
                terminalNonSql = true;
            }
        }
        return terminalNonSql ? firstSql : null;
    }

    private boolean isTerminalPacketLimitSqlNode(SQLException sql) {
        if (sql instanceof SQLTransientException || sql instanceof SQLRecoverableException
                || sql instanceof SQLNonTransientConnectionException) return true;
        String state = sql.getSQLState();
        if (state != null && (state.startsWith("08") || state.startsWith("HYT") || state.equals("57014")
                || state.equals("57P01") || state.equals("57P02") || state.equals("57P03"))) return true;
        return isRetryableWriteSqlCode(sql);
    }

    private static void retainPacketLimitFailures(Throwable primary, List<Throwable> failures) {
        for (Throwable failure : failures) {
            PacketLimitFailureScan primaryScan = new PacketLimitFailureScan(primary);
            if (primaryScan.visits.containsKey(failure)) continue;
            PacketLimitFailureScan otherScan = new PacketLimitFailureScan(failure);
            if (!primaryScan.complete || !otherScan.complete || otherScan.visits.containsKey(primary)) {
                // A local SQL failure can already point to the terminal SQL selected above. Preserve its
                // diagnostic without linking it back into that graph or copying driver message text.
                addSuppressedFailure(primary, packetLimitFailureDiagnostic(failure));
            } else {
                addSuppressedFailure(primary, failure);
            }
        }
    }

    private static SQLException packetLimitFailureDiagnostic(Throwable failure) {
        String summary = "Additional packet-limit probe failure (" + EventTrailDiagnostics.safeFailureSummary(failure);
        if (failure instanceof SQLException sql) {
            String state = sql.getSQLState();
            if (state != null && !state.matches("[A-Za-z0-9]{5}")) state = null;
            return new SQLException(summary + ", code " + sql.getErrorCode() + ")", state, sql.getErrorCode());
        }
        return new SQLException(summary + ")");
    }

    private static final class PacketLimitTransportEvidence {
        private SQLException failure;
        private boolean outage;
    }

    private static void recordPacketLimitTransportEvidence(SQLException failure, PacketLimitTransportEvidence evidence) {
        // A retryable SQL state can still hide a socket outage in its suppressed exceptions.
        PacketLimitFailureScan scan = new PacketLimitFailureScan(failure);
        if (!scan.complete) return;
        for (Throwable link : scan.links) {
            if (link instanceof SocketException || link instanceof TimeoutException) {
                evidence.failure = failure;
                evidence.outage |= link instanceof SocketException;
            }
        }
    }

    private static final class PacketLimitFailureScan {
        private static final int MAX_NODES = EventTrailDiagnostics.MAX_FAILURE_CHAIN_LINKS;
        private static final int MAX_EDGES = 4 * MAX_NODES;
        private final IdentityHashMap<Throwable, Boolean> visits = new IdentityHashMap<>();
        private final List<Throwable> links = new ArrayList<>();
        private int edgesLeft = MAX_EDGES;
        private boolean complete = true;

        PacketLimitFailureScan(Throwable failure) {
            visit(failure, 0);
        }

        private void visit(Throwable failure, int depth) {
            Boolean active = visits.get(failure);
            if (active != null) {
                if (active) complete = false; // An active-path revisit is a cycle, not a shared acyclic link.
                return;
            }
            if (depth >= MAX_NODES || links.size() >= MAX_NODES) {
                complete = false;
                return;
            }
            visits.put(failure, true);
            links.add(failure);
            follow(failure.getCause(), depth);
            if (failure instanceof SQLException sql) follow(sql.getNextException(), depth);
            for (Throwable suppressed : failure.getSuppressed()) {
                if (edgesLeft == 0) {
                    complete = false;
                    break;
                }
                follow(suppressed, depth);
            }
            visits.put(failure, false);
        }

        private void follow(Throwable link, int depth) {
            if (link == null) return;
            if (edgesLeft == 0) {
                complete = false;
                return;
            }
            edgesLeft--;
            visit(link, depth + 1);
        }
    }

    private void noteIdStepNotOne(String step) {
        if (idStepWarned.compareAndSet(false, true)) {
            LOGGER.warn("EventTrail's database session has auto_increment_increment = {} (not 1), so EventTrail writes"
                    + " its log rows one per statement: slower, but every row gets its exact ID. Later writes with this"
                    + " setting are logged at debug level", step);
        } else {
            LOGGER.debug("EventTrail's database session has auto_increment_increment = {}; one log row per statement"
                    + " for this write", step);
        }
    }

    private void notePacketLimitUnread(SQLException failure) {
        String why = failure == null ? "no value"
                : EventTrailDiagnostics.safeFailureSummary(failure) + ", code " + failure.getErrorCode();
        if (packetLimitUnreadWarned.compareAndSet(false, true)) {
            LOGGER.warn("EventTrail could not read the database server's max_allowed_packet ({}), so this write sends"
                    + " its log rows one per statement; later failures of this read are logged at debug level", why);
        } else {
            LOGGER.debug("EventTrail could not read the database server's max_allowed_packet ({}); one log row per"
                    + " statement for this write", why);
        }
    }

    /**
     * A row's share of a multi-row INSERT, an upper bound: up to 3 bytes per UTF-16 unit of its payload (UTF-8, or a
     * backslash escape), plus 256 for its other nine values and the SQL around them.
     */
    static long multiRowInsertBytes(SchemaV1Row row) {
        String payload = row.evidencePayload();
        return 256L + 3L * (payload == null ? 0 : payload.length());
    }

    /**
     * The {@code [from, to)} row ranges of a write's log INSERT statements, in row order. One range for all rows
     * (one JDBC batch) unless {@link #multiRowLogInsert}; then at most {@link #MULTI_ROW_INSERT_MAX_ROWS} rows and
     * {@link #MULTI_ROW_INSERT_MAX_BYTES} per range, a row larger than that alone.
     */
    final List<int[]> logInsertParts(List<SchemaV1Row> rows) {
        return logInsertParts(rows, MULTI_ROW_INSERT_MAX_BYTES);
    }

    /**
     * As {@link #logInsertParts(List)}, with at most {@code budgetBytes} counted bytes per range
     * ({@link #multiRowPartBudget}); a row over the budget, or every row when the budget is zero, goes alone.
     */
    final List<int[]> logInsertParts(List<SchemaV1Row> rows, long budgetBytes) {
        if (!multiRowLogInsert()) return List.of(new int[]{0, rows.size()});
        List<int[]> parts = new ArrayList<>();
        int from = 0;
        long bytes = 0L;
        for (int index = 0; index < rows.size(); index++) {
            long rowBytes = multiRowInsertBytes(rows.get(index));
            if (index > from && (index - from == MULTI_ROW_INSERT_MAX_ROWS
                    || bytes + rowBytes > budgetBytes)) {
                parts.add(new int[]{from, index});
                from = index;
                bytes = 0L;
            }
            bytes += rowBytes;
        }
        if (from < rows.size()) parts.add(new int[]{from, rows.size()});
        return parts;
    }

    /**
     * Inserts {@code rows} (in the caller's transaction) as the log INSERT statements of {@link #logInsertParts}, each
     * prepared, registered with {@code seam} for cancellation, timed, run and cleared in turn, and returns the new IDs
     * in row order. Any failure throws, so the caller's transaction rolls back. With multi-row INSERTs and two rows or
     * more, the parts' budget comes from the server's limit read on this same connection first
     * ({@link #sessionPacketLimit}, {@link #multiRowPartBudget}).
     */
    private long[] insertLogRowParts(Connection connection, List<SchemaV1Row> rows, RowRefs refs, NameStatements seam,
                                     Function<PreparedStatement, JdbcShutdownDiagnostics.Execution> execution,
                                     int timeoutSeconds, PacketLimitTransportEvidence evidence) throws SQLException {
        long[] ids = new long[rows.size()];
        long budget = MULTI_ROW_INSERT_MAX_BYTES;
        if (multiRowLogInsert() && rows.size() > 1) {
            // KL-S7 backstop: once the driver's multi-row IDs disagreed, one row per statement from then on.
            budget = multiRowIdsDisagreed.get() ? 0L
                    : multiRowPartBudget(sessionPacketLimit(connection, seam, timeoutSeconds, evidence));
        }
        for (int[] part : logInsertParts(rows, budget)) {
            boolean whole = part[0] == 0 && part[1] == rows.size();
            PreparedStatement statement = prepareLogInsert(connection, part[1] - part[0]);
            try (statement) {
                seam.register(statement);
                statement.setQueryTimeout(timeoutSeconds);
                long[] partIds = insertLogRows(connection, statement,
                        whole ? rows : rows.subList(part[0], part[1]), whole ? refs : refs.slice(part[0], part[1]),
                        execution.apply(statement), timeoutSeconds);
                System.arraycopy(partIds, 0, ids, part[0], partIds.length);
            } finally {
                seam.clear(statement);
            }
        }
        return ids;
    }

    /**
     * Test seam: inserts {@code entries}' log rows (no searchable-name key rows) in one transaction on a pooled
     * connection, exactly as a write's log INSERT statements do, and returns the IDs the driver gave, in row order.
     * Nothing is committed unless every statement gave exactly one ID per row.
     */
    final long[] insertLogRowsForTest(List<AuditRecord> entries) throws SQLException {
        List<SchemaV1Row> rows = new ArrayList<>(entries.size());
        for (AuditRecord record : entries) rows.add(SchemaV1RowCodec.encode(record));
        NameStatements none = new NameStatements() {
            @Override
            public void register(PreparedStatement statement) {
            }

            @Override
            public void clear(PreparedStatement statement) {
            }
        };
        Connection connection = connection();
        Throwable primaryFailure = null;
        boolean releaseConnection = true;
        try {
            int timeoutSeconds = writeQueryTimeoutSeconds();
            RowRefs refs = resolveRowRefs(connection, rows, none, timeoutSeconds);
            boolean oldAutoCommit = connection.getAutoCommit();
            boolean restoreAutoCommit = false;
            Throwable writeFailure = null;
            try {
                connection.setAutoCommit(false);
                restoreAutoCommit = true;
                long[] ids = insertLogRowParts(connection, rows, refs, none, statement -> null, timeoutSeconds, null);
                connection.commit();
                return ids;
            } catch (SQLException | RuntimeException | Error failure) {
                writeFailure = failure;
                if (restoreAutoCommit) {
                    try {
                        connection.rollback();
                    } catch (SQLException | RuntimeException | Error rollbackFailure) {
                        restoreAutoCommit = false;
                        addSuppressedFailure(failure, rollbackFailure);
                    }
                }
                if (!restoreAutoCommit) {
                    // A logical close could return an uncertain transaction to the pool.
                    releaseConnection = false;
                    discardUncertainConnection(connection, failure, true);
                }
                throw failure;
            } finally {
                if (restoreAutoCommit) {
                    try {
                        connection.setAutoCommit(oldAutoCommit);
                    } catch (SQLException | RuntimeException | Error restoreFailure) {
                        releaseConnection = false;
                        Throwable failure = writeFailure == null ? restoreFailure : writeFailure;
                        addSuppressedFailure(failure, restoreFailure);
                        discardUncertainConnection(connection, failure, true);
                        if (writeFailure == null) throw restoreFailure;
                    }
                }
            }
        } catch (SQLException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (releaseConnection) {
                try {
                    connection.close();
                } catch (SQLException | RuntimeException | Error closeFailure) {
                    // A logical close may already have recycled the pool entry before throwing.
                    if (primaryFailure == null) throw closeFailure;
                    addSuppressedFailure(primaryFailure, closeFailure);
                }
            }
        }
    }

    /**
     * SQLite: the IDs of the {@code count} rows the batch just inserted in this transaction. The log table's
     * AUTOINCREMENT gives each new row one more than the largest ID ever used, and the transaction holds the write
     * lock from its first INSERT, so no other row can come between: the IDs are {@code last - count + 1 .. last}.
     * Checked, not assumed: exactly {@code count} rows must hold IDs in that run, or the write is rolled back.
     */
    private long[] lastInsertedIds(Connection connection, int count, int timeoutSeconds) throws SQLException {
        long last;
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(timeoutSeconds);
            try (ResultSet result = statement.executeQuery("SELECT last_insert_rowid()")) {
                if (!result.next()) throw newIdCountFailure(0, count);
                last = result.getLong(1);
            }
        }
        long first = last - count + 1L;
        if (first < 1L) throw newIdCountFailure(0, count);
        try (PreparedStatement check = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + tableName() + " WHERE id >= ? AND id <= ?")) {
            check.setQueryTimeout(timeoutSeconds);
            check.setLong(1, first);
            check.setLong(2, last);
            try (ResultSet result = check.executeQuery()) {
                long found = result.next() ? result.getLong(1) : -1L;
                if (found != count) throw newIdCountFailure((int) Math.max(0L, Math.min(found, count)), count);
            }
        }
        long[] ids = new long[count];
        for (int index = 0; index < count; index++) ids[index] = first + index;
        return ids;
    }

    final String thingKeyInsertSql(int rows) {
        return "INSERT INTO " + thingKeyTableName() + " (log_id, name_id, timestamp) VALUES "
                + String.join(", ", Collections.nCopies(rows, "(?, ?, ?)"));
    }

    /** Keys per names statement (each SELECT or INSERT of the names step binds at most this many keys). */
    static final int NAME_STATEMENT_KEYS = 500;

    /**
     * Rows a lookup's dictionary read of one family may return (own check MINOR-1): its at most two marker keys,
     * {@link #NAME_STATEMENT_KEYS} matching keys, and one more, the key that shows the family overflows.
     */
    static final int RESOLVE_ROW_CAP = NAME_STATEMENT_KEYS + 3;

    /** Name IDs kept in memory: read from committed dictionary rows only, which are never deleted or changed. */
    private static final int NAME_ID_CACHE_SIZE = 100_000;

    private final Map<String, Long> nameIdCache = new LinkedHashMap<>(1_024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > NAME_ID_CACHE_SIZE;
        }
    };

    /** The names step's statement seam: the caller's cancellation registration for each statement. */
    interface NameStatements {
        void register(PreparedStatement statement) throws SQLException;

        void clear(PreparedStatement statement);
    }

    /**
     * The names step of a write (ids addendum B.2), on {@code connection} in auto-commit mode BEFORE the row
     * transaction: every key of {@code keys} gets its dictionary ID. Keys not cached are read; those still missing
     * are inserted if absent (sorted by code point, so concurrent writers take the unique-key locks in one order),
     * committed by auto-commit, and read again by a new statement, which sees a row another writer committed in the
     * meantime. A key without exactly one ID after that fails the write before any row is written; a lock wait or
     * deadlock here is retried like any write (SQLState 40xxx).
     */
    final Map<String, Long> resolveNameIds(Connection connection, Collection<String> keys, NameStatements seam,
                                           int timeoutSeconds) throws SQLException {
        for (String key : keys) {
            // Own check NIT-5: a PAD SPACE collation (MySQL's utf8mb4_bin) would make a key ending in U+0020 equal
            // the same key without it. The dictionary is NO PAD on every backend now (MySQL utf8mb4_0900_bin,
            // PostgreSQL "C", SQLite BINARY), and no stored key ends in a space (name keys are ThingFilter.keyName,
            // trimmed; ID keys match a pattern without spaces; markers are fixed text), so this never fires on real
            // data: it keeps that rule checked instead of assumed, before any statement.
            if (key.endsWith(" ")) {
                throw new SQLException("EventTrail refused a write whose searchable name ends in a space, so the"
                        + " write was not made");
            }
        }
        Map<String, Long> ids = new HashMap<>();
        List<String> missing = new ArrayList<>();
        long epoch = cachedIdsEpoch.get();
        synchronized (nameIdCache) {
            for (String key : new TreeSet<>(keys)) {
                Long cached = nameIdCache.get(key);
                if (cached != null) ids.put(key, cached);
                else missing.add(key);
            }
        }
        if (missing.isEmpty()) return ids;
        if (!connection.getAutoCommit()) {
            throw new SQLException("EventTrail names step needs an auto-commit connection");
        }
        readNameIds(connection, missing, ids, seam, timeoutSeconds);
        List<String> absent = new ArrayList<>();
        for (String key : missing) {
            if (!ids.containsKey(key)) absent.add(key);
        }
        if (!absent.isEmpty()) {
            // TreeSet order above: code point order for these keys (no surrogates below U+FFFF reorder them, and
            // the sort only has to be the same for every writer).
            for (int from = 0; from < absent.size(); from += NAME_STATEMENT_KEYS) {
                List<String> part = absent.subList(from, Math.min(absent.size(), from + NAME_STATEMENT_KEYS));
                PreparedStatement insert = connection.prepareStatement(insertThingNamesSql(part.size()));
                try (insert) {
                    seam.register(insert);
                    insert.setQueryTimeout(timeoutSeconds);
                    int i = 1;
                    for (String key : part) {
                        if (usesServerIdColumn()) insert.setString(i++, serverId);
                        insert.setString(i++, key);
                    }
                    insert.executeUpdate();
                } finally {
                    seam.clear(insert);
                }
            }
            readNameIds(connection, absent, ids, seam, timeoutSeconds);
        }
        for (String key : missing) {
            if (!ids.containsKey(key)) {
                throw new SQLException("EventTrail could not read the searchable-name ID of a write, so the write"
                        + " was not made");
            }
        }
        synchronized (nameIdCache) {
            // C3: kept only when no forget came in between.
            if (cachedIdsEpoch.get() == epoch) {
                for (String key : missing) nameIdCache.put(key, ids.get(key));
            }
        }
        return ids;
    }

    /** Test seam: forgets every cached name ID (a test that rebuilds the dictionary under a running storage). */
    final void clearNameIdCacheForTest() {
        synchronized (nameIdCache) {
            nameIdCache.clear();
        }
    }

    /** Reads the dictionary IDs of {@code keys} (those present) into {@code ids}; a key read twice fails. */
    private void readNameIds(Connection connection, List<String> keys, Map<String, Long> ids, NameStatements seam,
                             int timeoutSeconds) throws SQLException {
        for (int from = 0; from < keys.size(); from += NAME_STATEMENT_KEYS) {
            List<String> part = keys.subList(from, Math.min(keys.size(), from + NAME_STATEMENT_KEYS));
            StringBuilder sql = new StringBuilder("SELECT name_id, thing_key FROM ").append(thingNameTableName())
                    .append(" WHERE ");
            // Advisor condition C2: the server id compared byte for byte, like the six list columns.
            if (usesServerIdColumn()) sql.append("server_id = ").append(listTextParameterSql()).append(" AND ");
            sql.append("thing_key IN (");
            for (int index = 0; index < part.size(); index++) {
                sql.append(index == 0 ? "" : ", ").append(thingKeyParameterSql());
            }
            sql.append(')');
            PreparedStatement select = connection.prepareStatement(sql.toString());
            try (select) {
                seam.register(select);
                select.setQueryTimeout(timeoutSeconds);
                int i = 1;
                if (usesServerIdColumn()) select.setString(i++, serverId);
                for (String key : part) select.setString(i++, key);
                Set<String> wanted = new HashSet<>(part);
                try (ResultSet result = select.executeQuery()) {
                    while (result.next()) {
                        long id = result.getLong(1);
                        String key = result.getString(2);
                        // Exact text only: a collation that matched another spelling would be a wrong ID.
                        if (!wanted.contains(key)) continue;
                        if (ids.put(key, id) != null) {
                            throw new SQLException("EventTrail searchable-name dictionary holds a name twice");
                        }
                    }
                }
            } finally {
                seam.clear(select);
            }
        }
    }

    /** Each row's keys ({@link ThingKeys#storedRowKeys}), decoded with the read path's codec, in row order. */
    private List<List<String>> thingKeysOf(List<SchemaV1Row> rows) {
        List<List<String>> keys = new ArrayList<>(rows.size());
        for (SchemaV1Row row : rows) {
            keys.add(ThingKeys.storedRowKeys(payloadCodec, row.actionCode(), row.subjectIdentity(),
                    row.evidencePayload()));
        }
        return keys;
    }

    private static boolean hasThingKeys(List<List<String>> keys) {
        for (List<String> rowKeys : keys) {
            if (!rowKeys.isEmpty()) return true;
        }
        return false;
    }

    /**
     * Inserts {@code rows} with {@code statement} (from {@link #prepareLogInsert(Connection, int)} for this many rows,
     * already registered and timed) and returns their new IDs in row order: one multi-row INSERT when
     * {@link #multiRowLogInsert}, else one JDBC batch. Throws, so the transaction rolls back, unless the database
     * reports exactly one row per row and the driver gives exactly one ID per row. Package-private for tests.
     */
    long[] insertLogRows(Connection connection, PreparedStatement statement, List<SchemaV1Row> rows,
                         RowRefs refs, JdbcShutdownDiagnostics.Execution execution, int timeoutSeconds)
            throws SQLException {
        long[] ids = new long[rows.size()];
        int[] results = null;
        int inserted = -1;
        boolean multiRow = multiRowLogInsert();
        JdbcShutdownDiagnostics.enter(execution, timeoutSeconds);
        try {
            if (multiRow) {
                int parameter = 1;
                for (int index = 0; index < rows.size(); index++) {
                    parameter = bindLogRow(statement, rows.get(index), refs, index, parameter);
                }
                inserted = statement.executeUpdate();
            } else {
                for (int index = 0; index < rows.size(); index++) {
                    bindLogRow(statement, rows.get(index), refs, index, 1);
                    statement.addBatch();
                }
                results = statement.executeBatch();
            }
        } catch (SQLException | RuntimeException | Error failure) {
            JdbcShutdownDiagnostics.returned(execution, failure);
            throw failure;
        }
        JdbcShutdownDiagnostics.returned(execution, null);
        if (multiRow) {
            if (inserted != rows.size()) {
                throw new SQLException("EventTrail write reported " + inserted + " of " + rows.size()
                        + " rows, so the write was rolled back");
            }
        } else {
            requireNoFailedElement(results);
        }
        if (!logIdsFromGeneratedKeys()) return lastInsertedIds(connection, rows.size(), timeoutSeconds);
        int read = 0;
        try (ResultSet generated = statement.getGeneratedKeys()) {
            while (generated.next()) {
                if (read == ids.length) throw newIdCountFailure(read + 1, ids.length);
                ids[read] = generated.getLong(1);
                if (generated.wasNull()) throw newIdCountFailure(read, ids.length);
                read++;
            }
        }
        if (read != ids.length) throw newIdCountFailure(read, ids.length);
        if (multiRow) requireIdsStepByOne(ids);
        return ids;
    }

    /**
     * KL-S7 backstop: one multi-row INSERT, run after its session's auto_increment_increment was read as 1, stores
     * consecutive IDs. A driver that still steps by another value (the one it read when the connection was made) gives
     * IDs of other rows: refuse them before any key row is written, so the transaction rolls back, and send every later
     * write one row per statement.
     */
    private void requireIdsStepByOne(long[] ids) throws SQLException {
        for (int index = 1; index < ids.length; index++) {
            if (ids[index] == ids[0] + index) continue;
            if (multiRowIdsDisagreed.compareAndSet(false, true)) {
                LOGGER.warn("EventTrail's database driver gave new row IDs that do not step by 1 ({} then {}), so that"
                        + " write was rolled back to be written again, and EventTrail now writes its log rows one per"
                        + " statement until it restarts", ids[0], ids[index]);
            }
            throw new SQLException("EventTrail could not read the new row IDs of a write (IDs " + ids[0] + " then "
                    + ids[index] + " at row " + index + ", not one apart), so the write was rolled back");
        }
    }

    private static SQLException newIdCountFailure(int read, int rows) {
        return new SQLException("EventTrail could not read the new row IDs of a write (" + read + " of " + rows
                + "), so the write was rolled back");
    }

    /**
     * One log row from parameter {@code first} on: its list ids from the list step ({@link #resolveRowRefs}), its
     * position, time and payload. Returns the next row's first parameter.
     */
    private int bindLogRow(PreparedStatement statement, SchemaV1Row row, RowRefs refs, int index, int first)
            throws SQLException {
        int i = first;
        if (usesServerIdColumn()) statement.setLong(i++, refs.server());
        statement.setLong(i++, row.timestamp());
        statement.setInt(i++, Math.toIntExact(refs.action()[index]));
        statement.setLong(i++, refs.player()[index]);
        statement.setLong(i++, refs.world()[index]);
        statement.setInt(i++, row.x());
        statement.setInt(i++, row.y());
        statement.setInt(i++, row.z());
        if (refs.block()[index] < 0L) statement.setNull(i++, Types.INTEGER);
        else statement.setLong(i++, refs.block()[index]);
        statement.setString(i++, row.evidencePayload());
        return i;
    }

    /** Key rows per multi-row INSERT of {@link #insertThingKeys} (3 bound values each). */
    static final int KEY_INSERT_ROWS = 300;

    /**
     * Inserts the key rows of {@code rows} (one per key: the row's ID, the key's name ID, the row's timestamp) in the
     * caller's transaction, as multi-row INSERTs (not a JDBC batch, so a driver's batch reporting stays the log
     * INSERT's alone). Every statement must report exactly its row count.
     */
    private void insertThingKeys(Connection connection, List<SchemaV1Row> rows, List<List<String>> keys,
                                 Map<String, Long> nameIds, long[] ids, NameStatements seam, int timeoutSeconds)
            throws SQLException {
        List<long[]> keyRows = new ArrayList<>();
        for (int r = 0; r < rows.size(); r++) {
            for (String key : keys.get(r)) {
                Long nameId = nameIds.get(key);
                if (nameId == null) throw new SQLException("EventTrail write is missing a searchable-name ID");
                keyRows.add(new long[]{ids[r], nameId, rows.get(r).timestamp()});
            }
        }
        for (int from = 0; from < keyRows.size(); from += KEY_INSERT_ROWS) {
            List<long[]> part = keyRows.subList(from, Math.min(keyRows.size(), from + KEY_INSERT_ROWS));
            PreparedStatement insert = connection.prepareStatement(thingKeyInsertSql(part.size()));
            try (insert) {
                seam.register(insert);
                insert.setQueryTimeout(timeoutSeconds);
                int i = 1;
                for (long[] keyRow : part) {
                    insert.setLong(i++, keyRow[0]);
                    insert.setLong(i++, keyRow[1]);
                    insert.setLong(i++, keyRow[2]);
                }
                int inserted = insert.executeUpdate();
                if (inserted != part.size()) {
                    throw new SQLException("EventTrail searchable-name write reported " + inserted + " of "
                            + part.size() + " rows, so the write was rolled back");
                }
            } finally {
                seam.clear(insert);
            }
        }
    }

    private static Set<String> distinctKeys(List<List<String>> keys) {
        Set<String> distinct = new HashSet<>();
        for (List<String> rowKeys : keys) distinct.addAll(rowKeys);
        return distinct;
    }

    private static void requireNoFailedElement(int[] results) throws BatchUpdateException {
        for (int result : results) {
            if (result == Statement.EXECUTE_FAILED) {
                throw new BatchUpdateException("JDBC driver reported a failed EventTrail batch element", results);
            }
        }
    }

    @Override
    public final List<AuditRecord> queryPosition(BlockPos pos, String world, int limit) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        return readEntries(() -> {
            StringBuilder sql = selectBase().append(" WHERE ");
            List<Object> params = new ArrayList<>();
            appendServerFilter(sql, params, "lg.");
            appendWorldRef(sql, params, world);
            sql.append(" AND pos_x = ? AND pos_y = ? AND pos_z = ? ORDER BY timestamp DESC, id DESC LIMIT ?");
            params.add(x);
            params.add(y);
            params.add(z);
            params.add(limit);
            return new ReadParts(sql.toString(), params);
        });
    }

    @Override
    public final List<AuditRecord> queryRadius(BlockPos pos, String world, int radius, int limit) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        return readEntries(() -> {
            StringBuilder sql = selectBase().append(" WHERE ");
            List<Object> params = new ArrayList<>();
            appendServerFilter(sql, params, "lg.");
            appendWorldRef(sql, params, world);
            sql.append(" AND pos_x BETWEEN ? AND ? AND pos_y BETWEEN ? AND ? AND pos_z BETWEEN ? AND ? ")
                    .append("ORDER BY timestamp DESC, id DESC LIMIT ?");
            params.add(x - radius);
            params.add(x + radius);
            params.add(y - radius);
            params.add(y + radius);
            params.add(z - radius);
            params.add(z + radius);
            params.add(limit);
            return new ReadParts(sql.toString(), params);
        });
    }

    @Override
    public final List<AuditRecord> queryPlayer(String playerUuid, int limit) {
        return readEntries(() -> {
            StringBuilder sql = selectBase().append(" WHERE ");
            List<Object> params = new ArrayList<>();
            appendServerFilter(sql, params, "lg.");
            appendPlayerUuidRefs(sql, params, playerUuid);
            sql.append(" ORDER BY timestamp DESC, id DESC LIMIT ?");
            params.add(limit);
            return new ReadParts(sql.toString(), params);
        });
    }

    @Override
    public final List<AuditRecord> queryTimeRange(long startTime, long endTime, int limit) {
        return readEntries(() -> {
            StringBuilder sql = selectBase().append(" WHERE ");
            List<Object> params = new ArrayList<>();
            appendServerFilter(sql, params, "lg.");
            sql.append("timestamp BETWEEN ? AND ? ORDER BY timestamp DESC, id DESC LIMIT ?");
            params.add(startTime);
            params.add(endTime);
            params.add(limit);
            return new ReadParts(sql.toString(), params);
        });
    }

    @Override
    public final AdvancedQueryResult queryAdvanced(AdvancedQuery query) {
        return runRead(() -> executeAdvancedQuery(query));
    }

    @Override
    public final long captureHighWaterMark() {
        return runRead(this::executeHighWaterMarkQuery);
    }

    /**
     * Explosion split (design-02 3.1; Advisor M-6 a, b, d, e): the part rows stamped {@code partTimestamp} on this
     * server whose id is at most {@code maxIdInclusive} (the lookup page's id mark), in id order, at most
     * {@code limit}. The action is bound as its stored code. Runs on a read worker and waits at most
     * {@link #EXPLOSION_PART_READ_WAIT_LIMIT_MILLIS} for one; the caller treats any failure as "not checked".
     */
    @Override
    public final List<AuditRecord> explosionParts(long partTimestamp, long maxIdInclusive, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        return runRead(() -> {
            List<AuditRecord> entries = new ArrayList<>();
            try (Connection connection = connection()) {
                // Built after the borrow, which forgets cached ids on a new physical connection (see readEntries).
                ReadParts query = buildExplosionPartsQuery(partTimestamp, maxIdInclusive, limit);
                try (PreparedStatement ps = connection.prepareStatement(query.sql())) {
                    int readLimitSeconds = lookupReadTimeLimit(ps);
                    bind(ps, query.params());
                    withActiveReadStatement(ps, readLimitSeconds, () -> {
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) entries.add(mapRow(rs));
                            return null;
                        }
                    });
                }
            }
            return entries;
        }, EXPLOSION_PART_READ_WAIT_LIMIT_MILLIS);
    }

    /** M-6 e: a verdict read waits this long for a free read worker, then reads "not checked". */
    static final long EXPLOSION_PART_READ_WAIT_LIMIT_MILLIS = 2_000L;

    ReadParts buildExplosionPartsQuery(long partTimestamp, long maxIdInclusive, int limit) {
        StringBuilder sql = selectBase().append(" WHERE ");
        List<Object> params = new ArrayList<>();
        appendServerFilter(sql, params, "lg.");
        appendActions(sql, params, List.of(AuditAction.EXPLOSION));
        sql.append(" AND timestamp = ? AND block_state = ").append(listTextParameterSql())
                .append(" AND id <= ? ORDER BY id ASC LIMIT ?");
        params.add(partTimestamp);
        params.add(io.github.betapetey.eventtrail.events.block.ExplosionPartText.TECHNICAL_IDENTITY);
        params.add(maxIdInclusive);
        params.add(limit);
        return new ReadParts(sql.toString(), List.copyOf(params));
    }

    record ReadParts(String sql, List<Object> params) {}

    private long executeHighWaterMarkQuery() throws Exception {
        try (Connection connection = connection()) {
            // Built after the borrow, which forgets cached ids on a new physical connection (see readEntries).
            HighWaterParts highWater = buildHighWaterQuery();
            try (PreparedStatement statement = connection.prepareStatement(highWater.sql)) {
                int readLimitSeconds = lookupReadTimeLimit(statement);
                bind(statement, highWater.params);
                return withActiveReadStatement(statement, readLimitSeconds, () -> {
                    try (ResultSet result = statement.executeQuery()) {
                        return result.next() ? Math.max(0L, result.getLong(1)) : 0L;
                    }
                });
            }
        }
    }

    /**
     * The newest stored action time among the rows retention can delete: this server's rows on MySQL and
     * PostgreSQL, every row on SQLite. One indexed MAX read on a read worker; empty when no such row is stored.
     */
    @Override
    public final java.util.OptionalLong newestTimestamp() {
        return runRead(() -> {
            try (Connection connection = connection()) {
                // Built after the borrow, which forgets cached ids on a new physical connection (see readEntries).
                ReadParts newest = buildNewestTimestampQuery();
                try (PreparedStatement statement = connection.prepareStatement(newest.sql())) {
                    int readLimitSeconds = lookupReadTimeLimit(statement);
                    bind(statement, newest.params());
                    return withActiveReadStatement(statement, readLimitSeconds, () -> {
                        try (ResultSet result = statement.executeQuery()) {
                            if (!result.next()) return java.util.OptionalLong.empty();
                            long value = result.getLong(1);
                            return result.wasNull() ? java.util.OptionalLong.empty()
                                    : java.util.OptionalLong.of(value);
                        }
                    });
                }
            }
        });
    }

    ReadParts buildNewestTimestampQuery() {
        StringBuilder sql = new StringBuilder("SELECT MAX(timestamp) FROM ").append(tableName());
        List<Object> params = new ArrayList<>();
        if (usesServerIdColumn()) {
            sql.append(" WHERE server_ref = ");
            appendServerRefValue(sql, params);
        }
        return new ReadParts(sql.toString(), List.copyOf(params));
    }

    HighWaterParts buildHighWaterQuery() {
        StringBuilder sql = new StringBuilder("SELECT COALESCE(MAX(id), 0) FROM ").append(tableName());
        List<Object> params = new ArrayList<>();
        if (usesServerIdColumn()) {
            sql.append(" WHERE server_ref = ");
            appendServerRefValue(sql, params);
        }
        return new HighWaterParts(sql.toString(), List.copyOf(params));
    }

    private AdvancedQueryResult executeAdvancedQuery(AdvancedQuery query) throws Exception {
        try (Connection connection = connection()) {
            // Built after the borrow, which forgets cached ids on a new physical connection (see readEntries).
            WhereParts where = buildAdvancedWhere(query);
            boolean originalAutoCommit = connection.getAutoCommit();
            int originalIsolation = connection.getTransactionIsolation();
            Exception queryFailure = null;
            try {
                int consistentIsolation = consistentReadTransactionIsolation();
                if (originalIsolation != consistentIsolation) {
                    connection.setTransactionIsolation(consistentIsolation);
                }
                if (originalAutoCommit) connection.setAutoCommit(false);

                if (where.keyedFamilies() != null) {
                    // Ids design C: the keyed families' name ids, read on the dictionary in this transaction. A
                    // family with no matching key and no marker key matches no row: 0 rows, no row query.
                    Map<ThingKeys.Family, ResolvedFamily> resolved =
                            resolveKeyedFamilies(connection, where.keyedFamilies());
                    if (resolved.values().stream().anyMatch(ResolvedFamily::matchesNothing)) {
                        connection.commit();
                        return new AdvancedQueryResult(0L, List.of(), 1, 1);
                    }
                    where = buildAdvancedWhere(query, resolved);
                }
                if (where.javaChecked()) {
                    AdvancedQueryResult checked = executeJavaCheckedQuery(connection, where, query);
                    connection.commit();
                    return checked;
                }
                // Name-column design 2: a keyed search probes for unreadable parts first, then counts and reads its
                // page from the keys (driven by them when there is no position or player filter).
                KeyedThings keyed = where.keyed();
                if (keyed != null && keyed.probeSql() != null) probeUnreadableKeys(connection, keyed);
                // DB size A: the COUNT joins only the lists its filters name.
                String rowSource = keyed != null && keyed.drives()
                        ? logSource(keyed.driveFromSql(), keyed.driveWhereSql()) + keyed.driveFromSql()
                                + keyed.driveWhereSql()
                        : logSource(where.sql) + where.sql;
                List<Object> rowParams = keyed != null && keyed.drives() ? keyed.driveParams() : where.params;
                long total;
                String countSql = keyed != null && keyed.keyCountSql() != null ? keyed.keyCountSql()
                        : "SELECT COUNT(*) FROM " + rowSource;
                List<Object> countParams = keyed != null && keyed.keyCountSql() != null ? keyed.keyCountParams()
                        : rowParams;
                try (PreparedStatement count = connection.prepareStatement(countSql)) {
                    int readLimitSeconds = lookupReadTimeLimit(count);
                    bind(count, countParams);
                    total = withActiveReadStatement(count, readLimitSeconds, () -> {
                        try (ResultSet rs = count.executeQuery()) {
                            return rs.next() ? rs.getLong(1) : 0L;
                        }
                    });
                }
                afterAdvancedCount(connection, total);

                int perPage = Math.max(1, query.perPage());
                int totalPages = total == 0L ? 1 : (int)Math.min(Integer.MAX_VALUE, (total + perPage - 1L) / perPage);
                int page = Math.max(1, Math.min(query.page(), totalPages));
                List<AuditRecord> entries = new ArrayList<>();

                if (total > 0L) {
                    long offset = (long)(page - 1) * perPage;
                    String selectSql = selectBase() + (keyed != null && keyed.drives()
                            ? keyed.driveFromSql() + keyed.driveWhereSql() : where.sql)
                            + " ORDER BY timestamp DESC, id DESC LIMIT ? OFFSET ?";
                    try (PreparedStatement select = connection.prepareStatement(selectSql)) {
                        int readLimitSeconds = lookupReadTimeLimit(select);
                        int i = bind(select, rowParams);
                        select.setInt(i++, perPage);
                        select.setLong(i, offset);
                        withActiveReadStatement(select, readLimitSeconds, () -> {
                            try (ResultSet rs = select.executeQuery()) {
                                while (rs.next()) entries.add(mapRow(rs));
                                return null;
                            }
                        });
                    }
                }

                connection.commit();
                return new AdvancedQueryResult(total, entries, page, totalPages);
            } catch (Exception failure) {
                queryFailure = failure;
                rollbackReadTransaction(connection, failure);
                throw failure;
            } finally {
                restoreReadConnectionState(
                        connection, originalAutoCommit, originalIsolation, queryFailure);
            }
        }
    }

    /** T31-R4: candidate rows read by one statement of the Java-checked scan. */
    private static final int CANDIDATE_CHUNK_ROWS = 1_000;

    /** T31-R4 test seam: candidate rows per chunk statement. */
    int candidateChunkRows() {
        return CANDIDATE_CHUNK_ROWS;
    }

    /** T31-R4 test seam: the clock of the Java-checked scan's time budget. */
    long candidateScanNanoTime() {
        return System.nanoTime();
    }

    /**
     * T31-R4: a lookup with a text filter that SQL cannot decide exactly (a non-ASCII needle, or any text filter
     * after a failed self-test). SQL returns the candidate rows in lookup order in chunks of
     * {@link #candidateChunkRows()} rows, each chunk starting after the last row of the one before (keyset on
     * timestamp and id, the lookup order), and SearchFold.TextCheck decides each row, so the count and the pages
     * follow one rule on every backend. Runs in the caller's consistent read transaction, so every chunk reads
     * the same snapshot, and keeps only the ids of the requested page and of the latest page, so an
     * out-of-range page clamps to the last page exactly as on the SQL path.
     *
     * <p>Time limit (lookup-lane-01 review-01 MAJOR-1): the whole scan has one budget, the query timeout,
     * counted from the start of this method. No fetch size is set, so Connector/J and pgjdbc read each chunk's
     * whole result inside execute, where the statement's query timeout (set to the budget left) and the shutdown
     * cancel both apply; a streamed or cursor read would be outside both. The budget is also checked before each
     * chunk and at each row, and a spent budget throws SQLTimeoutException, classed TIMEOUT. On SQLite, whose
     * query timeout is a busy timeout only, the row check is the limit, as for the other SQLite lookup reads.
     *
     * <p>Partial result (search-partial-f1-01, Owner 9:47 PM 12-02): once at least one row was checked, running out
     * of time (the budget check, or a read timeout of a chunk statement, {@link EventTrailDiagnostics#isReadTimeout})
     * no longer fails the lookup: the result is built from the rows found so far, with
     * {@link AdvancedQueryResult#searchedBackTo()} set to the timestamp of the last row checked. Each chunk statement
     * runs after a savepoint; after a database cancel the transaction is rolled back to that savepoint only
     * (PostgreSQL aborts the transaction; the savepoint rollback clears that and keeps the snapshot), so the page's
     * rows are read in the same snapshot the scan counted them in. Should the page read still come back short of the
     * ids it asked for, the lookup fails with the time limit it ran into ("search did not finish"), never a broken
     * screen. Each partial lookup writes one INFO log line ({@link #partialLookupLogLine}). With no row checked the
     * lookup still fails as TIMEOUT; a read canceled because storage is stopping still fails.</p>
     *
     * <p>The exact-name filter ({@link LoggedNameFilter}) uses the same scan: its SQL part is only a necessary
     * condition, and each candidate also passes only when its decoded logged name equals the typed name. A row
     * must pass the text check (when there is one) and the name check (when there is one). A candidate the
     * read path's codec cannot decode consistently fails the lookup as a data-read failure, as {@link #mapRow}
     * does for the same row (lane xn r2, review-01 MINOR-2), rather than being counted as "no match".</p>
     */
    private AdvancedQueryResult executeJavaCheckedQuery(Connection connection, WhereParts where, AdvancedQuery query)
            throws Exception {
        SearchFold.TextCheck check = where.textCheck();
        LoggedNameFilter nameCheck = where.nameCheck();
        ThingFilters thingCheck = where.thingCheck();
        int perPage = Math.max(1, query.perPage());
        int requestedPage = Math.max(1, query.page());
        int chunkRows = Math.max(1, candidateChunkRows());
        int budgetSeconds = EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get();
        long deadline = candidateScanNanoTime() + TimeUnit.SECONDS.toNanos(budgetSeconds);
        // The text check's columns first, in its order (TextCheck.matches reads them by position), then any
        // column the name check or the thing check needs that is not already read.
        List<String> readColumns = new ArrayList<>(check == null ? List.of() : check.columns());
        int textColumns = readColumns.size();
        if (nameCheck != null) {
            for (String column : LoggedNameFilter.COLUMNS) {
                if (!readColumns.contains(column)) readColumns.add(column);
            }
        }
        if (thingCheck != null) {
            for (String column : ThingFilters.COLUMNS) {
                if (!readColumns.contains(column)) readColumns.add(column);
            }
        }
        int actionColumn = readColumns.indexOf("action_type");
        int subjectColumn = readColumns.indexOf("block_state");
        int payloadColumn = readColumns.indexOf("extra_data");
        StringBuilder candidates = new StringBuilder("SELECT id, timestamp");
        for (String column : readColumns) candidates.append(", ").append(column);
        candidates.append(" FROM ").append(logSource(where.sql, String.join(" ", readColumns))).append(where.sql);
        String firstChunkSql = candidates + " ORDER BY timestamp DESC, id DESC LIMIT ?";
        String nextChunkSql = candidates + " AND timestamp <= ? AND (timestamp < ? OR id < ?)"
                + " ORDER BY timestamp DESC, id DESC LIMIT ?";
        CandidateScan scan = new CandidateScan(perPage, requestedPage);
        List<String> stored = new ArrayList<>();
        Exception partialCause = null;
        Savepoint chunkSavepoint = null;
        try {
            int rowsInChunk;
            do {
                int chunkTimeoutSeconds = remainingScanSeconds(deadline, budgetSeconds);
                boolean firstChunk = !scan.positioned;
                try (PreparedStatement chunk =
                             connection.prepareStatement(firstChunk ? firstChunkSql : nextChunkSql)) {
                    chunk.setQueryTimeout(chunkTimeoutSeconds);
                    int index = bind(chunk, where.params);
                    if (!firstChunk) {
                        chunk.setLong(index++, scan.lastTimestamp);
                        chunk.setLong(index++, scan.lastTimestamp);
                        chunk.setLong(index++, scan.lastId);
                    }
                    chunk.setInt(index, chunkRows);
                    // A database cancel of this chunk rolls back to here only, so the scan's snapshot (taken by an
                    // earlier chunk) is kept for the page read (search-partial-f1-01 own check MINOR-1).
                    chunkSavepoint = connection.setSavepoint();
                    rowsInChunk = withActiveReadStatement(chunk, chunkTimeoutSeconds, () -> {
                        int rows = 0;
                        try (ResultSet rs = executeCandidateChunk(connection, chunk)) {
                            while (rs.next()) {
                                // Checked before the row is taken, so scan.lastTimestamp is always a row whose
                                // check finished.
                                remainingScanSeconds(deadline, budgetSeconds);
                                rows++;
                                long id = rs.getLong(1);
                                scan.position(rs.getLong(2), id);
                                stored.clear();
                                for (int column = 0; column < readColumns.size(); column++) {
                                    stored.add(rs.getString(column + 3));
                                }
                                boolean matches = check == null || check.matches(stored.subList(0, textColumns));
                                if (matches && nameCheck != null) {
                                    matches = nameCheck.matches(payloadCodec, stored.get(actionColumn),
                                            stored.get(subjectColumn), stored.get(payloadColumn));
                                }
                                if (matches && thingCheck != null) {
                                    matches = thingCheck.matchesRow(payloadCodec, stored.get(actionColumn),
                                            stored.get(subjectColumn), stored.get(payloadColumn),
                                            query.itemBlocks());
                                }
                                if (matches) scan.match(id);
                            }
                        }
                        return rows;
                    });
                }
                Savepoint finished = chunkSavepoint;
                chunkSavepoint = null;
                connection.releaseSavepoint(finished);
            } while (rowsInChunk == chunkRows);
        } catch (Exception failure) {
            // search-partial-f1-01 (Owner 9:47 PM 12-02): a search that ran out of time after checking some rows
            // shows what it found, marked partial, never a bare "0 results". Nothing checked keeps the TIMEOUT
            // failure; any other failure, and a read canceled because storage is stopping, still fails the lookup.
            if (!scan.positioned || !EventTrailDiagnostics.isReadTimeout(failure) || currentReadCanceled()) {
                throw failure;
            }
            boolean databaseCancel = !(failure instanceof ScanBudgetSpentException);
            // A database cancel with no chunk savepoint to return to (it came from outside a chunk statement)
            // cannot keep the scan's snapshot, so it fails the lookup as it did before partial results.
            if (databaseCancel && chunkSavepoint == null) throw failure;
            try {
                if (databaseCancel) {
                    // The database canceled a chunk statement (PostgreSQL has aborted the transaction): roll back
                    // to the chunk's savepoint, which clears the aborted state and keeps the transaction and its
                    // snapshot, so the page's rows are read in the snapshot the scan counted them in.
                    connection.rollback(chunkSavepoint);
                }
                if (chunkSavepoint != null) connection.releaseSavepoint(chunkSavepoint);
            } catch (SQLException savepointFailure) {
                // The caller rolls the transaction back and restores or evicts the connection.
                failure.addSuppressed(savepointFailure);
                throw failure;
            }
            partialCause = failure;
        }
        afterAdvancedCount(connection, scan.total);
        long total = scan.total;
        int totalPages = total == 0L ? 1 : (int) Math.min(Integer.MAX_VALUE, (total + perPage - 1L) / perPage);
        int page = Math.max(1, Math.min(query.page(), totalPages));
        List<Long> ids = page == requestedPage ? scan.requested : scan.latest;
        List<AuditRecord> entries = new ArrayList<>();
        if (!ids.isEmpty()) {
            String selectSql = selectBase() + " WHERE id IN (" + placeholders(ids.size()) + ")"
                    + " ORDER BY timestamp DESC, id DESC";
            try (PreparedStatement select = connection.prepareStatement(selectSql)) {
                int readLimitSeconds = lookupReadTimeLimit(select);
                bind(select, new ArrayList<>(ids));
                withActiveReadStatement(select, readLimitSeconds, () -> {
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) entries.add(mapRow(rs));
                        return null;
                    }
                });
            }
        }
        if (partialCause == null) return new AdvancedQueryResult(total, entries, page, totalPages);
        if (entries.size() < ids.size()) {
            // Belt and braces (own check MINOR-1 b): a page short of the rows the scan counted cannot be shown
            // (the screen's page window rejects it), so the lookup fails with the time limit it ran into and the
            // moderator sees "search did not finish" instead of no screen at all.
            throw partialCause;
        }
        LOGGER.info(partialLookupLogLine(getBackendName(), budgetSeconds,
                partialCause instanceof ScanBudgetSpentException, total, scan.lastTimestamp));
        return new AdvancedQueryResult(total, entries, page, totalPages, scan.lastTimestamp);
    }

    /**
     * search-partial-f1-01 NIT-5: the one INFO line a partial lookup writes. It names the backend, the time limit,
     * what stopped the scan, the matches kept and how far back the scan read; it carries nothing the player typed.
     */
    static String partialLookupLogLine(String backend, int budgetSeconds, boolean stoppedByBudgetCheck,
            long matches, long searchedBackToMillis) {
        return "EventTrail " + backend + " lookup with a text or name filter ran past its " + budgetSeconds
                + " s query time limit (" + (stoppedByBudgetCheck ? "scan time check" : "database canceled the read")
                + "); showing " + matches + " match(es) found, searched back to "
                + java.time.Instant.ofEpochMilli(searchedBackToMillis) + " (" + searchedBackToMillis
                + " ms); older rows NOT searched";
    }

    /**
     * search-partial-f1-01 test seam: runs one candidate chunk statement. A test may throw a database cancel here
     * (a timeout SQLException inside a chunk), as a driver does when the chunk's query timeout fires.
     */
    ResultSet executeCandidateChunk(Connection connection, PreparedStatement chunk) throws SQLException {
        CandidateChunkRunner runner = candidateChunkForTest;
        return runner == null ? chunk.executeQuery() : runner.run(connection, chunk);
    }

    /**
     * search-partial-f1-01 test seam for the final MySQL and PostgreSQL storages, which a test cannot subclass (DB
     * suite): when set, runs each candidate chunk statement instead of {@code chunk.executeQuery()}. Null in
     * production.
     */
    volatile CandidateChunkRunner candidateChunkForTest;

    /** Runs one candidate chunk statement on the read transaction's connection (test seam). */
    @FunctionalInterface
    interface CandidateChunkRunner {
        ResultSet run(Connection connection, PreparedStatement chunk) throws SQLException;
    }

    /** True when this thread's read was canceled because storage is stopping (not a time limit). */
    private boolean currentReadCanceled() {
        ReadOperation operation = currentReadOperation.get();
        return operation != null && operation.isCanceled();
    }

    /** Seconds left of the scan budget (at least 1, rounded up); throws once the budget is spent. */
    private int remainingScanSeconds(long deadline, int budgetSeconds) throws SQLTimeoutException {
        long remaining = deadline - candidateScanNanoTime();
        if (remaining <= 0L) {
            throw new ScanBudgetSpentException(
                    "EventTrail lookup check (text or name filter) ran past the " + budgetSeconds
                            + " s query time limit");
        }
        return (int) Math.max(1L, (remaining + 999_999_999L) / 1_000_000_000L);
    }

    /** The scan's own budget check ran out (no statement failed, so the read transaction is still usable). */
    private static final class ScanBudgetSpentException extends SQLTimeoutException {
        private ScanBudgetSpentException(String message) {
            super(message);
        }
    }

    /** The Java-checked scan's state: matches so far, the two kept pages of ids, and the last row read. */
    private static final class CandidateScan {
        private final int perPage;
        private final int requestedPage;
        private final List<Long> requested = new ArrayList<>();
        private List<Long> latest = new ArrayList<>();
        private long total;
        private boolean positioned;
        private long lastTimestamp;
        private long lastId;

        private CandidateScan(int perPage, int requestedPage) {
            this.perPage = perPage;
            this.requestedPage = requestedPage;
        }

        private void position(long timestamp, long id) {
            positioned = true;
            lastTimestamp = timestamp;
            lastId = id;
        }

        private void match(long id) {
            if (total % perPage == 0L) latest = new ArrayList<>();
            latest.add(id);
            total++;
            if ((total - 1L) / perPage + 1L == requestedPage) requested.add(id);
        }
    }

    private static void rollbackReadTransaction(Connection connection, Exception failure) {
        try {
            if (!connection.getAutoCommit()) connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static void restoreReadConnectionState(
            Connection connection,
            boolean originalAutoCommit,
            int originalIsolation,
            Exception queryFailure) throws SQLException {
        SQLException restorationFailure = null;
        try {
            if (!connection.isClosed() && connection.getTransactionIsolation() != originalIsolation) {
                connection.setTransactionIsolation(originalIsolation);
            }
        } catch (SQLException failure) {
            restorationFailure = failure;
        }
        try {
            if (!connection.isClosed() && connection.getAutoCommit() != originalAutoCommit) {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException failure) {
            if (restorationFailure == null) restorationFailure = failure;
            else restorationFailure.addSuppressed(failure);
        }
        if (restorationFailure != null) {
            if (queryFailure != null) queryFailure.addSuppressed(restorationFailure);
            else throw restorationFailure;
        }
    }

    WhereParts buildAdvancedWhere(AdvancedQuery query) {
        return buildAdvancedWhere(query, null);
    }

    /**
     * The lookup's WHERE. {@code resolved} (ids design C): each keyed family's ids on the names dictionary, read in the
     * lookup's transaction; null before they are read, when every family is the dictionary subquery instead (the same
     * rows).
     */
    WhereParts buildAdvancedWhere(AdvancedQuery query, Map<ThingKeys.Family, ResolvedFamily> resolved) {
        StringBuilder where = new StringBuilder(" WHERE ");
        List<Object> params = new ArrayList<>();
        appendServerFilter(where, params, "lg.");
        where.append("timestamp >= ? AND timestamp <= ? AND id <= ?");
        params.add(query.fromTime());
        params.add(query.throughTime());
        params.add(query.highWaterId());
        // Name-column design 2: longer than this, the lookup has a filter beyond its time window.
        int baseLength = where.length();

        if (query.world() != null) {
            where.append(checksWorldPerRow(query) ? " AND +" : " AND ");
            appendWorldRef(where, params, query.world());
        }

        if (query.center() != null && query.radius() > 0) {
            BlockPos pos = query.center();
            int radius = query.radius();
            where.append(" AND pos_x BETWEEN ? AND ? AND pos_y BETWEEN ? AND ? AND pos_z BETWEEN ? AND ?");
            params.add(pos.getX() - radius);
            params.add(pos.getX() + radius);
            params.add(pos.getY() - radius);
            params.add(pos.getY() + radius);
            params.add(pos.getZ() - radius);
            params.add(pos.getZ() + radius);
        }

        ActionSelection actionSelection = query.actionSelection();
        if (actionSelection.restricted()) {
            List<AuditAction> actions = actionSelection.actions();
            List<ContainerAccessPhase> phases = query.accessPhase() == null
                    ? actionSelection.containerAccessPhases() : List.of(query.accessPhase());
            if (!phases.isEmpty()) {
                // The phase disjunction belongs ONLY to the container-access
                // branch. Shared scope/player/item/etc. predicates follow as AND.
                List<AuditAction> otherActions = actions.stream()
                        .filter(action -> action != AuditAction.CONTAINER_ACCESS).toList();
                where.append(" AND (");
                if (!otherActions.isEmpty()) {
                    appendActions(where, params, otherActions);
                    where.append(" OR ");
                }
                where.append('(');
                appendActions(where, params, List.of(AuditAction.CONTAINER_ACCESS));
                where.append(" AND (");
                for (int index = 0; index < phases.size(); index++) {
                    if (index > 0) where.append(" OR ");
                    String prefix = ContainerAccessPayloadCodec.phasePrefix(phases.get(index));
                    where.append(containerAccessPhaseComparisonSql());
                    params.add(prefix.length());
                    params.add(prefix);
                }
                where.append(")))");
            } else {
                where.append(" AND ");
                appendActions(where, params, actions);
            }
        }
        // T31-R4 (dbbugs-01 design-r2, option C): every needle is folded with SearchFold. ASCII needles are
        // matched exactly in SQL on every backend; a non-ASCII needle keeps the rows whose text holds a
        // non-ASCII character as candidates, and executeAdvancedQuery decides those in Java.
        List<SearchFold.TextPredicate> javaChecked = new ArrayList<>();
        if (query.playerName() != null) {
            where.append(" AND ");
            appendTextPredicate(where, params, javaChecked, List.of("player_name"),
                    List.of(SearchFold.fold(query.playerName())), true);
        }
        List<String> blockNeedles = normalizeSearchNeedles(query.block(), query.blockNeedles());
        if (!blockNeedles.isEmpty()) {
            where.append(" AND ");
            appendActions(where, params,
                    List.of(AuditAction.BLOCK_BREAK, AuditAction.BLOCK_PLACE, AuditAction.EXPLOSION));
            where.append(" AND ");
            appendTextPredicate(where, params, javaChecked, List.of("block_state"), blockNeedles, false);
        }
        List<String> itemNeedles = normalizeSearchNeedles(query.item(), query.itemNeedles());
        if (!itemNeedles.isEmpty()) {
            where.append(" AND ");
            appendTextPredicate(where, params, javaChecked, List.of("extra_data"), itemNeedles, false);
        }
        if (query.entity() != null) {
            where.append(" AND ");
            appendActions(where, params, List.of(AuditAction.ENTITY_KILL, AuditAction.ENTITY_DEATH));
            where.append(" AND ");
            appendTextPredicate(where, params, javaChecked, List.of("block_state", "extra_data"),
                    List.of(SearchFold.fold(query.entity())), false);
        }
        LoggedNameFilter nameCheck = null;
        if (query.exactName() != null) {
            nameCheck = new LoggedNameFilter(query.exactName());
            appendExactNamePredicate(where, params, nameCheck);
        }
        ThingFilters things = query.things();
        ThingFilters thingCheck = things.isEmpty() ? null : things;
        KeyedThings keyed = null;
        List<KeyedFamily> families = null;
        if (!things.isEmpty()) {
            if (keyedThingPath(things)) {
                // Name-column design 2: the filters are decided on the stored keys. Each family present keeps the
                // rows with a matching key or one of its marker keys ("possible"), so a row the Java check would
                // fail on is never dropped here.
                String outer = where.toString();
                List<Object> outerParams = List.copyOf(params);
                boolean otherFilters = outer.length() != baseLength;
                families = keyedFamilies(things, query.itemBlocks(), !actionSelection.restricted()
                        || actionSelection.actions().contains(AuditAction.CONTAINER_ACCESS), resolved);
                for (KeyedFamily family : families) appendKeyedFamily(where, params, query, family);
                if (javaChecked.isEmpty() && nameCheck == null) {
                    // SQL alone decides: a marker probe first, then an exact COUNT and the page.
                    thingCheck = null;
                    keyed = keyedThings(query, families, outer, outerParams, otherFilters, where.toString(),
                            params);
                }
                // Otherwise a text or name filter is checked in Java anyway: the keys only narrow the candidates
                // and ThingFilters.matchesRow decides each one, after the other Java checks, exactly as before.
            } else {
                appendThingPredicate(where, params, things, query.itemBlocks());
            }
        }
        return new WhereParts(where.toString(), params,
                javaChecked.isEmpty() ? null : SearchFold.TextCheck.of(javaChecked), nameCheck, thingCheck, keyed,
                families == null ? null : List.copyOf(families));
    }

    // ------------------------------------------------------------------ searchable-name keys: reading

    /**
     * SQLite only, for {@code block:} and {@code item:} on the stored keys without a radius: the world is then a check
     * on each found row ({@code +lg.world_ref}, which SQLite never looks up in an index). Without it SQLite reads every
     * entry of that world in the time window instead of the keys and the opened entries. A radius needs the index of
     * world and position. MySQL and PostgreSQL choose by their own statistics.
     */
    private boolean checksWorldPerRow(AdvancedQuery query) {
        ThingFilters things = query.things();
        return !usesServerIdColumn() && (query.center() == null || query.radius() <= 0)
                && (!things.blocks().isEmpty() || !things.items().isEmpty()) && keyedThingPath(things);
    }

    /**
     * Test switch (name-column design 6 item 3): when set, every {@code block:}, {@code item:} and {@code entity:}
     * filter takes the Java-checked path, so a test can compare it with the keyed path on the same rows.
     */
    volatile boolean forceJavaThingPathForTest;

    /**
     * True when the thing filters are decided on the stored keys (name-column design 2): no {@code mod:} filter,
     * no quoted name starting with {@code *}, and the startup search self-test passed (the keyed path uses LIKE
     * too). Otherwise the whole search takes the Java-checked path.
     */
    boolean keyedThingPath(ThingFilters things) {
        if (forceJavaThingPathForTest || !searchSqlUsable || !things.mods().isEmpty()) return false;
        for (List<ThingFilter> values : List.of(things.blocks(), things.items(), things.entities())) {
            for (ThingFilter value : values) {
                if (value.form() == ThingFilter.Form.NAME && value.value().startsWith("*")) return false;
            }
        }
        return true;
    }

    /**
     * One family's filter on the keys: its values' key terms and its marker keys, and (ids design C) its ids on the
     * names dictionary once the lookup read them ({@code resolved}; null before, when the dictionary subquery is used).
     * {@code opened}: the IDs that also find opened and closed rows, which have no ID key ({@link LookupThings}).
     */
    record KeyedFamily(ThingKeys.Family family, List<String> equalKeys, List<ThingFilter.KeyRange> ranges,
                       List<String> idMarkers, String nameMarker, LookupThings.OpenedIds opened,
                       ResolvedFamily resolved) {
        /** True when this family is bound as name id values rather than as the dictionary subquery. */
        boolean byIds() {
            return resolved != null && resolved.matches() != null;
        }

        /** The family's marker keys: of its ID parts, and of its name part when a quoted name needs the names. */
        List<String> markers() {
            if (nameMarker == null) return idMarkers;
            List<String> markers = new ArrayList<>(idMarkers);
            markers.add(nameMarker);
            return markers;
        }

        /** True when an opened or closed row can match: an ID is searched, and the block list may hold it. */
        boolean readsOpened() {
            return !opened.isEmpty() && (resolved == null || resolved.openedRefs() == null
                    || !resolved.openedRefs().isEmpty());
        }
    }

    /**
     * A keyed family's ids on the names dictionary (ids design C): the ids of its matching keys, and the ids of its
     * ID markers and of its name marker (none, or null, when the dictionary has none, or the family uses no name
     * marker). {@code matches} is null when more than {@link #NAME_STATEMENT_KEYS} keys match: the family then stays the
     * dictionary subquery, markers included (the same rows). {@code openedRefs}: the block-list ids of the IDs that also
     * find opened rows, null when there are more than {@link #NAME_STATEMENT_KEYS} (then a block-list subquery).
     */
    record ResolvedFamily(List<Long> matches, List<Long> idMarkers, Long nameMarker, List<Long> openedRefs) {
        /** A family with at most one ID marker that finds no opened row. */
        ResolvedFamily(List<Long> matches, Long idMarker, Long nameMarker) {
            this(matches, idMarker == null ? List.of() : List.of(idMarker), nameMarker, List.of());
        }

        /** The first ID marker's id, or null when the dictionary has none. */
        Long idMarker() {
            return idMarkers.isEmpty() ? null : idMarkers.getFirst();
        }

        /** True when no row can match the family: no matching key, no marker key and no opened ID in the lists. */
        boolean matchesNothing() {
            return matches != null && matches.isEmpty() && idMarkers.isEmpty() && nameMarker == null
                    && openedRefs != null && openedRefs.isEmpty();
        }
    }

    /** {@code openedRows}: false when the search's actions leave out opened and closed rows, which are then not read. */
    private static List<KeyedFamily> keyedFamilies(ThingFilters things, List<String> itemBlocks, boolean openedRows,
                                                   Map<ThingKeys.Family, ResolvedFamily> resolved) {
        List<KeyedFamily> families = new ArrayList<>(3);
        for (ThingKeys.Family family : ThingKeys.Family.values()) {
            List<ThingFilter> values = switch (family) {
                case BLOCK -> things.blocks();
                case ITEM -> things.items();
                case ENTITY -> things.entities();
            };
            if (values.isEmpty()) continue;
            Set<String> equal = new LinkedHashSet<>();
            List<ThingFilter.KeyRange> ranges = new ArrayList<>();
            for (ThingFilter value : values) {
                ThingFilter.KeyTerms terms = value.keyTerms(family);
                equal.addAll(terms.equalKeys());
                ranges.addAll(terms.ranges());
            }
            // dbm-2243: the ID marker always counts; the name marker only when a quoted name needs the names.
            String nameMarker = ThingFilters.hasName(values) ? family.nameMarkerKey() : null;
            List<String> idMarkers = List.of(family.idMarkerKey());
            if (family == ThingKeys.Family.ITEM) {
                // Owner 12-24, point 8: item: also reads the block ID keys break, place and explosion rows have.
                LookupThings.addItemBlockKeys(things, itemBlocks, equal, ranges);
                idMarkers = List.of(family.idMarkerKey(), ThingKeys.Family.BLOCK.idMarkerKey());
            }
            families.add(new KeyedFamily(family, List.copyOf(equal), List.copyOf(ranges), idMarkers, nameMarker,
                    openedRows ? LookupThings.OpenedIds.of(family, things, itemBlocks) : LookupThings.OpenedIds.NONE,
                    resolved == null ? null : resolved.get(family)));
        }
        return families;
    }

    /**
     * Ids design C step 1: each keyed family's ids on the names dictionary, read in the lookup's transaction (the
     * same snapshot as its row reads). A key row is visible only after its row transaction committed, which is after
     * its names step committed, so every name id a visible key row holds is found here. Reading a family stops past
     * {@link #NAME_STATEMENT_KEYS} matching keys: that family stays the dictionary subquery.
     *
     * <p>Own check MINOR-1: the database sends at most {@link #NAME_STATEMENT_KEYS} + 1 rows and one for each of the
     * family's marker keys, so a short glob start never reads every matching name. The decision is unchanged: a
     * family's rows hold at most its marker keys (each key is unique per server), so fewer rows than the cap means
     * every row was read, and a full cap holds at least {@link #NAME_STATEMENT_KEYS} + 1 non-marker keys, which
     * overflows exactly as before. Package-private for the boundary test.</p>
     *
     * <p>A family that also finds opened rows gets those IDs' ids on this server's block list, read the same way
     * ({@link #readOpenedRefs}): a list entry is committed before any row that uses it, as a name is.</p>
     */
    Map<ThingKeys.Family, ResolvedFamily> resolveKeyedFamilies(Connection connection,
                                                              List<KeyedFamily> families) throws Exception {
        Map<ThingKeys.Family, ResolvedFamily> resolved = new EnumMap<>(ThingKeys.Family.class);
        for (KeyedFamily family : families) {
            StringBuilder sql = new StringBuilder("SELECT n.name_id, n.thing_key FROM ")
                    .append(thingNameTableName()).append(" n WHERE ");
            List<Object> params = new ArrayList<>();
            appendNameServer(sql, params);
            appendNameTerms(sql, params, family, true);
            List<Long> matches = new ArrayList<>();
            List<Long> idMarkers = new ArrayList<>();
            Long[] nameMarker = new Long[1];
            boolean[] overflow = new boolean[1];
            try (PreparedStatement select = connection.prepareStatement(sql.toString())) {
                int readLimitSeconds = lookupReadTimeLimit(select);
                // The cap counts two marker keys; an ID-only search has one, item: with a quoted name has three.
                select.setMaxRows(RESOLVE_ROW_CAP - 2 + family.markers().size());
                bind(select, params);
                withActiveReadStatement(select, readLimitSeconds, () -> {
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) {
                            long id = rs.getLong(1);
                            String key = rs.getString(2);
                            if (family.idMarkers().contains(key)) {
                                idMarkers.add(id);
                            } else if (family.nameMarker() != null && family.nameMarker().equals(key)) {
                                nameMarker[0] = id;
                            } else if (matches.size() == NAME_STATEMENT_KEYS) {
                                overflow[0] = true;
                                break;
                            } else {
                                matches.add(id);
                            }
                        }
                        return null;
                    }
                });
            }
            List<Long> openedRefs = family.opened().isEmpty() ? List.of()
                    : readOpenedRefs(connection, family.opened());
            resolved.put(family.family(), overflow[0] ? new ResolvedFamily(null, List.of(), null, openedRefs)
                    : new ResolvedFamily(List.copyOf(matches), List.copyOf(idMarkers), nameMarker[0], openedRefs));
        }
        return resolved;
    }

    /**
     * This server's block-list ids of the IDs that find opened rows (exact IDs by the list's unique hash), or null when
     * there are more than {@link #NAME_STATEMENT_KEYS}. None means no row was ever stored with such an ID.
     */
    private List<Long> readOpenedRefs(Connection connection, LookupThings.OpenedIds opened) throws Exception {
        StringBuilder sql = new StringBuilder("SELECT b2.block_ref FROM ").append(listTableName(LogList.BLOCK))
                .append(" b2 WHERE ");
        List<Object> params = new ArrayList<>();
        appendBlockListServer(sql, params);
        opened.appendTo(sql, params, this, true);
        try (PreparedStatement select = connection.prepareStatement(sql.toString())) {
            int readLimitSeconds = lookupReadTimeLimit(select);
            select.setMaxRows(NAME_STATEMENT_KEYS + 1);
            LookupThings.ListRead read = new LookupThings.ListRead(select, params);
            List<Long> refs = withActiveReadStatement(select, readLimitSeconds, read::ids);
            return refs.size() > NAME_STATEMENT_KEYS ? null : List.copyOf(refs);
        }
    }

    /** {@code b2.server_ref = <this server> AND } where the block list has a server column. */
    private void appendBlockListServer(StringBuilder sql, List<Object> params) {
        if (!listHasServer(LogList.BLOCK)) return;
        sql.append("b2.server_ref = ");
        appendServerRefValue(sql, params);
        sql.append(" AND ");
    }

    /**
     * {@code lg.action_ref = <opened or closed> AND lg.block_ref IN (<the family's opened IDs>)}: the ids bound as
     * values once resolved, otherwise the block-list subquery of the same IDs. Only for a family that
     * {@link KeyedFamily#readsOpened}.
     */
    private void appendOpenedCondition(StringBuilder sql, List<Object> params, KeyedFamily family) {
        appendActions(sql, params, List.of(AuditAction.CONTAINER_ACCESS));
        sql.append(" AND lg.block_ref IN (");
        List<Long> refs = family.resolved() == null ? null : family.resolved().openedRefs();
        if (refs != null) {
            sql.append(placeholders(refs.size()));
            params.addAll(refs);
        } else {
            sql.append("SELECT b2.block_ref FROM ").append(listTableName(LogList.BLOCK)).append(" b2 WHERE ");
            appendBlockListServer(sql, params);
            family.opened().appendTo(sql, params, this, false);
        }
        sql.append(')');
    }

    /**
     * {@code SELECT lg.id FROM <log table> lg WHERE <this server, the time window, the high water, the opened IDs>}: the
     * opened and closed rows a family finds by ID, read on the index of action and time.
     */
    private void appendOpenedSelect(StringBuilder sql, List<Object> params, AdvancedQuery query,
                                    KeyedFamily family) {
        sql.append("SELECT lg.id FROM ").append(tableName()).append(" lg WHERE ");
        appendServerFilter(sql, params, "lg.");
        sql.append("lg.timestamp >= ? AND lg.timestamp <= ? AND lg.id <= ? AND ");
        params.add(query.fromTime());
        params.add(query.throughTime());
        params.add(query.highWaterId());
        appendOpenedCondition(sql, params, family);
    }

    /**
     * {@code AND id IN (<the family's possible rows>)}, and for a family that also finds opened rows
     * {@code AND (id IN (<its possible rows>) OR (<opened, by its IDs>))}. The key rows stay a list, never a check on
     * each row: SQLite then reads the two sides on their own indexes (the keys', and action and time), so a search with
     * a player reads no other entry of the time window.
     */
    private void appendKeyedFamily(StringBuilder where, List<Object> params, AdvancedQuery query,
                                   KeyedFamily family) {
        boolean opened = family.readsOpened();
        where.append(opened ? " AND (id IN (" : " AND id IN (");
        appendKeySelect(where, params, query, false);
        where.append(" AND ");
        appendFamilyNameIds(where, params, family, true);
        where.append(')');
        if (!opened) return;
        where.append(" OR (");
        appendOpenedCondition(where, params, family);
        where.append("))");
    }

    /**
     * {@code SELECT [DISTINCT] k.log_id FROM <key table> k WHERE <the time window, the high water>}. The key table
     * has no server column: a name id belongs to exactly one server's dictionary (ids design A).
     */
    private void appendKeySelect(StringBuilder sql, List<Object> params, AdvancedQuery query, boolean distinct) {
        sql.append(distinct ? "SELECT DISTINCT k.log_id FROM " : "SELECT k.log_id FROM ")
                .append(thingKeyTableName()).append(" k WHERE ");
        sql.append("k.timestamp >= ? AND k.timestamp <= ? AND k.log_id <= ?");
        params.add(query.fromTime());
        params.add(query.throughTime());
        params.add(query.highWaterId());
    }

    /**
     * {@code n.server_id = ? AND } on a backend with a server column (this server's dictionary), the value bound in
     * the column's own byte-exact collation like the six list columns (Advisor condition C2).
     */
    private void appendNameServer(StringBuilder sql, List<Object> params) {
        if (usesServerIdColumn()) {
            sql.append("n.server_id = ").append(listTextParameterSql()).append(" AND ");
            params.add(serverId);
        }
    }

    /**
     * The family's keys as a condition on {@code k.name_id}: its matching keys [and its marker keys]. Bound as id
     * values once resolved ({@code 1 = 0} when there are none); otherwise the dictionary subquery of the same keys.
     */
    private void appendFamilyNameIds(StringBuilder sql, List<Object> params, KeyedFamily family,
                                     boolean withMarkers) {
        if (!family.byIds()) {
            sql.append("k.name_id IN (SELECT n.name_id FROM ").append(thingNameTableName()).append(" n WHERE ");
            appendNameServer(sql, params);
            appendNameTerms(sql, params, family, withMarkers);
            sql.append(')');
            return;
        }
        ResolvedFamily ids = family.resolved();
        List<Long> list = new ArrayList<>(ids.matches());
        if (withMarkers) {
            list.addAll(ids.idMarkers());
            if (ids.nameMarker() != null) list.add(ids.nameMarker());
        }
        appendNameIdList(sql, params, list);
    }

    /**
     * Exact keys (marker keys) as a condition on {@code k.name_id}: {@code ids} bound as values when resolved (the
     * ids of those keys the dictionary has), otherwise ({@code ids} null) the dictionary subquery of the keys.
     */
    private void appendExactNameIds(StringBuilder sql, List<Object> params, List<String> keys, List<Long> ids) {
        if (ids != null) {
            appendNameIdList(sql, params, ids);
            return;
        }
        String key = thingKeyParameterSql();
        sql.append("k.name_id IN (SELECT n.name_id FROM ").append(thingNameTableName()).append(" n WHERE ");
        appendNameServer(sql, params);
        sql.append("n.thing_key IN (");
        for (int index = 0; index < keys.size(); index++) {
            sql.append(index == 0 ? key : ", " + key);
            params.add(keys.get(index));
        }
        sql.append("))");
    }

    /** {@code k.name_id = ?}, {@code k.name_id IN (?, ...)}, or {@code 1 = 0} for no ids. */
    private static void appendNameIdList(StringBuilder sql, List<Object> params, List<Long> ids) {
        if (ids.isEmpty()) {
            sql.append("1 = 0");
            return;
        }
        sql.append(ids.size() == 1 ? "k.name_id = ?" : "k.name_id IN (" + placeholders(ids.size()) + ")");
        params.addAll(ids);
    }

    /**
     * {@code (<key in the equal keys [and markers]> OR <key in a range and LIKE its pattern> ...)} on the dictionary's
     * {@code n.thing_key}, the SQL of {@link ThingFilter#keyTerms} on a binary collation ({@code 1 = 0} for none).
     */
    private void appendNameTerms(StringBuilder sql, List<Object> params, KeyedFamily family, boolean withMarkers) {
        List<String> equal = new ArrayList<>(family.equalKeys());
        if (withMarkers) equal.addAll(family.markers());
        String key = thingKeyParameterSql();
        sql.append('(');
        boolean first = true;
        if (!equal.isEmpty()) {
            sql.append("n.thing_key IN (");
            for (int index = 0; index < equal.size(); index++) {
                sql.append(index == 0 ? key : ", " + key);
                params.add(equal.get(index));
            }
            sql.append(')');
            first = false;
        }
        for (ThingFilter.KeyRange range : family.ranges()) {
            if (!first) sql.append(" OR ");
            first = false;
            sql.append("(n.thing_key >= ").append(key);
            params.add(thingKeyRangeLowerBound(range.lower()));
            if (range.upper() != null) {
                sql.append(" AND n.thing_key < ").append(key);
                params.add(range.upper());
            }
            sql.append(" AND n.thing_key LIKE ").append(key).append(" ESCAPE '!')");
            params.add(range.like());
        }
        if (first) sql.append("1 = 0");
        sql.append(')');
    }

    /** How a key value is bound in SQL (MySQL converts it to the key column's character set and collation). */
    protected String thingKeyParameterSql() {
        return "?";
    }

    /**
     * The lower bound sent for a key range starting at {@code lower} (every key in the range starts with it). On a
     * plain binary collation, {@code lower} itself; MySQL overrides it for its PAD SPACE comparison.
     */
    protected String thingKeyRangeLowerBound(String lower) {
        return lower;
    }

    /**
     * The keyed path's SQL beyond the WHERE (name-column design 2): the marker probe, and the "drive from the keys"
     * shape (no position or player filter) or the exact COUNT on the key index alone (one family, no other filter).
     */
    record KeyedThings(String probeSql, List<Object> probeParams, String driveFromSql, String driveWhereSql,
                       List<Object> driveParams, String keyCountSql, List<Object> keyCountParams) {
        boolean drives() {
            return driveFromSql != null;
        }
    }

    private KeyedThings keyedThings(AdvancedQuery query, List<KeyedFamily> families, String outer,
                                    List<Object> outerParams, boolean otherFilters, String whereAll,
                                    List<Object> paramsAll) {
        // The probe (dbm-2243, ThingFilters.matchesRow): a row every family finds possible, where some family is
        // undecided (its ID marker; or its name marker and no matching key) fails the search. Driven by the marker
        // keys, which are rare. With every family resolved and no marker key in the dictionary, no row can be
        // undecided and there is no probe.
        List<String> markerKeys = new ArrayList<>();
        List<Long> markerIds = new ArrayList<>();
        boolean allByIds = true;
        for (KeyedFamily family : families) {
            markerKeys.addAll(family.markers());
            if (!family.byIds()) {
                allByIds = false;
                continue;
            }
            markerIds.addAll(family.resolved().idMarkers());
            if (family.resolved().nameMarker() != null) markerIds.add(family.resolved().nameMarker());
        }
        String probeSql = null;
        List<Object> probeParams = null;
        if (!allByIds || !markerIds.isEmpty()) {
            StringBuilder probe = new StringBuilder("SELECT id FROM ").append(logSource(whereAll)).append(whereAll);
            probeParams = new ArrayList<>(paramsAll);
            probe.append(" AND id IN (");
            appendKeySelect(probe, probeParams, query, false);
            probe.append(" AND ");
            appendExactNameIds(probe, probeParams, markerKeys, allByIds ? markerIds : null);
            probe.append(") AND (");
            boolean first = true;
            for (KeyedFamily family : families) {
                boolean byIds = family.byIds();
                List<Long> idMarkers = byIds ? family.resolved().idMarkers() : null;
                if (!byIds || !idMarkers.isEmpty()) {
                    probe.append(first ? "id IN (" : " OR id IN (");
                    appendKeySelect(probe, probeParams, query, false);
                    probe.append(" AND ");
                    appendExactNameIds(probe, probeParams, family.idMarkers(), idMarkers);
                    probe.append(')');
                    first = false;
                }
                Long nameMarker = byIds ? family.resolved().nameMarker() : null;
                if (family.nameMarker() != null && (!byIds || nameMarker != null)) {
                    probe.append(first ? "(id IN (" : " OR (id IN (");
                    appendKeySelect(probe, probeParams, query, false);
                    probe.append(" AND ");
                    appendExactNameIds(probe, probeParams, List.of(family.nameMarker()),
                            byIds ? List.of(nameMarker) : null);
                    probe.append(") AND id NOT IN (");
                    appendKeySelect(probe, probeParams, query, false);
                    probe.append(" AND ");
                    appendFamilyNameIds(probe, probeParams, family, false);
                    probe.append(')');
                    if (family.readsOpened()) {
                        // Found by its opened ID, the row needs no name. CASE: a row without a block id is not found.
                        probe.append(" AND CASE WHEN ");
                        appendOpenedCondition(probe, probeParams, family);
                        probe.append(" THEN 0 ELSE 1 END = 1");
                    }
                    probe.append(')');
                    first = false;
                }
            }
            probe.append(") LIMIT 1");
            probeSql = probe.toString();
        }

        String driveFrom = null;
        String driveWhere = null;
        List<Object> driveParams = null;
        // Never with opened rows on SQLite: given a world or an action, it goes through the whole joined list for each
        // entry of that world or action. The WHERE itself (appendKeyedFamily) reads only the two indexes there.
        boolean joins = true;
        for (KeyedFamily family : families) {
            if (family.readsOpened() && !usesServerIdColumn()) joins = false;
        }
        if (joins && (query.center() == null || query.radius() <= 0) && query.playerName() == null) {
            // No position or player filter: drive from the first family's keys (a DISTINCT derived table of log
            // IDs, joined), the other families as IN subqueries.
            StringBuilder from = new StringBuilder(" JOIN (");
            driveParams = new ArrayList<>();
            appendFamilyRows(from, driveParams, query, families.getFirst());
            from.append(") d ON id = d.log_id");
            StringBuilder rest = new StringBuilder(outer);
            List<Object> restParams = new ArrayList<>(outerParams);
            for (KeyedFamily family : families.subList(1, families.size())) {
                appendKeyedFamily(rest, restParams, query, family);
            }
            driveParams.addAll(restParams);
            driveFrom = from.toString();
            driveWhere = rest.toString();
        }

        String keyCount = null;
        List<Object> keyCountParams = null;
        if (families.size() == 1 && !otherFilters && families.getFirst().readsOpened()) {
            // As below, with the opened rows.
            StringBuilder count = new StringBuilder("SELECT COUNT(*) FROM (");
            keyCountParams = new ArrayList<>();
            appendFamilyRows(count, keyCountParams, query, families.getFirst());
            keyCount = count.append(") c").toString();
        } else if (families.size() == 1 && !otherFilters) {
            // One family and no other filter: the exact count is the number of distinct log IDs on the key index.
            // The name ids are this server's (its dictionary), so their key rows are this server's rows.
            StringBuilder count = new StringBuilder("SELECT COUNT(DISTINCT k.log_id) FROM ")
                    .append(thingKeyTableName()).append(" k WHERE ");
            keyCountParams = new ArrayList<>();
            count.append("k.timestamp >= ? AND k.timestamp <= ? AND k.log_id <= ?");
            keyCountParams.add(query.fromTime());
            keyCountParams.add(query.throughTime());
            keyCountParams.add(query.highWaterId());
            count.append(" AND ");
            appendFamilyNameIds(count, keyCountParams, families.getFirst(), true);
            keyCount = count.toString();
        }
        return new KeyedThings(probeSql, probeParams == null ? null : List.copyOf(probeParams), driveFrom, driveWhere,
                driveParams == null ? null : List.copyOf(driveParams), keyCount,
                keyCountParams == null ? null : List.copyOf(keyCountParams));
    }

    /** Each possible row of a family once: the distinct log IDs of its keys and, when it reads them, its opened rows. */
    private void appendFamilyRows(StringBuilder sql, List<Object> params, AdvancedQuery query, KeyedFamily family) {
        appendKeySelect(sql, params, query, true);
        sql.append(" AND ");
        appendFamilyNameIds(sql, params, family, true);
        if (!family.readsOpened()) return;
        sql.append(" UNION ");
        appendOpenedSelect(sql, params, query, family);
    }

    /**
     * The keyed path's marker probe: fails the lookup with the data-read failure, as the Java check does, when a
     * row it would read has an unreadable part the search needs (dbm-2243).
     */
    private void probeUnreadableKeys(Connection connection, KeyedThings keyed) throws Exception {
        try (PreparedStatement probe = connection.prepareStatement(keyed.probeSql())) {
            int readLimitSeconds = lookupReadTimeLimit(probe);
            bind(probe, keyed.probeParams());
            Long found = withActiveReadStatement(probe, readLimitSeconds, () -> {
                try (ResultSet rs = probe.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : null;
                }
            });
            if (found != null) {
                throw EventTrailQueryException.dataReadFailure(new IllegalStateException(
                        "Stored log row " + found + " has a searchable-name part that cannot be read"));
            }
        }
    }

    /**
     * The SQL part of the {@code block:}, {@code item:}, {@code entity:} and {@code mod:} filters: one AND group
     * per given filter, each the OR of the row families it reads (see {@link ThingFilters}). It is a necessary
     * condition only; {@link #executeJavaCheckedQuery} decides every candidate with
     * {@link ThingFilters#matchesRow}. ID values narrow by LIKE on the stored ID ({@code block_state}, the item ID
     * that opens a transfer payload, or an SNBT ID string in an entity payload), in this backend's
     * {@link #exactNameLikeSql} form. A quoted name
     * cannot narrow its row family (a custom name is inside the payload, mostly binary), so a group holding a name
     * keeps only its action restriction. After a failed self-test every group keeps only its action restriction.
     */
    private void appendThingPredicate(StringBuilder where, List<Object> params, ThingFilters things,
                                      List<String> itemBlocks) {
        boolean prefilter = searchSqlUsable;
        if (!things.blocks().isEmpty()) {
            where.append(" AND (");
            appendFamily(where, params, ThingFilters.BLOCK_ACTIONS, prefilter,
                    idTerms("block_state", "", List.of("", "[%"), things.blocks()));
            if (things.blocks().stream().anyMatch(value -> value.form() == ThingFilter.Form.NAME)) {
                // G17 (a) name half: a quoted name also reads container rows by the container's logged name, which
                // no SQL term can narrow (binary in transfers), so this family keeps only its action restriction.
                where.append(" OR ");
                appendFamily(where, params, ThingFilters.CONTAINER_ACTIONS, prefilter, null);
            } else {
                // What was opened, by its ID (with a quoted name every opened row is a candidate already).
                appendIdFamily(where, params, List.of(AuditAction.CONTAINER_ACCESS), prefilter,
                        LookupThings.idTerms(things.blocks(), List.of(), List.of("")));
            }
            // HELD (G17, Q254): " OR " transfer rows by the container's registry ID (an ID value) goes here.
            where.append(')');
        }
        if (!things.items().isEmpty()) {
            where.append(" AND (");
            appendFamily(where, params, ThingFilters.ITEM_ACTIONS, prefilter,
                    idTerms("block_state", "", List.of(""), things.items()));
            where.append(" OR ");
            appendFamily(where, params, ThingFilters.TRANSFER_ACTIONS, prefilter,
                    idTerms("extra_data", ContainerTransferPayloadCodec.PREFIX, List.of("|%"), things.items()));
            where.append(" OR ");
            // G19 (a): a kill's weapon, whose item ID is a quoted SNBT string in the entity payload.
            appendFamily(where, params, ThingFilters.ENTITY_ACTIONS, prefilter, payloadIdTerms(things.items()));
            // Owner 12-24, point 8: a block, and what was opened, by the item's ID or one of the item's blocks.
            appendIdFamily(where, params, ThingFilters.BLOCK_ACTIONS, prefilter,
                    LookupThings.idTerms(things.items(), itemBlocks, List.of("", "[%")));
            appendIdFamily(where, params, List.of(AuditAction.CONTAINER_ACCESS), prefilter,
                    LookupThings.idTerms(things.items(), itemBlocks, List.of("")));
            where.append(')');
        }
        if (!things.entities().isEmpty()) {
            where.append(" AND (");
            // G19 (a): the victim (block_state, also in the payload), the killer and the "via" entity (the payload).
            List<String[]> victim = idTerms("block_state", "", List.of(""), things.entities());
            List<String[]> payload = payloadIdTerms(things.entities());
            List<String[]> terms = null;
            if (victim != null && payload != null) {
                terms = new ArrayList<>(victim);
                terms.addAll(payload);
            }
            appendFamily(where, params, ThingFilters.ENTITY_ACTIONS, prefilter, terms);
            where.append(')');
        }
        if (!things.mods().isEmpty()) {
            List<String[]> blockOrItem = new ArrayList<>();
            List<String[]> transfer = new ArrayList<>();
            List<String[]> entity = new ArrayList<>();
            for (String mod : things.mods()) {
                String namespace = ThingFilter.likeLiteral(mod + ":");
                blockOrItem.add(new String[]{"block_state", namespace + "%"});
                transfer.add(new String[]{"extra_data",
                        ThingFilter.likeLiteral(ContainerTransferPayloadCodec.PREFIX) + namespace + "%"});
                entity.add(new String[]{"block_state", namespace + "%"});
                entity.add(new String[]{"extra_data", "%" + namespace + "%"});
            }
            where.append(" AND (");
            appendFamily(where, params, ThingFilters.BLOCK_ACTIONS, prefilter, blockOrItem);
            where.append(" OR ");
            appendFamily(where, params, ThingFilters.ITEM_ACTIONS, prefilter, blockOrItem);
            where.append(" OR ");
            appendFamily(where, params, ThingFilters.TRANSFER_ACTIONS, prefilter, transfer);
            where.append(" OR ");
            appendFamily(where, params, ThingFilters.ENTITY_ACTIONS, prefilter, entity);
            where.append(" OR ");
            appendFamily(where, params, List.of(AuditAction.CONTAINER_ACCESS), prefilter, blockOrItem);
            where.append(')');
        }
    }

    /**
     * {@code  OR (<the actions> AND (term OR ...))} for rows that match by an ID only ({@link LookupThings#idTerms}):
     * nothing when the values name no ID, and every such row when there are too many terms (null).
     */
    private void appendIdFamily(StringBuilder where, List<Object> params, List<AuditAction> actions,
                                boolean prefilter, List<String[]> terms) {
        if (terms != null && terms.isEmpty()) return;
        where.append(" OR ");
        appendFamily(where, params, actions, prefilter, terms);
    }

    /**
     * {@code (column, LIKE pattern)} terms of which a row of this family holding one of the ID values matches at
     * least one, or null when a value is a quoted name (which no SQL term can narrow).
     */
    private static List<String[]> idTerms(String column, String prefix, List<String> suffixes,
                                          List<ThingFilter> values) {
        List<String[]> terms = new ArrayList<>();
        for (ThingFilter value : values) {
            if (value.form() == ThingFilter.Form.NAME) return null;
            for (String pattern : value.idLikePatterns(prefix, suffixes)) terms.add(new String[]{column, pattern});
        }
        return terms;
    }

    /**
     * {@code extra_data} terms for an entity payload naming one of the ID values anywhere as an SNBT string
     * ({@code ...id:"minecraft:zombie"...}): {@code %"<id>%}. The trailing '%' keeps a weapon ID the payload stores
     * with extra quotes a candidate (the Java check strips them, as the weapon label does). Null when a value is a
     * quoted name.
     */
    private static List<String[]> payloadIdTerms(List<ThingFilter> values) {
        List<String[]> terms = idTerms("extra_data", "\"", List.of("%"), values);
        if (terms == null) return null;
        List<String[]> anywhere = new ArrayList<>(terms.size());
        for (String[] term : terms) anywhere.add(new String[]{term[0], "%" + term[1]});
        return anywhere;
    }

    /** {@code (<the actions> AND (term OR ...))}; the terms only when prefilter is on and they are known. */
    private void appendFamily(StringBuilder where, List<Object> params, List<AuditAction> actions,
                              boolean prefilter, List<String[]> terms) {
        where.append('(');
        appendActions(where, params, actions);
        if (prefilter && terms != null && !terms.isEmpty()) {
            where.append(" AND (");
            for (int index = 0; index < terms.size(); index++) {
                if (index > 0) where.append(" OR ");
                where.append(exactNameLikeSql(terms.get(index)[0]));
                params.add(terms.get(index)[1]);
            }
            where.append(')');
        }
        where.append(')');
    }

    /**
     * The SQL part of {@code name:}: block and container actions only, and an {@code extra_data} that holds the
     * name field's bytes (one of three base64url alignments) or, for container access, its SNBT text. It is a
     * necessary condition only; {@link #executeJavaCheckedQuery} decides each candidate. Each LIKE term is this
     * backend's {@link #exactNameLikeSql}, the form the startup self-test proved. After a failed self-test the
     * LIKE terms are left out (only the action restriction stays) and Java decides every row.
     */
    private void appendExactNamePredicate(StringBuilder where, List<Object> params, LoggedNameFilter name) {
        boolean prefilter = searchSqlUsable;
        String likeTerm = exactNameLikeSql("extra_data");
        where.append(" AND ((");
        appendActions(where, params, List.copyOf(LoggedNameFilter.BINARY_PAYLOAD_ACTIONS));
        if (prefilter) {
            where.append(" AND (");
            List<String> fragments = name.binaryFieldFragments();
            for (int index = 0; index < fragments.size(); index++) {
                if (index > 0) where.append(" OR ");
                where.append(likeTerm);
                params.add(literalLikePattern(fragments.get(index)));
            }
            where.append(')');
        }
        where.append(") OR (");
        appendActions(where, params, List.of(LoggedNameFilter.ACCESS_PAYLOAD_ACTION));
        if (prefilter) {
            where.append(" AND ").append(likeTerm);
            params.add(literalLikePattern(name.accessPayloadNeedle()));
        }
        where.append("))");
    }

    static List<String> normalizeSearchNeedles(String raw, List<String> resolved) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        addSearchNeedle(normalized, raw);
        if (resolved != null) {
            for (String needle : resolved) {
                addSearchNeedle(normalized, needle);
                if (normalized.size() >= ADVANCED_SEARCH_NEEDLE_LIMIT) break;
            }
        }
        return List.copyOf(normalized);
    }

    private static void addSearchNeedle(LinkedHashSet<String> needles, String value) {
        if (needles.size() >= ADVANCED_SEARCH_NEEDLE_LIMIT || value == null) return;
        String normalized = SearchFold.fold(value.trim());
        if (!normalized.isBlank()) needles.add(normalized);
    }

    /**
     * T31-R4: one text filter over {@code columns}, true when any folded needle equals (player) or occurs in
     * (other filters) the folded text of any column. ASCII needles are exact in SQL. A non-ASCII needle adds
     * "column holds non-ASCII text" candidate terms and puts the whole filter on the Java check list. After a
     * failed self-test the filter is left entirely to the Java check. Fix F-A: the ASCII needles of each column
     * form one {@link #appendAsciiNeedleTerms} group, whose non-ASCII guard runs once per row and column.
     */
    private void appendTextPredicate(StringBuilder where, List<Object> params,
                                     List<SearchFold.TextPredicate> javaChecked, List<String> columns,
                                     List<String> foldedNeedles, boolean equality) {
        if (!searchSqlUsable) {
            where.append("1 = 1");
            javaChecked.add(new SearchFold.TextPredicate(columns, foldedNeedles, equality));
            return;
        }
        List<String> asciiNeedles = new ArrayList<>();
        boolean nonAsciiNeedle = false;
        for (String needle : foldedNeedles) {
            if (SearchFold.isAscii(needle)) asciiNeedles.add(needle);
            else nonAsciiNeedle = true;
        }
        String separator = "";
        where.append('(');
        if (!asciiNeedles.isEmpty()) {
            for (String column : columns) {
                where.append(separator);
                appendAsciiNeedleTerms(where, params, textColumnSql(column, equality), asciiNeedles, equality);
                separator = " OR ";
            }
        }
        if (nonAsciiNeedle) {
            for (String column : columns) {
                where.append(separator).append(nonAsciiTextSql(textColumnSql(column, equality)));
                separator = " OR ";
            }
            javaChecked.add(new SearchFold.TextPredicate(columns, foldedNeedles, equality));
        }
        where.append(')');
    }

    /** The player filter compares player_name itself (NOT NULL); the other filters read NULL as "". */
    private static String textColumnSql(String column, boolean equality) {
        return equality ? column : "COALESCE(" + column + ",'')";
    }

    static String literalLikePattern(String needle) {
        return "%" + escapeLikeLiteral(needle) + "%";
    }

    static String literalLikePrefixPattern(String prefix) {
        return escapeLikeLiteral(prefix) + "%";
    }

    private static String escapeLikeLiteral(String value) {
        return value
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    /**
     * Runs the read {@code builder} makes. The builder is called after the borrow: connection() forgets every cached
     * id on the first use of a new physical connection, so the SQL binds this server's ids in the database as it is
     * now, never ids cached from a database replaced since.
     */
    private List<AuditRecord> readEntries(java.util.function.Supplier<ReadParts> builder) {
        return runRead(() -> {
            List<AuditRecord> entries = new ArrayList<>();
            try (Connection connection = connection()) {
                ReadParts read = builder.get();
                try (PreparedStatement ps = connection.prepareStatement(read.sql())) {
                    int readLimitSeconds = lookupReadTimeLimit(ps);
                    bind(ps, read.params());
                    withActiveReadStatement(ps, readLimitSeconds, () -> {
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) entries.add(mapRow(rs));
                            return null;
                        }
                    });
                }
            }
            return entries;
        });
    }

    @Override
    public final long deleteOlderThan(long cutoffTimestamp) {
        return deleteOlderThanWithResult(cutoffTimestamp).deletedCount();
    }

    @Override
    public final RetentionResult deleteOlderThanWithResult(long cutoffTimestamp) {
        return deleteOlderThanWithResult(cutoffTimestamp, () -> true);
    }

    @Override
    public final RetentionResult deleteOlderThanWithResult(long cutoffTimestamp, java.util.function.BooleanSupplier mayStartBatch) {
        return deleteOlderThanWithResult(cutoffTimestamp, mayStartBatch, RetentionPace.STANDARD);
    }

    @Override
    public final RetentionResult deleteOlderThanWithResult(long cutoffTimestamp, java.util.function.BooleanSupplier mayStartBatch,
                                                           RetentionPace pace) {
        java.util.Objects.requireNonNull(mayStartBatch, "mayStartBatch");
        java.util.Objects.requireNonNull(pace, "pace");
        try (EventTrailJdbcLogScope.Scope ignored = EventTrailJdbcLogScope.open()) {
            return deleteOlderThanScoped(cutoffTimestamp, mayStartBatch, pace, null);
        }
    }

    @Override
    public final RetentionResult deleteOlderThanChecked(long cutoffTimestamp, java.util.function.BooleanSupplier mayStartBatch,
                                                        RetentionPace pace,
                                                        java.util.function.Predicate<java.util.OptionalLong> mayDelete) {
        java.util.Objects.requireNonNull(mayStartBatch, "mayStartBatch");
        java.util.Objects.requireNonNull(pace, "pace");
        java.util.Objects.requireNonNull(mayDelete, "mayDelete");
        try (EventTrailJdbcLogScope.Scope ignored = EventTrailJdbcLogScope.open()) {
            return deleteOlderThanScoped(cutoffTimestamp, mayStartBatch, pace, mayDelete);
        }
    }

    /** {@code mayDelete} is null for a pass that is not checked: a purge the admin confirmed. */
    private RetentionResult deleteOlderThanScoped(long cutoffTimestamp, java.util.function.BooleanSupplier mayStartBatch,
                                                  RetentionPace pace,
                                                  java.util.function.Predicate<java.util.OptionalLong> mayDelete) {
        if (Thread.currentThread().isInterrupted()) {
            return new RetentionResult(0L, RetentionResult.Outcome.INTERRUPTED);
        }
        if (!ready) return new RetentionResult(0L, RetentionResult.Outcome.FAILED);

        long deletedTotal = 0L;
        long deadlineNanos = retentionNanoTime()
                + TimeUnit.MILLISECONDS.toNanos(pace.budgetMillis());
        RetentionResult.Outcome outcome;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                outcome = RetentionResult.Outcome.INTERRUPTED;
                break;
            }
            if (!ready) {
                outcome = RetentionResult.Outcome.FAILED;
                break;
            }
            try {
                if (!mayStartBatch.getAsBoolean()) {
                    outcome = RetentionResult.Outcome.YIELDED;
                    break;
                }
            } catch (RuntimeException admissionFailure) {
                logRetentionFailure(admissionFailure);
                outcome = RetentionResult.Outcome.FAILED;
                break;
            }
            if (retentionNanoTime() >= deadlineNanos) {
                outcome = RetentionResult.Outcome.BUDGET_EXHAUSTED;
                break;
            }
            int deleted = 0;
            boolean committed = false;
            try (AuxiliaryMutationOperation operation = admitAuxiliaryMutation();
                 MutationScope mutation = beginMutation(MutationKind.RETENTION, deadlineNanos)) {
                // G2 (the pattern of insertLogRowsForTest): borrowed outside
                // try-with-resources, so a connection whose delete transaction is not proven ended is discarded and
                // never logically closed. It is closed or discarded before the mutation scope and the operation
                // close, so on SQLite that still happens under the RETENTION native scope.
                Connection connection = connection();
                Throwable primaryFailure = null;
                boolean releaseConnection = true;
                try {
                    mutation.enterNative();
                    int timeoutSeconds = EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get();
                    // The select and the row delete find this server's id by its name in the statement itself, so in
                    // the database that this very connection reaches; the remembered id can be another database's.
                    ReadParts select = buildRetentionSelectBatchQuery(cutoffTimestamp, pace.batchSize());
                    boolean autoCommit = connection.getAutoCommit();
                    // Name-column design 3: the batch's IDs, then their keys, then the rows by the same IDs, in one
                    // transaction, so no key outlives its row and no row is deleted without its keys.
                    connection.setAutoCommit(false);
                    // True only while the transaction is proven ended (committed, or rolled back by a rollback that
                    // returned normally) or has only read (the yield exit): only then is auto-commit restored, because
                    // switching it on during an open transaction commits that transaction (JDBC).
                    boolean restoreAutoCommit = true;
                    Throwable batchFailure = null;
                    try {
                        // The automatic pass asks here, in the transaction that deletes: every batch borrows its
                        // connection anew, and only this one is sure to reach the rows the batch could delete.
                        if (mayDelete != null
                                && !mayDelete.test(newestOfThisServer(connection, operation.statement, timeoutSeconds))) {
                            connection.rollback();
                            outcome = RetentionResult.Outcome.FAILED;
                            break;
                        }
                        List<Long> ids = new ArrayList<>();
                        PreparedStatement statement = connection.prepareStatement(select.sql());
                        try (statement) {
                            operation.statement.register(statement);
                            statement.setQueryTimeout(timeoutSeconds);
                            bind(statement, select.params());
                            // A join may have arrived while mutation admission or the pool borrow waited.
                            // This is the final batch-admission point; admitted finite SQL is allowed to settle.
                            if (!mayStartBatch.getAsBoolean()) {
                                outcome = RetentionResult.Outcome.YIELDED;
                                break;
                            }
                            try (ResultSet batchRows = statement.executeQuery()) {
                                while (batchRows.next()) ids.add(batchRows.getLong(1));
                            }
                        } finally {
                            operation.statement.clear(statement);
                        }
                        if (!ids.isEmpty()) {
                            executeRetentionDelete(connection, operation.statement, buildRetentionKeyDelete(ids),
                                    timeoutSeconds);
                            deleted = executeRetentionDelete(connection, operation.statement,
                                    buildRetentionRowDelete(ids), timeoutSeconds);
                        } else if (deletedTotal == 0L && usesServerIdColumn()
                                && !serverListed(connection, operation.statement, timeoutSeconds)) {
                            LOGGER.info("EventTrail deleted no old entries: the database that the clean-up reached has"
                                    + " no entries of this server (server id '{}')", serverId);
                        }
                        connection.commit();
                        committed = true;
                        markDatabaseSuccess();
                    } catch (SQLException | RuntimeException | Error failure) {
                        batchFailure = failure;
                        if (!committed) {
                            try {
                                connection.rollback();
                            } catch (SQLException | RuntimeException | Error rollbackFailure) {
                                // The delete may still be open: no auto-commit restore, no further statement and no
                                // logical close (HikariCP's reset could recycle it open); the backend discards it.
                                restoreAutoCommit = false;
                                addSuppressedFailure(failure, rollbackFailure);
                                releaseConnection = false;
                                discardUncertainRetentionConnection(connection, failure, rollbackFailure,
                                        "EventTrail retention rollback not confirmed",
                                        "EventTrail retention could not confirm that a connection with an unfinished"
                                                + " delete was discarded ({}).");
                            }
                        }
                        throw failure;
                    } finally {
                        if (restoreAutoCommit) {
                            try {
                                connection.setAutoCommit(autoCommit);
                            } catch (SQLException | RuntimeException | Error restoreFailure) {
                                // A failure here after the commit reaches the catch below, which keeps the committed
                                // count; the connection's mode is unknown, so it is discarded the same way.
                                Throwable primary = batchFailure == null ? restoreFailure : batchFailure;
                                addSuppressedFailure(primary, restoreFailure);
                                releaseConnection = false;
                                discardUncertainRetentionConnection(connection, primary, restoreFailure,
                                        "EventTrail retention auto-commit restore not confirmed",
                                        "EventTrail retention could not confirm that a connection with an unknown"
                                                + " auto-commit mode was discarded ({}).");
                                if (batchFailure == null) throw restoreFailure;
                            }
                        }
                    }
                } catch (SQLException | RuntimeException | Error failure) {
                    primaryFailure = failure;
                    throw failure;
                } finally {
                    if (releaseConnection) {
                        try {
                            connection.close();
                        } catch (SQLException | RuntimeException | Error closeFailure) {
                            // A logical close may already have recycled the pool entry before throwing.
                            if (primaryFailure == null) throw closeFailure;
                            addSuppressedFailure(primaryFailure, closeFailure);
                        }
                    }
                }
            } catch (Exception failure) {
                // A confirmed commit keeps this finite batch's count. Cleanup/close failures must not erase it.
                if (committed) {
                    deletedTotal += deleted;
                    onRetentionBatchCommitted(deleted);
                }
                logRetentionFailure(failure);
                outcome = Thread.currentThread().isInterrupted()
                        ? RetentionResult.Outcome.INTERRUPTED : RetentionResult.Outcome.FAILED;
                break;
            }

            deletedTotal += deleted;
            onRetentionBatchCommitted(deleted);
            if (deleted < pace.batchSize()) {
                outcome = RetentionResult.Outcome.EXHAUSTED;
                break;
            }

            try {
                Thread.sleep(pace.pauseMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                outcome = RetentionResult.Outcome.INTERRUPTED;
                break;
            }
        }

        if (deletedTotal > 0L) {
            LOGGER.info("Deleted {} old EventTrail log entries from {} in bounded batches",
                    deletedTotal, getBackendName());
        }
        try {
            afterRetentionMaintenance(deletedTotal);
        } catch (Exception maintenanceFailure) {
            outcome = RetentionResult.Outcome.FAILED;
            LOGGER.warn(
                    "EventTrail {} retention deleted {} row(s), but optional post-delete maintenance failed ({}).",
                    getBackendName(), deletedTotal,
                    EventTrailDiagnostics.safeFailureSummary(maintenanceFailure));
        }
        return new RetentionResult(deletedTotal, outcome);
    }

    private AuxiliaryMutationOperation admitAuxiliaryMutation() throws SQLException {
        synchronized (writeLifecycleLock) {
            if (closeStarted || !ready) {
                throw new SQLException("EventTrail storage is unavailable for maintenance", "08003");
            }
            AuxiliaryMutationOperation operation = new AuxiliaryMutationOperation();
            auxiliaryMutations.add(operation);
            return operation;
        }
    }

    @FunctionalInterface
    protected interface MaintenanceWork<T> {
        T run(Connection connection, Statement statement) throws SQLException;
    }

    @FunctionalInterface
    protected interface MaintenanceOwnershipWork<T> {
        T run() throws SQLException;
    }

    /** Retain backend lifetime across bounded maintenance bookkeeping, without a native mutation lease. */
    protected final <T> T withMaintenanceOwnership(MaintenanceOwnershipWork<T> work) throws SQLException {
        try (AuxiliaryMutationOperation operation = admitAuxiliaryMutation()) {
            return work.run();
        }
    }

    /** Backend-internal finite work; retained native/statement ownership is identical to retention.
     * No command, SQL string or operator endpoint is exposed by this boundary. */
    protected final <T> T withCoordinatedMaintenance(long deadlineNanos, MaintenanceWork<T> work) throws SQLException {
        try (AuxiliaryMutationOperation operation = admitAuxiliaryMutation();
             MutationScope mutation = beginMutation(MutationKind.CHECKPOINT, deadlineNanos);
             Connection connection = connection()) {
            mutation.enterNative();
            Statement statement = connection.createStatement();
            try (statement) {
                operation.statement.register(statement, connection);
                return work.run(connection, statement);
            } finally {
                operation.statement.clear(statement);
            }
        }
    }

    /** Fixed backend checkpoint SQL only; not an arbitrary operator SQL endpoint. */
    protected final int[] executeCoordinatedCheckpoint(String sql) throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETENTION_WORK_BUDGET_MILLIS);
        try (AuxiliaryMutationOperation operation = admitAuxiliaryMutation();
             MutationScope mutation = beginMutation(MutationKind.CHECKPOINT, deadline);
             Connection connection = connection()) {
            mutation.enterNative();
            Statement statement = connection.createStatement();
            try (statement) {
                operation.statement.register(statement);
                statement.setQueryTimeout(EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get());
                try (ResultSet result = statement.executeQuery(sql)) {
                    if (!result.next()) throw new SQLException("SQLite checkpoint did not return an acknowledgement");
                    return new int[]{result.getInt(1), result.getInt(2), result.getInt(3)};
                }
            } finally {
                operation.statement.clear(statement);
            }
        }
    }

    /** The admin-started shrink after a purge (fixed SQL per backend, {@link TableShrink}); maintenance worker only. */
    @Override
    public final TableShrink.Plan planShrink() {
        return TableShrink.plan(this);
    }

    @Override
    public final TableShrink.Result shrink(TableShrink.Plan confirmed) {
        return TableShrink.run(this, confirmed);
    }

    /** The disk spool when it can hold new records while the table is locked; null otherwise (the shrink refuses). */
    final DiskSpool spoolForShrink() {
        DiskSpool diskSpool = spool;
        return diskSpool != null && diskSpool.state() == DiskSpool.State.READY && diskSpool.damagedReason() == null
                && diskSpool.replayStoppedReason() == null ? diskSpool : null;
    }

    private void cancelAuxiliaryMutations() {
        List<AuxiliaryMutationOperation> operations;
        synchronized (writeLifecycleLock) {
            operations = List.copyOf(auxiliaryMutations);
        }
        for (AuxiliaryMutationOperation operation : operations) operation.cancel();
    }

    private void awaitAuxiliaryMutations() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_SHUTDOWN_TIMEOUT_SECONDS);
        boolean interrupted = false;
        synchronized (writeLifecycleLock) {
            while (!auxiliaryMutations.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.timedWait(writeLifecycleLock, remaining);
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private final class AuxiliaryMutationOperation implements AutoCloseable {
        private final Thread worker = Thread.currentThread();
        private final WriteOperation statement = new WriteOperation();
        private boolean finished;

        void cancel() {
            synchronized (this) {
                if (finished) return;
                worker.interrupt();
            }
            statement.cancel();
        }

        @Override public void close() {
            synchronized (this) { finished = true; }
            synchronized (writeLifecycleLock) {
                auxiliaryMutations.remove(this);
                writeLifecycleLock.notifyAll();
            }
            backendOperationFinished();
        }
    }

    private void logRetentionFailure(Throwable failure) {
        if (isConnectionFailure(failure)) {
            logDatabaseFailure("delete old EventTrail entries", failure);
        } else if (EventTrailDiagnostics.containsSqlException(failure)) {
            logSanitizedDatabaseError("delete old EventTrail entries", failure);
        } else {
            LOGGER.error("Failed to delete old EventTrail entries using {} storage", getBackendName(), failure);
        }
    }

    protected final void ensureIndex(
            Connection connection, String table, String indexName, String columns) throws SQLException {
        ensureIndexes(connection, table, List.of(indexSpec(indexName, columns.split(",\\s*"))));
    }

    protected final void ensureIndexes(
            Connection connection, String table, List<IndexSpec> requiredIndexes) throws SQLException {
        TableIdentity identity = findTable(connection, table);
        if (identity == null) {
            throw new SQLException("Cannot create EventTrail indexes because the log table is missing.");
        }

        Map<String, List<String>> existing = readIndexColumns(connection, identity);
        List<IndexSpec> missing = validateRequiredIndexes(existing, requiredIndexes);

        for (IndexSpec required : missing) {
            String columns = String.join(", ", required.columns());
            try (Statement statement = connection.createStatement()) {
                statement.execute(createIndexSql(required.name(), table, columns));
            } catch (SQLException creationFailure) {
                Map<String, List<String>> afterFailure = readIndexColumns(connection, identity);
                if (!indexColumnsMatch(afterFailure.get(required.normalizedName()), required)) {
                    throw creationFailure;
                }
            }

            Map<String, List<String>> afterCreation = readIndexColumns(connection, identity);
            if (!indexColumnsMatch(afterCreation.get(required.normalizedName()), required)) {
                throw new SQLException(
                        "EventTrail database index '" + required.name()
                                + "' has incompatible columns after initialization.");
            }
        }
    }

    protected final void requireIndexes(
            Connection connection, String table, List<IndexSpec> requiredIndexes) throws SQLException {
        TableIdentity identity = findTable(connection, table);
        if (identity == null) {
            throw new SQLException("Cannot validate EventTrail indexes because the log table is missing.");
        }
        List<IndexSpec> missing = validateRequiredIndexes(
                readIndexColumns(connection, identity), requiredIndexes);
        if (!missing.isEmpty()) {
            throw new SQLException(
                    "EventTrail database schema is missing required index(es): "
                            + missing.stream().map(IndexSpec::name)
                                    .collect(java.util.stream.Collectors.joining(", "))
                            + ".");
        }
    }

    private Map<String, List<String>> readIndexColumns(
            Connection connection, TableIdentity table) throws SQLException {
        Map<String, TreeMap<Short, String>> ordered = new HashMap<>();
        try (ResultSet result = connection.getMetaData().getIndexInfo(
                table.catalog(), table.schema(), table.name(), false, false)) {
            while (result.next()) {
                String name = result.getString("INDEX_NAME");
                String column = result.getString("COLUMN_NAME");
                if (name == null || column == null) continue;
                ordered.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new TreeMap<>())
                        .put(result.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
            }
        }

        Map<String, List<String>> indexes = new HashMap<>();
        ordered.forEach((name, columns) -> indexes.put(name, List.copyOf(columns.values())));
        return indexes;
    }

    protected static IndexSpec indexSpec(String name, String... columns) {
        return new IndexSpec(name, List.of(columns));
    }

    static boolean indexColumnsMatch(List<String> actualColumns, IndexSpec required) {
        if (actualColumns == null) return false;
        List<String> normalized = actualColumns.stream()
                .map(column -> column.toLowerCase(Locale.ROOT))
                .toList();
        return normalized.equals(required.columns());
    }

    static List<IndexSpec> validateRequiredIndexes(
            Map<String, List<String>> existingIndexes,
            List<IndexSpec> requiredIndexes) throws SQLException {
        List<IndexSpec> missing = new ArrayList<>();
        for (IndexSpec required : requiredIndexes) {
            List<String> actual = existingIndexes.get(required.normalizedName());
            if (actual == null) {
                missing.add(required);
            } else if (!indexColumnsMatch(actual, required)) {
                throw new SQLException(
                    "EventTrail database index '" + required.name()
                                + "' exists with incompatible ordered columns.");
            }
        }
        return List.copyOf(missing);
    }

    /** {@code <qualifier>server_ref = <this server's id> AND } on a backend with a server column (DB size A). */
    private void appendServerFilter(StringBuilder sql, List<Object> params, String qualifier) {
        if (usesServerIdColumn()) {
            sql.append(qualifier).append("server_ref = ");
            appendServerRefValue(sql, params);
            sql.append(" AND ");
        }
    }

    /** The server filter of a delete, by this server's name (see {@link #appendServerRefByName}). */
    private void appendDeleteServerFilter(StringBuilder sql, List<Object> params) {
        if (!usesServerIdColumn()) return;
        sql.append("server_ref = ");
        appendServerRefByName(sql, params);
        sql.append(" AND ");
    }

    /** A full row read: the log row's own columns and its list texts, under their old column names. */
    private StringBuilder selectBase() {
        return new StringBuilder("SELECT lg.timestamp, a.action_type, p.player_uuid, p.player_name, w.world, lg.pos_x,"
                + " lg.pos_y, lg.pos_z, b.block_state, lg.extra_data FROM ").append(allListsSource());
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static int bind(PreparedStatement ps, List<Object> params) throws SQLException {
        int i = 1;
        for (Object value : params) {
            if (value instanceof Integer n) ps.setInt(i++, n);
            else if (value instanceof Long n) ps.setLong(i++, n);
            else ps.setString(i++, value == null ? null : String.valueOf(value));
        }
        return i;
    }

    private AuditRecord mapRow(ResultSet rs) {
        try {
            return rowCodec.decode(new SchemaV1Row(
                    rs.getLong("timestamp"),
                    rs.getString("action_type"),
                    rs.getString("player_uuid"),
                    rs.getString("player_name"),
                    rs.getString("world"),
                    rs.getInt("pos_x"),
                    rs.getInt("pos_y"),
                    rs.getInt("pos_z"),
                    rs.getString("block_state"),
                    rs.getString("extra_data")
            ));
        } catch (SQLException | RuntimeException error) {
            throw EventTrailQueryException.dataReadFailure(error);
        }
    }

    /**
     * The IDs of the next retention batch: this server's oldest rows before the cutoff, oldest first, at most
     * {@code batchSize}. One plain SELECT serves every backend (MySQL included: no LIMIT inside a subquery).
     */
    ReadParts buildRetentionSelectBatchQuery(long cutoffTimestamp, int batchSize) {
        if (batchSize <= 0) throw new IllegalArgumentException("Retention batch size must be positive");
        StringBuilder sql = new StringBuilder("SELECT id FROM ").append(tableName()).append(" WHERE ");
        List<Object> params = new ArrayList<>();
        appendDeleteServerFilter(sql, params);
        sql.append("timestamp < ? ORDER BY timestamp ASC, id ASC LIMIT ?");
        params.add(cutoffTimestamp);
        params.add(batchSize);
        return new ReadParts(sql.toString(), List.copyOf(params));
    }

    /**
     * Deletes the key rows of a retention batch's rows. The IDs were selected from this server's rows and a log ID
     * is unique across servers, so the key table (which has no server column) is scoped by them alone.
     */
    DeleteParts buildRetentionKeyDelete(List<Long> ids) {
        return deleteByIds(thingKeyTableName(), "log_id", ids, false);
    }

    /** Deletes a retention batch's rows by the same IDs. */
    DeleteParts buildRetentionRowDelete(List<Long> ids) {
        return deleteByIds(tableName(), "id", ids, true);
    }

    private DeleteParts deleteByIds(String table, String idColumn, List<Long> ids, boolean serverScoped) {
        if (ids.isEmpty() || ids.size() > RETENTION_DELETE_BATCH_SIZE) {
            throw new IllegalArgumentException("Retention batch must hold 1 to " + RETENTION_DELETE_BATCH_SIZE
                    + " IDs");
        }
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(table).append(" WHERE ");
        List<Object> params = new ArrayList<>(ids.size() + 1);
        if (serverScoped) appendDeleteServerFilter(sql, params);
        sql.append(idColumn).append(" IN (").append(placeholders(ids.size())).append(')');
        params.addAll(ids);
        return new DeleteParts(sql.toString(), List.copyOf(params));
    }

    /** Whether the database behind {@code connection} lists this server at all. */
    private boolean serverListed(Connection connection, WriteOperation operation, int timeoutSeconds)
            throws SQLException {
        return serverRefByName(connection, operation, timeoutSeconds).isPresent();
    }

    /** This server's id by its name in the database behind {@code connection}; empty when it lists no such server. */
    private java.util.OptionalLong serverRefByName(Connection connection, WriteOperation operation, int timeoutSeconds)
            throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ");
        List<Object> params = new ArrayList<>();
        appendServerRefByName(sql, params);
        return readNumber(connection, operation, new ReadParts(sql.toString(), params), timeoutSeconds);
    }

    /**
     * {@link #newestTimestamp} for a delete: on its connection and in its transaction, and for this server by its
     * name. The id is read first and then bound, so MAX is read from the end of the time index.
     */
    private java.util.OptionalLong newestOfThisServer(Connection connection, WriteOperation operation,
                                                      int timeoutSeconds) throws SQLException {
        String newest = "SELECT MAX(timestamp) FROM " + tableName();
        if (!usesServerIdColumn()) {
            return readNumber(connection, operation, new ReadParts(newest, List.of()), timeoutSeconds);
        }
        java.util.OptionalLong server = serverRefByName(connection, operation, timeoutSeconds);
        if (server.isEmpty()) return server;
        return readNumber(connection, operation, new ReadParts(newest + " WHERE server_ref = ?",
                List.of(server.getAsLong())), timeoutSeconds);
    }

    /** The one number that {@code read} selects; empty for no row or NULL. */
    private static java.util.OptionalLong readNumber(Connection connection, WriteOperation operation, ReadParts read,
                                                     int timeoutSeconds) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(read.sql());
        try (statement) {
            operation.register(statement);
            statement.setQueryTimeout(timeoutSeconds);
            bind(statement, read.params());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return java.util.OptionalLong.empty();
                long value = result.getLong(1);
                return result.wasNull() ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(value);
            }
        } finally {
            operation.clear(statement);
        }
    }

    private static int executeRetentionDelete(Connection connection, WriteOperation operation, DeleteParts delete,
                                              int timeoutSeconds) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(delete.sql());
        try (statement) {
            operation.register(statement);
            statement.setQueryTimeout(timeoutSeconds);
            bind(statement, delete.params());
            return statement.executeUpdate();
        } finally {
            operation.clear(statement);
        }
    }

    private <T> T runRead(CheckedSupplier<T> supplier) {
        return runRead(supplier, READ_QUEUE_WAIT_LIMIT_MILLIS);
    }

    /**
     * 6 b: a read that has not started within {@code waitLimitMillis} is given up at once (STORAGE_UNAVAILABLE,
     * busy text in the game) and never starts later. A read that has started runs to its end, bounded by its
     * statement timeouts, as before.
     */
    private <T> T runRead(CheckedSupplier<T> supplier, long waitLimitMillis) {
        ReadOperation operation = new ReadOperation();
        if (!admitReadOperation(operation)) {
            throw recordQueryFailure(EventTrailQueryException.storageUnavailable(
                    new SQLException("EventTrail storage is not ready", "08003")));
        }
        try {
            Future<T> future = submitReadOperation(operation, supplier);
            T result;
            try {
                result = future.get(Math.max(1L, waitLimitMillis), TimeUnit.MILLISECONDS);
            } catch (TimeoutException waitLimitReached) {
                // Exactly one of the worker (QUEUED -> STARTED) and this caller (QUEUED -> EXPIRED) wins.
                if (operation.tryExpire()) {
                    giveUpQueuedRead(operation, future);
                    // Built without a cause: a TimeoutException in the chain would classify it as TIMEOUT.
                    throw new ReadQueueWaitExpiredException(waitLimitMillis);
                }
                // The worker started it in the same instant: wait for that result, exactly as before the limit.
                result = future.get();
            }
            markDatabaseSuccess();
            return result;
        } catch (InterruptedException error) {
            operation.cancel();
            Thread.currentThread().interrupt();
            throw recordQueryFailure(error);
        } catch (CancellationException error) {
            throw recordQueryFailure(error);
        } catch (Exception error) {
            throw recordQueryFailure(error);
        } finally {
            if (!operation.workerStarted() || operation.workerFinished()) {
                activeReadOperations.remove(operation);
            }
        }
    }

    /**
     * 6 b: the caller gave a still-queued read up (it won QUEUED -> EXPIRED). This is the only place that untracks
     * it and releases the backend for it, because its worker never starts it: tracking removal and the SQLite
     * release (SQLiteStorage#backendOperationFinished) happen exactly once.
     */
    private void giveUpQueuedRead(ReadOperation operation, Future<?> future) {
        Runnable queuedTask = operation.queuedTask();
        if (queuedTask != null) readExecutor.remove(queuedTask);
        future.cancel(false);
        activeReadOperations.remove(operation);
        backendOperationFinished();
    }

    /** Package-visible deterministic seam for exercising the shared read lifecycle. */
    final <T> T runTrackedReadForTest(Callable<T> task) {
        return runRead(task::call);
    }

    /** 6 b test seam: the same read lifecycle with a short wait limit. */
    final <T> T runTrackedReadForTest(Callable<T> task, long waitLimitMillis) {
        return runRead(task::call, waitLimitMillis);
    }

    /** 6 b test view: "waited" notices written so far, and reads given up since the last notice. */
    final ReadQueueWaitNotices readQueueWaitNoticesForTest() {
        synchronized (readQueueWaitNoticeLock) {
            return new ReadQueueWaitNotices(readQueueWaitNoticesWritten, readQueueWaitGivenUpSinceNotice);
        }
    }

    record ReadQueueWaitNotices(long noticesWritten, long givenUpSinceLastNotice) {}

    /** 6 b: at most one WARN every 60 s; it says how many reads were given up since the previous one. */
    private void noteReadQueueWaitExpired(ReadQueueWaitExpiredException expired) {
        long givenUp;
        synchronized (readQueueWaitNoticeLock) {
            readQueueWaitGivenUpSinceNotice++;
            long now = System.nanoTime();
            if (readQueueWaitNoticeWritten
                    && now - readQueueWaitNoticeNanos < READ_QUEUE_WAIT_NOTICE_INTERVAL_NANOS) {
                return;
            }
            readQueueWaitNoticeWritten = true;
            readQueueWaitNoticeNanos = now;
            givenUp = readQueueWaitGivenUpSinceNotice;
            readQueueWaitGivenUpSinceNotice = 0L;
            readQueueWaitNoticesWritten++;
        }
        LOGGER.warn("EventTrail {} database reads waited more than {} for a free read worker; {} given up since the "
                + "last notice", getBackendName(), waitText(expired.waitLimitMillis()), givenUp);
    }

    /** "30 s" for whole seconds (the production limit), otherwise milliseconds (test seams). */
    static String waitText(long millis) {
        return millis % 1_000L == 0L ? (millis / 1_000L) + " s" : millis + " ms";
    }

    private EventTrailQueryException recordQueryFailure(Throwable error) {
        EventTrailQueryException queryFailure = EventTrailQueryException.classify(error, isReady());
        Throwable technicalCause = queryFailure.getCause() == null ? queryFailure : queryFailure.getCause();
        if (technicalCause instanceof InterruptedException || technicalCause instanceof CancellationException) {
            LOGGER.debug("EventTrail {} database read was canceled", getBackendName());
        } else if (technicalCause instanceof ReadQueueWaitExpiredException expired) {
            // 6 b: before the generic RejectedExecutionException branch, so the log says "waited", not "full".
            noteReadQueueWaitExpired(expired);
        } else if (technicalCause instanceof RejectedExecutionException) {
            LOGGER.warn("EventTrail {} database read queue is full; the query was rejected without caller-thread execution",
                    getBackendName());
        } else if (queryFailure.getCategory() == EventTrailQueryException.Category.STORAGE_UNAVAILABLE &&
                isConnectionFailure(technicalCause)) {
            logDatabaseFailure("run EventTrail query", technicalCause);
        } else if (EventTrailDiagnostics.containsSqlException(technicalCause)) {
            LOGGER.error(
                    "EventTrail query failed using {} storage (category={}, {}).",
                    getBackendName(), queryFailure.getCategory(),
                    EventTrailDiagnostics.safeFailureSummary(technicalCause));
        } else {
            LOGGER.error(
                    "EventTrail query failed using {} storage (category={}, {}).",
                    getBackendName(), queryFailure.getCategory(),
                    EventTrailDiagnostics.safeFailureSummary(technicalCause));
        }
        return queryFailure;
    }

    private void logSanitizedDatabaseError(String operation, Throwable error) {
        LOGGER.error(
                "Failed to {} using {} storage ({}).",
                operation, getBackendName(), EventTrailDiagnostics.safeFailureSummary(error));
    }

    private void logUnexpectedStorageFailure(String operation, Throwable error) {
        logSanitizedDatabaseError(operation, error);
    }

    /**
     * Connection outages can cause one failure per queued write/query. EventTrail
     * retains first-seen diagnostics without periodic reminders. JDBC
     * diagnostics use only exception type and SQLState, never driver messages.
     */
    private void logDatabaseFailure(String operation, Throwable error) {
        if (!isConnectionFailure(error)) {
            if (EventTrailDiagnostics.containsSqlException(error)) {
                logSanitizedDatabaseError(operation, error);
            } else {
                logSanitizedDatabaseError(operation, error);
            }
            return;
        }

        // Advisor condition C3: the database may come back as another one (restored or replaced), so no id read
        // before the outage is used after it.
        forgetCachedIds();
        long now = System.currentTimeMillis();
        synchronized (outageLogLock) {
            if (outageStartedAt < 0L) outageStartedAt = now;
            suppressedOutageErrors++;
        }
        if (claimDiagnostic(OperationalDiagnostic.CONNECTION_OUTAGE)) {
            LOGGER.warn(
                    "EventTrail connectivity diagnostic: database unavailable while attempting to {} using {} storage ({}). " +
                            "Repeated observations update cached status; there are no periodic reminders.",
                    operation, getBackendName(), EventTrailDiagnostics.safeFailureSummary(error));
        }
    }

    private void markDatabaseSuccess() {
        long now = System.currentTimeMillis();
        long outageDurationMs;
        synchronized (outageLogLock) {
            if (outageStartedAt < 0L) return;

            outageDurationMs = Math.max(0L, now - outageStartedAt);
            outageStartedAt = -1L;
            suppressedOutageErrors = 0;
        }
        if (claimDiagnostic(OperationalDiagnostic.CONNECTION_AVAILABLE)) {
            LOGGER.info(
                    "EventTrail database connectivity succeeded for {} storage after {}s; this does not establish recording recovery.",
                    getBackendName(), Math.max(1L, outageDurationMs / 1000L));
        }
    }

    /**
     * No-drop item 2 (Owner, 10:00 AM 11-24: "a WARN about once a minute"): rows dropped for lack of room (the memory
     * queue's count and payload refusals, which the spool's breakdown splits by cause) get one WARN at most every
     * {@value #DROP_WARN_INTERVAL_MILLIS} ms, carrying the rows since the last line and the totals by cause. The first
     * drop of a run is reported at once; rows not yet reported are flushed by the writer loop once the interval has
     * passed, and when the writer ends. Logged outside every storage lock.
     */
    static final long DROP_WARN_INTERVAL_MILLIS = 60_000L;
    private final Object dropWarnLock = new Object();
    private boolean dropWarnWritten;
    private long dropWarnLastMillis;
    private long dropWarnReportedRows;
    /** The spool's breakdown (full, unwritable, off, behind, floor) at the last WARN, to name the new rows' causes. */
    private final long[] dropWarnReportedCauses = new long[5];

    final void warnDropsIfDue(boolean force) {
        long total = rejectedFullWrites.get() + rejectedPayloadWrites.get();
        long since;
        long[] causes;
        long[] newSince;
        synchronized (dropWarnLock) {
            since = total - dropWarnReportedRows;
            if (since <= 0L) return;
            long now = diagnosticNowMillis();
            // A wall clock that stepped back counts as due once; the new time then starts the next interval.
            boolean due = force || !dropWarnWritten || now < dropWarnLastMillis
                    || now - dropWarnLastMillis >= DROP_WARN_INTERVAL_MILLIS;
            if (!due) return;
            dropWarnWritten = true;
            dropWarnLastMillis = now;
            dropWarnReportedRows = total;
            // The spool's breakdown of the same rows, read under this lock (a leaf; the counters are atomics), so the
            // causes since the last WARN are split between two callers, never named twice.
            DiskSpool diskSpool = spool;
            causes = diskSpool == null ? null : new long[] {diskSpool.refusedFullRows.get(),
                    diskSpool.refusedUnwritableRows.get(), diskSpool.refusedOffRows.get(),
                    diskSpool.refusedBehindRows.get(), diskSpool.refusedFloorRows.get()};
            newSince = new long[5];
            if (causes != null) {
                for (int i = 0; i < causes.length; i++) {
                    newSince[i] = Math.max(0L, causes[i] - dropWarnReportedCauses[i]);
                    dropWarnReportedCauses[i] = Math.max(dropWarnReportedCauses[i], causes[i]);
                }
            }
        }
        LOGGER.warn("EventTrail dropped {} (not stored) since its last report, {} since startup, because {}. "
                + "By cause since startup: {}. See /eventtrail status.",
                auditRows(since), total, dropReason(causes, newSince), dropBreakdown(causes, total));
    }

    /**
     * An action refused because one of its rows failed its own encode check: one WARN at most every
     * {@value #DROP_WARN_INTERVAL_MILLIS} ms, naming the action kind only (never the payload), with the actions refused
     * since the last WARN and since startup. Called before any storage lock is taken.
     */
    private void warnInvalidRow(AuditAction action, int rows) {
        long since;
        long total;
        synchronized (invalidRowWarnLock) {
            invalidRowActionsTotal++;
            invalidRowActionsUnreported++;
            long now = diagnosticNowMillis();
            boolean due = !invalidRowWarnWritten || now < invalidRowWarnLastMillis
                    || now - invalidRowWarnLastMillis >= DROP_WARN_INTERVAL_MILLIS;
            if (!due) return;
            invalidRowWarnWritten = true;
            invalidRowWarnLastMillis = now;
            since = invalidRowActionsUnreported;
            total = invalidRowActionsTotal;
            invalidRowActionsUnreported = 0L;
        }
        LOGGER.warn("EventTrail did not store a {} action ({}): one of its rows failed EventTrail's own check before "
                        + "writing. Refused actions like this: {} since the last such warning, {} since startup. "
                        + "They are counted in /eventtrail status under \"Dropped before admission\".",
                action == null ? "unknown" : action.name(), auditRows(rows), since, total);
    }

    private final Object invalidRowWarnLock = new Object();
    private boolean invalidRowWarnWritten;
    private long invalidRowWarnLastMillis;
    private long invalidRowActionsTotal;
    private long invalidRowActionsUnreported;

    /** "1 audit row" / "2 audit rows": the WARN's count in plain words. */
    static String auditRows(long rows) {
        return rows + (rows == 1L ? " audit row" : " audit rows");
    }

    /**
     * MINOR-4 (own check 1): the real cause of the rows dropped since the last WARN, from the spool's breakdown of
     * those same rows: the spool off, the spool unwritable, or memory and the spool both full. With no spool at all,
     * memory was full and nothing else could take them.
     */
    static String dropReason(long[] causes, long[] newSince) {
        if (causes == null) return "memory was full and the disk spool is not in use";
        List<String> reasons = new ArrayList<>(5);
        if (newSince[0] > 0L) reasons.add("memory and the disk spool were both full");
        if (newSince[1] > 0L) reasons.add("memory was full and the disk spool could not be written");
        if (newSince[2] > 0L) reasons.add("memory was full and the disk spool was off");
        // Owner Q412 A: the waiting room's cause in the plainer form, in the waiting-room WARN's words.
        if (newSince[3] > 0L) reasons.add("the memory set aside for actions waiting to be written to disk was full");
        // Owner Q413 (a) A: the drive's free-space floor, its own cause.
        if (newSince[4] > 0L) {
            reasons.add("memory was full and the drive had less than " + DiskSpool.FLOOR_BYTES / (1024L * 1024L)
                    + " MiB free");
        }
        return reasons.isEmpty() ? "memory was full" : String.join("; and ", reasons);
    }

    /**
     * The since-startup breakdown, in the order {full, unwritable, off, behind, floor}; "waiting memory full" (Owner
     * Q405 A: the waiting room) and "drive low on space" (Owner Q413 (a) A: the floor) are named only when not 0.
     */
    static String dropBreakdown(long[] causes, long total) {
        if (causes == null) return "memory full " + total;
        return "disk spool full " + causes[0] + ", spool unwritable " + causes[1] + ", spool off " + causes[2]
                + (causes[3] > 0L ? ", waiting memory full " + causes[3] : "")
                + (causes[4] > 0L ? ", drive low on space " + causes[4] : "");
    }

    private void logWritePressure(WritePressureReason reason) {
        synchronized (writePressureLogLock) {
            // Only the two capacity refusals mean a full buffer; size refusals say nothing about saturation.
            if (reason == WritePressureReason.COUNT_CAPACITY || reason == WritePressureReason.PAYLOAD_CAPACITY) {
                bufferSaturated = true;
            }
        }
        OperationalDiagnostic diagnostic = switch (reason) {
            case COUNT_CAPACITY -> OperationalDiagnostic.PRESSURE_COUNT;
            case PAYLOAD_CAPACITY -> OperationalDiagnostic.PRESSURE_PAYLOAD;
            case OVERSIZED_ENTRY -> OperationalDiagnostic.PRESSURE_OVERSIZED;
            case OVERSIZED_ACTION -> OperationalDiagnostic.PRESSURE_ACTION_ROWS;
            case OVERSIZED_ACTION_PAYLOAD -> OperationalDiagnostic.PRESSURE_ACTION_PAYLOAD;
        };
        if (claimDiagnostic(diagnostic)) {
            bufferFullErrorLogs.incrementAndGet();
            LOGGER.warn(
                    "EventTrail {} write-pressure diagnostic ({}, {} pending/{}, {} estimated payload bytes/{}). " +
                            "Rejected totals: count={}, payload={}, oversized={}. Accepted buffered entries remain volatile; " +
                            "rejected entries were not queued. Check /eventtrail status; no periodic reminders are emitted.",
                    getBackendName(), reason.description(), pendingWrites.get(), WRITE_BUFFER_CAPACITY,
                    pendingPayloadBytes.get(), maxPendingPayloadBytes(), rejectedFullWrites.get(),
                    rejectedPayloadWrites.get(), rejectedOversizedWrites.get());
        }
    }

    private long totalCapacityRejections() {
        return rejectedFullWrites.get() + rejectedPayloadWrites.get() + rejectedOversizedWrites.get();
    }

    private void logWriteRecoveryIfNeeded(int attempts, int batchSize) {
        boolean recoveredFromPressure;
        synchronized (writePressureLogLock) {
            recoveredFromPressure = bufferSaturated;
            if (recoveredFromPressure) {
                bufferSaturated = false;
            }
        }

        int suppressedRetries;
        long retryDurationMs;
        synchronized (writeRetryLogLock) {
            suppressedRetries = suppressedWriteRetryErrors;
            // M-4 (review-01 NIT-1): a wall clock that stepped back since the stall's latest failure moves the origin
            // back by the same step, so the recovery line keeps the time the stall had already lasted.
            long now = diagnosticNowMillis();
            long origin = writeRetryStartedAt;
            if (origin >= 0L && now < writeRetryLastSeenAt) origin = Math.max(0L, origin - (writeRetryLastSeenAt - now));
            retryDurationMs = origin < 0L ? 0L : Math.max(0L, now - origin);
            writeRetryStartedAt = -1L;
            suppressedWriteRetryErrors = 0;
            stallWarningsThisStall = 0L;
        }

        // A commit ends a lasting stall: report it once and re-arm the stall warning for the next one.
        if (releaseDiagnostic(OperationalDiagnostic.WRITE_STALL)) {
            LOGGER.info(
                    "EventTrail database writes recovered for {} storage after {} min of retries; {} pending.",
                    getBackendName(), retryDurationMs / 60_000L, pendingWrites.get());
        }

        if ((attempts > 1 || recoveredFromPressure) && claimDiagnostic(OperationalDiagnostic.WRITE_PROGRESS)) {
            LOGGER.info(
                    "EventTrail {} database write progress: after {} attempt(s) and {}s, commit-confirmed a batch of {}; {} " +
                            "pending write(s). Suppressed retry errors: {}. Rejected writes since startup: {}.",
                    getBackendName(), attempts, Math.max(1L, retryDurationMs / 1000L), batchSize, pendingWrites.get(),
                    suppressedRetries, totalCapacityRejections());
        }
    }

    /**
     * Ends the retry duration of a unit that was resolved without a commit (dropped as permanently failed), so
     * the stall warning and the progress line measure only from the next retryable failure (writer-01 2.8,
     * review-01 NIT-3). An outstanding stall warning stays claimed until a commit releases it (and prints the
     * recovery line); the next stall's repeated warnings count from its own first failure (af-1 F8).
     */
    private void resetWriteRetryClock() {
        synchronized (writeRetryLogLock) {
            writeRetryStartedAt = -1L;
            stallWarningsThisStall = 0L;
        }
    }

    /**
     * af-1 F7 (writer thread): adds one discarded batch to the drop report and writes the ERROR line when none
     * was written in this run yet or {@link #DROPPED_BATCH_LOG_INTERVAL_MILLIS} has passed since the last one.
     * Only the figures are taken under the report's own lock; logging happens outside it. The counters
     * (permanentFailed) are updated by resolvePending as before.
     */
    private void recordDroppedBatch(int rows, int attempts, DropReason reason, String diagnostic) {
        recordDroppedBatch(rows, attempts, reason, diagnostic, null);
    }

    /**
     * R8 item 7: as above, with {@code uncertainDetail} (rows, the id range or "no ids", and the time range) for a
     * batch whose rows may still be in the database; null for none.
     */
    private void recordDroppedBatch(int rows, int attempts, DropReason reason, String diagnostic,
                                    String uncertainDetail) {
        DroppedBatchLine line;
        synchronized (droppedBatchLog) {
            DroppedBatchLog log = droppedBatchLog;
            log.rows += rows;
            log.batches++;
            log.batchesByReason[reason.ordinal()]++;
            if (log.diagnostics.contains(diagnostic) || log.diagnostics.size() < MAX_DROP_LINE_DIAGNOSTICS) {
                log.diagnostics.add(diagnostic);
            } else {
                log.diagnosticsOmitted++;
            }
            if (uncertainDetail != null) {
                if (log.uncertainDetails.size() < MAX_DROP_LINE_DIAGNOSTICS) {
                    log.uncertainDetails.add(uncertainDetail);
                } else {
                    log.uncertainDetailsOmitted++;
                }
            }
            log.lastAttempts = attempts;
            line = takeDroppedBatchLineIfDue(false);
        }
        if (line != null) logDroppedBatchLine(line);
    }

    /**
     * af-1 F7: writes the drop line for drops held back by the rate limit. {@code force} (the writer's end and
     * storage close) ignores the interval, so no drop of a run stays unreported; otherwise the line waits until
     * the interval since the previous line has passed. Called by the writer thread, and by the closing thread
     * after the writer ended or was abandoned; the lock only guards the figures.
     */
    private void flushDroppedBatchLog(boolean force) {
        DroppedBatchLine line;
        synchronized (droppedBatchLog) {
            line = takeDroppedBatchLineIfDue(force);
        }
        if (line != null) logDroppedBatchLine(line);
    }

    /** Under the {@link #droppedBatchLog} lock: the pending figures, reset, when a line is due; else null. */
    private DroppedBatchLine takeDroppedBatchLineIfDue(boolean force) {
        DroppedBatchLog log = droppedBatchLog;
        if (log.batches == 0L) return null;
        long now = diagnosticNowMillis();
        // A wall clock that stepped back counts as due once; the new time then starts the next interval.
        boolean due = force || !log.lineWritten || now < log.lastLineMillis
                || now - log.lastLineMillis >= DROPPED_BATCH_LOG_INTERVAL_MILLIS;
        if (!due) return null;
        DroppedBatchLine line = new DroppedBatchLine(log.rows, log.batches, log.batchesByReason.clone(),
                List.copyOf(log.diagnostics), log.diagnosticsOmitted, log.lastAttempts,
                List.copyOf(log.uncertainDetails), log.uncertainDetailsOmitted);
        log.lineWritten = true;
        log.lastLineMillis = now;
        log.rows = 0L;
        log.batches = 0L;
        java.util.Arrays.fill(log.batchesByReason, 0L);
        log.diagnostics.clear();
        log.diagnosticsOmitted = 0L;
        log.uncertainDetails.clear();
        log.uncertainDetailsOmitted = 0L;
        return line;
    }

    /**
     * af-1 F7: one batch keeps the original drop line (rows, attempts, the in-doubt sentence, its diagnostic);
     * several batches get one line with the rows and batches since the previous line, each reason with its
     * batch count, and the distinct diagnostics. Both start "could not confirm persistence"; the in-doubt
     * sentence is present exactly when a batch of the line was not retry-safe.
     */
    private void logDroppedBatchLine(DroppedBatchLine line) {
        boolean notRetrySafe = line.batchesByReason()[DropReason.COMMIT_OUTCOME_UNKNOWN.ordinal()] > 0L
                || line.batchesByReason()[DropReason.CONNECTION_NOT_PROVEN_DISCARDED.ordinal()] > 0L;
        String inDoubt = notRetrySafe
                ? " The transaction outcome could not be proven safe to retry without risking duplicate rows."
                : "";
        // R8 item 7: after the landed texts, never in place of them.
        String uncertain = line.uncertainDetails().isEmpty() ? ""
                : " In doubt (may already be stored, never written twice): " + String.join("; ", line.uncertainDetails())
                + (line.uncertainDetailsOmitted() == 0L ? ""
                        : " (and " + line.uncertainDetailsOmitted() + " more batch(es))") + ".";
        if (!uncertain.isEmpty()) {
            logInDoubtDroppedBatchLine(line, inDoubt, uncertain);
            return;
        }
        if (line.batches() == 1L) {
            LOGGER.error(
                    "EventTrail could not confirm persistence of {} accepted audit entr{} using {} storage after {} attempt(s). " +
                            "The batch has been discarded to prevent an infinite write stall.{} Diagnostic: {}.{}",
                    line.rows(), line.rows() == 1L ? "y" : "ies", getBackendName(), line.lastAttempts(), inDoubt,
                    line.diagnostics().isEmpty() ? "" : line.diagnostics().get(0), uncertain);
            return;
        }
        StringBuilder reasons = new StringBuilder();
        for (DropReason reason : DropReason.values()) {
            long count = line.batchesByReason()[reason.ordinal()];
            if (count == 0L) continue;
            if (reasons.length() > 0) reasons.append("; ");
            reasons.append(reason.text).append(": ").append(count).append(count == 1L ? " batch" : " batches");
        }
        LOGGER.error(
                "EventTrail could not confirm persistence of {} accepted audit entr{} in {} batches using {} storage " +
                        "since the previous such line. The batches have been discarded to prevent an infinite write " +
                        "stall.{} Reasons: {}. Diagnostics: {}{}. Permanently discarded without commit confirmation " +
                        "since startup: {}.{}{}",
                line.rows(), line.rows() == 1L ? "y" : "ies", line.batches(), getBackendName(), inDoubt, reasons,
                String.join(" | ", line.diagnostics()),
                line.diagnosticsOmitted() == 0L ? ""
                        : " (and " + line.diagnosticsOmitted() + " more batch(es) with other diagnostics)",
                permanentFailedWrites.get(), uncertain,
                inDoubtWrites.get() == 0L ? "" : " Of those, in doubt (may already be stored): " + inDoubtWrites.get() + ".");
    }

    /**
     * The drop line when at least one of its batches is in doubt: those entries may already be stored and are not
     * sent again, so this line never says the batch was discarded. Lines without an in-doubt batch keep the text
     * above unchanged.
     */
    private void logInDoubtDroppedBatchLine(DroppedBatchLine line, String inDoubt, String uncertain) {
        if (line.batches() == 1L) {
            LOGGER.error(
                    "EventTrail could not confirm persistence of {} accepted audit entr{} using {} storage after {} attempt(s). " +
                            "The batch is not sent again, so it is never stored twice.{} Diagnostic: {}.{}",
                    line.rows(), line.rows() == 1L ? "y" : "ies", getBackendName(), line.lastAttempts(), inDoubt,
                    line.diagnostics().isEmpty() ? "" : line.diagnostics().get(0), uncertain);
            return;
        }
        StringBuilder reasons = new StringBuilder();
        for (DropReason reason : DropReason.values()) {
            long count = line.batchesByReason()[reason.ordinal()];
            if (count == 0L) continue;
            if (reasons.length() > 0) reasons.append("; ");
            reasons.append(reason == DropReason.CONNECTION_NOT_PROVEN_DISCARDED
                            ? "uncertain connection not proven closed" : reason.text)
                    .append(": ").append(count).append(count == 1L ? " batch" : " batches");
        }
        LOGGER.error(
                "EventTrail could not confirm persistence of {} accepted audit entr{} in {} batches using {} storage " +
                        "since the previous such line. These batches are not sent again, so none is stored twice.{} " +
                        "Reasons: {}. Diagnostics: {}{}. Entries without commit confirmation since startup: {}.{}{}",
                line.rows(), line.rows() == 1L ? "y" : "ies", line.batches(), getBackendName(), inDoubt, reasons,
                String.join(" | ", line.diagnostics()),
                line.diagnosticsOmitted() == 0L ? ""
                        : " (and " + line.diagnosticsOmitted() + " more batch(es) with other diagnostics)",
                permanentFailedWrites.get(), uncertain,
                inDoubtWrites.get() == 0L ? "" : " Of those, in doubt (may already be stored): " + inDoubtWrites.get() + ".");
    }

    /**
     * The original signature, kept for RecordingProducerLogTest's reflective call (no production caller): the
     * same lines with the failure's message-free summary and chain codes (fix-03 C), no lost-connection part.
     */
    private void logRetryableWriteFailure(int batchSize, SQLException error) {
        logRetryableWriteFailure(batchSize, EventTrailDiagnostics.safeFailureSummary(error)
                + ", chain=" + failureChainCodes(error));
    }

    private void logRetryableWriteFailure(int batchSize, String diagnostic) {
        long now = diagnosticNowMillis();
        long retryStartedAt;
        boolean stallWarningDue = false;
        synchronized (writeRetryLogLock) {
            if (writeRetryStartedAt < 0L) {
                writeRetryStartedAt = now;
            } else if (now < writeRetryLastSeenAt) {
                // M-4: the wall clock stepped back. Move the stall origin back by the same step (as F7 guards its
                // line interval against a step back), so the stall keeps the time it had already lasted and the
                // step delays neither the first nor a repeated warning. Never below 0 (negative means "no stall").
                writeRetryStartedAt = Math.max(0L, writeRetryStartedAt - (writeRetryLastSeenAt - now));
            }
            writeRetryLastSeenAt = now;
            suppressedWriteRetryErrors++;
            retryStartedAt = writeRetryStartedAt;
            // af-1 F8: one warning for each full 5 minutes of the same stall. A failure seen late (one attempt
            // that took long) warns once for all the periods it passed, never once per missed period.
            long periods = (now - retryStartedAt) / WRITE_STALL_WARN_MILLIS;
            if (periods > stallWarningsThisStall) {
                stallWarningsThisStall = periods;
                stallWarningDue = true;
            }
        }
        if (claimDiagnostic(OperationalDiagnostic.WRITE_RETRY)) {
            LOGGER.warn(
                    "EventTrail could not persist a batch of {} audit entr{} using {} storage. " +
                            "The accepted volatile batch remains pending and will be retried ({}); repeated failures update status only.",
                    batchSize, batchSize == 1 ? "y" : "ies", getBackendName(), diagnostic);
        }
        // The first-seen texts above print once per run; a lasting stall gets a warning of its own after 5 minutes,
        // repeated every 5 minutes while it lasts (af-1 F8). The first warning claims WRITE_STALL, so the commit
        // that ends the stall prints the recovery line once (writer-01 2.8).
        long stalledMs = now - retryStartedAt;
        if (stallWarningDue) {
            claimDiagnostic(OperationalDiagnostic.WRITE_STALL);
            LOGGER.warn(
                    "EventTrail has retried database writes for {} min without a successful commit using {} storage " +
                            "({} pending, rejected writes since startup: {}). Accepted entries stay pending; " +
                            "check /eventtrail status. This warning repeats every 5 minutes while the stall lasts. " +
                            "Last failure: {}.",
                    stalledMs / 60_000L, getBackendName(), pendingWrites.get(), totalCapacityRejections(), diagnostic);
        }
    }

    /**
     * fix-03 C: the writer's message-free diagnostic for a failed attempt: the batch failure's safe summary, the
     * SQLState and vendor code of each link of its cause and next-exception chain, and, when the attempt's rollback
     * failed with a connection outage, "connection lost" with that rollback failure's summary and chain. Exception
     * messages are never copied (they can hold row values or endpoints).
     */
    private static String writeFailureDiagnostic(BatchWriteFailure failure) {
        StringBuilder text = new StringBuilder(EventTrailDiagnostics.safeFailureSummary(failure.getCause()))
                .append(", chain=").append(failureChainCodes(failure.getCause()));
        SQLException lost = failure.connectionLostBy();
        if (lost != null) {
            text.append("; connection lost: the rollback failed with ")
                    .append(EventTrailDiagnostics.safeFailureSummary(lost))
                    .append(", chain=").append(failureChainCodes(lost));
        }
        return text.toString();
    }

    /** Bounded number of chain links {@link #failureChainCodes} prints. */
    private static final int MAX_DIAGNOSTIC_CHAIN_LINKS = 8;

    /**
     * "[Type state/vendor, ...]" for each throwable of {@link EventTrailDiagnostics#failureChain}: simple type name,
     * then SQLState and vendor code for a SQLException ("-" for an absent state). No message text.
     * Legend: "BatchUpdateException S1009/0" = type, SQLState S1009, vendor error code 0 ("state/vendor").
     */
    static String failureChainCodes(Throwable error) {
        List<String> links = new ArrayList<>();
        for (Throwable current : EventTrailDiagnostics.failureChain(error)) {
            if (links.size() == MAX_DIAGNOSTIC_CHAIN_LINKS) {
                links.add("...");
                break;
            }
            String type = current.getClass().getSimpleName();
            type = EventTrailDiagnostics.sanitizeLogValue(type == null || type.isBlank() ? "UnknownFailure" : type, 64);
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                links.add(type + " " + (state == null || state.isBlank() ? "-"
                        : EventTrailDiagnostics.sanitizeLogValue(state, 16)) + "/" + sql.getErrorCode());
            } else {
                links.add(type);
            }
        }
        return "[" + String.join(", ", links) + "]";
    }

    /**
     * fix-03 A hardening: true when any link of {@code failure}'s cause and next-exception chain reports a definite
     * refusal of the statement or its rows (SQLState class 22 data exception, 23 integrity constraint violation,
     * 42 syntax error or access rule violation, 45 MySQL user-defined SIGNAL). Such a failure keeps the bounded
     * path even when its rollback then failed with a connection outage.
     */
    static boolean isDefiniteRowRefusal(SQLException failure) {
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && (state.startsWith("22") || state.startsWith("23")
                        || state.startsWith("42") || state.startsWith("45"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isConnectionFailure(Throwable error) {
        return EventTrailDiagnostics.isConnectionOutage(error);
    }

    @Override
    public void close() {
        try (EventTrailJdbcLogScope.Scope ignored = EventTrailJdbcLogScope.open()) {
            closeScoped();
        }
    }

    private void closeScoped() {
        Thread writer;
        long shutdownTimeout;
        synchronized (writeLifecycleLock) {
            if (closeStarted) return;
            closeStarted = true;
            acceptingWrites = false;
            writerStateVersion++;
            ready = false;
            writeShutdownRequested = true;
            shutdownTimeout = writeShutdownTimeoutMillis();
            writerShutdownDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeout);
            writer = writerThread;
        }
        publishWriteObservation();

        // Stop and cancel investigation reads immediately. Writer flushing may
        // use most of the shutdown deadline, so reads must not wait behind it.
        cancelActiveReads();
        cancelAuxiliaryMutations();

        int pendingAtStart = pendingWrites.get();
        LOGGER.info(
                "Shutting down {} storage with {} pending database write(s); allowing up to {}s to flush.",
                getBackendName(), pendingAtStart, Math.max(1L, shutdownTimeout / 1000L));

        boolean interrupted = false;
        if (writer != null) {
            try {
                writer.join(shutdownTimeout);
            } catch (InterruptedException e) {
                interrupted = true;
            }

            if (writer.isAlive()) {
                if (activeWriteOperation.diagnostics != null) JdbcShutdownDiagnostics.force(
                        activeWriteOperation.diagnostics, writerShutdownDeadlineNanos, interrupted);
                forceWriterStop = true;
                writer.interrupt();
                activeWriteOperation.cancel();
                abortActiveWriteConnection();
                try {
                    writer.join(WRITER_ABORT_GRACE_MS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }

        if (writer != null && writer.isAlive()) {
            LOGGER.error(
                    "EventTrail {} database writer did not terminate after the bounded shutdown deadline; {} accepted write(s) remain unresolved.",
                    getBackendName(), pendingWrites.get());
        }

        // writer-spool design-02 5.2: writer ended -> CLOSE and a bounded wait (L13); writer alive or the wait
        // expired -> abandoned: no clean mark; only the spool thread closes the connection, after its running call.
        DiskSpool diskSpool = spool;
        boolean spoolClosedInTime = diskSpool == null
                || diskSpool.close(writer == null || !writer.isAlive(), DiskSpool.CLOSE_WAIT_MILLIS);

        boolean readsTerminated = awaitReadExecutorShutdown();
        logReadShutdownResult(readsTerminated);
        awaitAuxiliaryMutations();
        closeDataSourceQuietly();
        if (interrupted) Thread.currentThread().interrupt();

        // af-1 F7: a writer abandoned at the deadline cannot flush its own drop report; this thread does it.
        flushDroppedBatchLog(true);
        WriteBufferStats stats = getWriteBufferStats();
        // m-10 (design-02 11.3): for this run's own actions, accepted = written + waiting on disk + could not be
        // stored + unreadable + expired + permanentFailed + shutdownLost + pending + staged but not confirmed.
        DiskSpool.SpoolStats spoolStats = diskSpool == null ? null : diskSpool.stats();
        long waitingOnDisk = spoolStats == null ? 0L : spoolStats.waitingThisRunRows();
        long spoolUnresolved = spoolStats == null ? 0L : spoolStats.couldNotStoreRows()
                + spoolStats.unresolvedThisRunRows() + spoolStats.stagedRows();
        if (spoolStats != null) logSpoolCloseLines(diskSpool, spoolStats, spoolClosedInTime);
        if (diskSpool != null && diskSpool.fileDamaged() && waitingOnDisk > 0) {
            // R-4 (r9): this run's rows still in a file damaged in the run are not "waiting to be written": the next
            // start sets that file aside (7.3), so they are unresolved here.
            LOGGER.error("EventTrail disk spool at close: {} action row(s) of this run stay in a spool file that failed "
                    + "during the run ({}); it is set aside at the next start and they are not written.",
                    waitingOnDisk, diskSpool.damagedReason());
            spoolUnresolved += waitingOnDisk;
            waitingOnDisk = 0L;
        }
        // af-1 F4: refusals after the writer stopped make the close incomplete as well, and are stated as a figure.
        if (waitingOnDisk > 0 && stats.pending() == 0 && stats.shutdownLost() == 0 && stats.permanentFailed() == 0
                && stats.rejectedClosed() == 0 && spoolUnresolved == 0
                && stats.written() + waitingOnDisk == stats.accepted()) {
            LOGGER.info(
                    "{} storage closed after persisting {} of {} accepted database write(s); {} action rows are waiting "
                            + "on disk and will be written at the next start. "
                            + "Rejected by count limit/payload limit/entry-size limit or failed own check: {}/{}/{}.",
                    getBackendName(), stats.written(), stats.accepted(), waitingOnDisk, stats.rejectedFull(),
                    stats.rejectedPayload(), stats.rejectedOversized());
        } else if (stats.pending() == 0 && stats.shutdownLost() == 0 && stats.permanentFailed() == 0 &&
                stats.rejectedClosed() == 0 && spoolUnresolved == 0 && waitingOnDisk == 0
                && stats.written() == stats.accepted()) {
            LOGGER.info(
                    "{} storage closed after persisting all {} accepted database write(s). " +
                            "Rejected by count limit/payload limit/entry-size limit or failed own check: {}/{}/{}.",
                    getBackendName(), stats.accepted(), stats.rejectedFull(), stats.rejectedPayload(),
                    stats.rejectedOversized());
        } else {
            // af-1 F4: rows still pending here were not resolved by the shutdown deadline (the writer was abandoned);
            // they are named as unresolved, never only as "pending". M-3: an abandoned writer can still end later and
            // report them in its own line, or commit them, so they are not called lost.
            LOGGER.error(
                    "{} storage closed with incomplete audit persistence: {} unresolved at the shutdown deadline " +
                            "(accepted, not commit-confirmed; the writer may still report or commit them later; " +
                            "{} estimated payload bytes), " +
                            "{} discarded at shutdown without commit confirmation, {} permanently discarded without commit confirmation, " +
                            "{}" +
                            "{} refused because the database writer had stopped or the storage was closing, " +
                            "rejected by count limit/payload limit/entry-size limit or failed own check: {}/{}/{}. Uncertain transactions may still have database rows.",
                    getBackendName(), stats.pending(), stats.pendingPayloadBytes(), stats.shutdownLost(),
                    stats.discardedNotInDoubt(),
                    // R8 (C1): in-doubt rows are never counted lost; they are named apart, only when there are any.
                    stats.inDoubtWrites() == 0L ? ""
                            : stats.inDoubtWrites() + " in doubt (may already be stored, never written twice), ",
                    stats.rejectedClosed(), stats.rejectedFull(), stats.rejectedPayload(),
                    stats.rejectedOversized());
        }
    }

    /** design-02 11.3: the spool's part of the shutdown summary; carried-in actions are reported apart (m-10). */
    private void logSpoolCloseLines(DiskSpool diskSpool, DiskSpool.SpoolStats s, boolean closedInTime) {
        if (diskSpool.spoolThreadDied()) {
            // R-3 (r9): nothing the stop staged reached the disk; close() counted the staged actions as not stored.
            LOGGER.error("EventTrail disk spool: its thread ended with a fatal error during the run; the actions staged "
                    + "for it were not stored and are counted as could not be stored. {} action(s) already on disk stay "
                    + "there for the next start.", s.waitingFrames());
        } else if (s.savedAtStopActions() > 0) {
            LOGGER.info("{} action(s) still in memory at the deadline were saved to the disk spool.", s.savedAtStopActions());
        }
        if (!closedInTime) {
            long actions = Math.max(0L, diskSpool.abandonedStagedActions);
            long rows = Math.max(0L, diskSpool.abandonedStagedRows);
            LOGGER.error("The disk spool did not finish closing within 5 s; up to {} accepted action(s) ({} rows) may not "
                    + "have reached the disk.", actions, rows);
        } else if (diskSpool.closedWithoutMarkWriterRunning()) {
            // MINOR-12 (r2): closed in time; only the clean mark was skipped, because the writer was still running.
            LOGGER.warn("The database writer was still running at stop, so the disk spool closed without its clean mark; "
                    + "every action it had stored is kept and is written at the next start.");
        }
        if (s.carriedInActions() > 0 || s.carriedInWrittenActions() > 0) {
            LOGGER.info("EventTrail disk spool: {} action(s) carried in from an earlier run, {} of them written this run "
                    + "({} rows), {} dropped as refused by the database.", s.carriedInActions(),
                    s.carriedInWrittenActions(), s.carriedInWrittenRows(), diskSpool.carriedInLostActions.get());
        }
        if (s.couldNotStoreActions() + s.unreadableActions() + s.expiredActions() > 0) {
            LOGGER.error("EventTrail disk spool at close: {} accepted action(s) could not be stored ({} rows), {} failed "
                    + "their check ({} rows as stored), {} expired while waiting ({} rows).", s.couldNotStoreActions(),
                    s.couldNotStoreRows(), s.unreadableActions(), s.unreadableRowsAsStored(), s.expiredActions(),
                    s.expiredRows());
        }
    }

    private void abortActiveWriteConnection() {
        Connection connection = activeWriteConnection;
        if (connection == null) return;
        abortWriteConnection(connection);
    }

    /** SQLite dispatches retirement without the generic inline logical-close fallback. */
    protected void abortWriteConnection(Connection connection) {
        JdbcShutdownDiagnostics.CancelCall diagnosticCall = activeWriteOperation.diagnostics == null
                ? null : JdbcShutdownDiagnostics.abortTarget(activeWriteOperation.diagnostics, connection);
        ConnectionAbortResult result = abortConnectionFailSafe(connection);
        if (diagnosticCall != null) JdbcShutdownDiagnostics.abortReturned(diagnosticCall, result);
        if (!result.closed()) {
            LOGGER.warn(
                    "Unable to abort EventTrail's active database write during shutdown ({}).",
                    EventTrailDiagnostics.safeFailureSummary(result.failure()));
        }
    }

    /**
     * JDBC permits drivers to implement {@link Connection#abort} differently.
     * Xerial SQLite currently returns normally without closing its connection,
     * so a successful return is not treated as proof that shutdown released the
     * database. This authoritative primitive verifies closure and invokes the
     * ordinary close fallback whenever abort did not actually close.
     */
    static ConnectionAbortResult abortConnectionFailSafe(Connection connection) {
        if (connection == null) {
            return new ConnectionAbortResult(false, false, false, true, null);
        }

        boolean abortReturned = false;
        Throwable abortFailure = null;
        try {
            connection.abort(Runnable::run);
            abortReturned = true;
        } catch (SQLException | RuntimeException failure) {
            abortFailure = failure;
        }

        boolean closedByAbort = false;
        Throwable statusFailure = null;
        try {
            closedByAbort = connection.isClosed();
        } catch (SQLException | RuntimeException failure) {
            statusFailure = failure;
        }

        boolean closeInvoked = false;
        Throwable closeFailure = null;
        if (!closedByAbort) {
            closeInvoked = true;
            try {
                connection.close();
            } catch (SQLException | RuntimeException failure) {
                closeFailure = failure;
            }
        }

        boolean closed = closedByAbort;
        if (!closed) {
            try {
                closed = connection.isClosed();
            } catch (SQLException | RuntimeException failure) {
                if (statusFailure == null) statusFailure = failure;
                else if (statusFailure != failure) statusFailure.addSuppressed(failure);
            }
        }

        Throwable unresolved = null;
        if (!closed) {
            unresolved = closeFailure != null ? closeFailure
                    : statusFailure != null ? statusFailure
                    : abortFailure != null ? abortFailure
                    : new SQLException("JDBC connection remained open after abort and close");
            if (abortFailure != null && abortFailure != unresolved) {
                unresolved.addSuppressed(abortFailure);
            }
            if (statusFailure != null && statusFailure != unresolved) {
                unresolved.addSuppressed(statusFailure);
            }
            if (closeFailure != null && closeFailure != unresolved) {
                unresolved.addSuppressed(closeFailure);
            }
        }
        return new ConnectionAbortResult(
                abortReturned, closedByAbort, closeInvoked, closed, unresolved);
    }

    private void closeDataSourceQuietly() {
        HikariDataSource ds = dataSource;
        dataSource = null;
        Exception failure = null;
        try {
            beforeDataSourceClose();
        } catch (Exception e) {
            failure = e;
        }
        if (ds != null) {
            try {
                ds.close();
            } catch (Exception e) {
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
            }
        }
        try {
            closeBackendResources();
        } catch (Exception e) {
            if (failure == null) failure = e;
            else failure.addSuppressed(e);
        }
        if (failure != null) {
            recordCleanupFailure(EventTrailFailure.from(failure, EventTrailFailure.Phase.CLEANUP,
                    EventTrailFailure.Backend.fromLabel(getBackendName())));
            for (Throwable secondary : failure.getSuppressed()) {
                recordCleanupFailure(EventTrailFailure.from(secondary, EventTrailFailure.Phase.CLEANUP,
                        EventTrailFailure.Backend.fromLabel(getBackendName())));
            }
            LOGGER.warn("Error closing EventTrail datasource resources ({}).",
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    @Override
    public final boolean isReady() {
        HikariDataSource ds = dataSource;
        return refreshBackendRestriction() == null && ready && ds != null && !ds.isClosed();
    }

    @Override
    public final EventTrailFailure initializationFailure() { return initializationFailure; }

    @Override
    public final EventTrailFailure terminalBackendAccessFailure() { return refreshBackendRestriction(); }

    @Override
    public final List<EventTrailFailure> cleanupFailures() { return cleanupFailureFacts.get(); }

    protected final void recordCleanupFailure(EventTrailFailure failure) {
        cleanupFailureFacts.updateAndGet(previous -> {
            if (previous.contains(failure) || previous.size() >= 8) return previous;
            List<EventTrailFailure> next = new ArrayList<>(previous);
            next.add(failure);
            return List.copyOf(next);
        });
    }

    @Override
    public final WriteAdmissionSnapshot writeAdmissionSnapshot() {
        refreshBackendRestriction();
        synchronized (writeLifecycleLock) {
            WriteAdmissionSnapshot.State state;
            if (closeStarted) state = WriteAdmissionSnapshot.State.STOPPING;
            else if (initializationFailure != null || backendRestriction != null || writerTerminated) state = WriteAdmissionSnapshot.State.DISABLED;
            else if (acceptingWrites) state = retryingWrites.get() || !hasBufferCapacityHintLocked()
                    ? WriteAdmissionSnapshot.State.BUFFERING : WriteAdmissionSnapshot.State.ACCEPTING;
            else state = initializationStarted ? WriteAdmissionSnapshot.State.STARTING
                    : WriteAdmissionSnapshot.State.STOPPED;
            EventTrailFailure failure = initializationFailure != null ? initializationFailure
                    : backendRestriction != null ? backendRestriction : writerFailure;
            HikariDataSource source = dataSource;
            WriteAdmissionSnapshot.History history = ready && backendRestriction == null && !closeStarted
                    && source != null && !source.isClosed()
                    ? WriteAdmissionSnapshot.History.READABLE : WriteAdmissionSnapshot.History.UNAVAILABLE;
            if (latestWriterObservation.state() != state
                    || latestWriterObservation.history() != history
                    || !java.util.Objects.equals(latestWriterObservation.failure(), failure)) {
                writerStateVersion = Math.max(writerStateVersion, latestWriterObservation.version() + 1L);
                latestWriterObservation = new WriteAdmissionSnapshot(writerStateVersion, state, failure, history);
            }
            return latestWriterObservation;
        }
    }

    @Override
    public final WriteObservation observeWriteAdmission(Consumer<WriteAdmissionSnapshot> observer) {
        java.util.Objects.requireNonNull(observer, "observer");
        writerObservers.add(observer);
        try { observer.accept(writeAdmissionSnapshot()); }
        catch (Throwable failure) { writerObservers.remove(observer); throw failure; }
        return () -> writerObservers.remove(observer);
    }

    /** All callers are outside writer/native/cancellation locks. */
    private void publishWriteObservation() {
        WriteAdmissionSnapshot snapshot = writeAdmissionSnapshot();
        long previous;
        do {
            previous = lastPublishedWriterVersion.get();
            if (snapshot.version() <= previous) return;
        } while (!lastPublishedWriterVersion.compareAndSet(previous, snapshot.version()));
        for (Consumer<WriteAdmissionSnapshot> observer : writerObservers) {
            try { observer.accept(snapshot); }
            catch (Throwable failure) {
                if (observerFailureReported.compareAndSet(false, true)) {
                    LOGGER.warn("EventTrail writer observation delivery failed ({}); cached writer admission remains authoritative.",
                            EventTrailDiagnostics.safeFailureSummary(failure));
                }
            }
        }
    }

    @Override
    public final String getServerId() {
        return serverId;
    }

    public final WriteBufferStats getWriteBufferStats() {
        synchronized (writeLifecycleLock) {
            Thread writer = writerThread;
            return new WriteBufferStats(
                    WRITE_BUFFER_CAPACITY,
                    maxPendingPayloadBytes(),
                    maxSingleEntryRetainedBytes(),
                    pendingWrites.get(),
                    pendingPayloadBytes.get(),
                    acceptedWrites.get(),
                    successfulWrites.get(),
                    rejectedFullWrites.get(),
                    rejectedPayloadWrites.get(),
                    rejectedOversizedWrites.get(),
                    rejectedClosedWrites.get(),
                    permanentFailedWrites.get(),
                    shutdownLostWrites.get(),
                    successfulWriteBatches.get(),
                    bufferFullErrorLogs.get(),
                    retryingWrites.get(),
                    writer != null && writer.isAlive(),
                    acceptingWrites && (hasBufferCapacityHintLocked() || spoolHintLocked()),
                    acceptingWrites,
                    inDoubtWrites.get(),
                    parkedRows.get());
        }
    }

    final ReadExecutorStats getReadExecutorStats() {
        return new ReadExecutorStats(
                readExecutor.getCorePoolSize(),
                readExecutor.getMaximumPoolSize(),
                readExecutor.getQueue().size() + readExecutor.getQueue().remainingCapacity(),
                readExecutor.getQueue().size(),
                readExecutor.getActiveCount(),
                activeReadOperations.size(),
                readExecutor.isShutdown(),
                readExecutor.isTerminated(),
                readExecutor.getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy);
    }

    protected static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * Conservative retained-heap estimate for the queued object graph. Java may
     * use compact strings, but charging two bytes per character plus fixed
     * object/string overhead avoids relying on that implementation detail.
     */
    static long estimateRetainedPayloadBytes(AuditRecord record) {
        return SchemaV1RowCodec.retainedBytes(SchemaV1RowCodec.encode(record));
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    record ReadExecutorStats(
            int coreWorkers,
            int maximumWorkers,
            int queueCapacity,
            int queued,
            int activeWorkers,
            int trackedOperations,
            boolean shutdown,
            boolean terminated,
            boolean abortPolicy) {}

    static final class ReadOperation {
        // 6 b admission switch: QUEUED -> STARTED (worker) or QUEUED -> EXPIRED (waiting caller), decided by one CAS.
        private static final int QUEUED = 0;
        private static final int STARTED = 1;
        private static final int EXPIRED = 2;
        private final AtomicInteger admission = new AtomicInteger(QUEUED);
        private volatile Runnable queuedTask;
        private final AtomicBoolean canceled = new AtomicBoolean();
        private final AtomicBoolean workerStarted = new AtomicBoolean();
        private final AtomicBoolean workerFinished = new AtomicBoolean();
        private final AtomicReference<Future<?>> future = new AtomicReference<>();
        private final AtomicReference<JdbcStatementCancellation> activeStatement = new AtomicReference<>();
        private final JdbcShutdownDiagnostics.Operation diagnostics = JdbcShutdownDiagnostics.operation(this, "READ");

        JdbcShutdownDiagnostics.Execution diagnosticExecution(Statement statement) {
            if (diagnostics == null) return null;
            JdbcStatementCancellation lease = activeStatement.get();
            return lease != null && lease.owns(statement) ? lease.diagnosticExecution() : null;
        }

        void attach(Future<?> submittedFuture) {
            future.set(submittedFuture);
            if (canceled.get()) submittedFuture.cancel(true);
        }

        void register(Statement statement) throws SQLException {
            JdbcStatementCancellation lease = new JdbcStatementCancellation(statement);
            if (diagnostics != null) lease.observeExecution(
                    JdbcShutdownDiagnostics.register(diagnostics, lease, statement, null));
            if (canceled.get()) {
                try {
                    cancelStatement(lease);
                } finally {
                    lease.retire();
                }
                throw new SQLException("EventTrail database read was canceled", "57014");
            }
            if (!activeStatement.compareAndSet(null, lease)) {
                throw new SQLException("EventTrail read operation already has an active JDBC statement");
            }
            if (canceled.get()) {
                try {
                    cancelStatement(lease);
                } finally {
                    lease.retire();
                    activeStatement.compareAndSet(lease, null);
                }
                throw new SQLException("EventTrail database read was canceled", "57014");
            }
        }

        void clear(Statement statement) {
            JdbcStatementCancellation lease = activeStatement.get();
            if (lease != null && lease.owns(statement)) {
                lease.retire();
                activeStatement.compareAndSet(lease, null);
            }
        }

        void cancel() {
            canceled.set(true);
            Future<?> submittedFuture = future.get();
            if (submittedFuture != null) submittedFuture.cancel(true);
            JdbcStatementCancellation lease = activeStatement.get();
            if (lease != null) cancelStatement(lease);
        }

        boolean isCanceled() {
            return canceled.get();
        }

        void markWorkerStarted() {
            workerStarted.set(true);
        }

        void markWorkerFinished() {
            workerFinished.set(true);
        }

        boolean workerStarted() {
            return workerStarted.get();
        }

        boolean workerFinished() {
            return workerFinished.get();
        }

        /** The worker wins the switch and may run the read. */
        boolean tryStart() {
            return admission.compareAndSet(QUEUED, STARTED);
        }

        /** The waiting caller wins the switch: the read is given up and must never start. */
        boolean tryExpire() {
            return admission.compareAndSet(QUEUED, EXPIRED);
        }

        void attachQueuedTask(Runnable task) {
            queuedTask = task;
        }

        Runnable queuedTask() {
            return queuedTask;
        }

    }

    /**
     * 6 b: a read gave up after waiting {@link #READ_QUEUE_WAIT_LIMIT_MILLIS} for a free read worker. It is a
     * RejectedExecutionException, so it is classed STORAGE_UNAVAILABLE like a full queue and the game shows the
     * busy text. It never carries a cause: EventTrailQueryException.classify checks the whole cause chain for a
     * timeout first, and a TimeoutException there would turn it into TIMEOUT ("try a narrower search").
     */
    static final class ReadQueueWaitExpiredException extends RejectedExecutionException {
        private final long waitLimitMillis;

        ReadQueueWaitExpiredException(long waitLimitMillis) {
            super("EventTrail database read waited more than " + waitText(waitLimitMillis)
                    + " for a free read worker and was given up before it started");
            this.waitLimitMillis = waitLimitMillis;
        }

        long waitLimitMillis() {
            return waitLimitMillis;
        }
    }

    /** Single-writer statement ownership; cancellation stays set through late publication during stop. */
    static final class WriteOperation {
        private final AtomicBoolean canceled = new AtomicBoolean();
        private final AtomicReference<JdbcStatementCancellation> activeStatement = new AtomicReference<>();
        private final JdbcShutdownDiagnostics.Operation diagnostics = JdbcShutdownDiagnostics.operation(this, "WRITE");

        void register(Statement statement) throws SQLException {
            register(statement, null);
        }

        void register(Statement statement, Connection connection) throws SQLException {
            JdbcStatementCancellation lease = new JdbcStatementCancellation(statement);
            if (diagnostics != null) lease.observeExecution(
                    JdbcShutdownDiagnostics.register(diagnostics, lease, statement, connection));
            if (canceled.get()) {
                try {
                    cancelStatement(lease);
                } finally {
                    lease.retire();
                }
                throw new SQLException("EventTrail database write was canceled during shutdown", "57014");
            }
            if (!activeStatement.compareAndSet(null, lease)) {
                throw new SQLException("EventTrail writer already has an active JDBC statement");
            }
            if (canceled.get()) {
                try {
                    cancelStatement(lease);
                } finally {
                    lease.retire();
                    activeStatement.compareAndSet(lease, null);
                }
                throw new SQLException("EventTrail database write was canceled during shutdown", "57014");
            }
        }

        JdbcShutdownDiagnostics.Execution diagnosticExecution(Statement statement) {
            if (diagnostics == null) return null;
            JdbcStatementCancellation lease = activeStatement.get();
            return lease != null && lease.owns(statement) ? lease.diagnosticExecution() : null;
        }

        void clear(Statement statement) {
            JdbcStatementCancellation lease = activeStatement.get();
            if (lease != null && lease.owns(statement)) {
                lease.retire();
                activeStatement.compareAndSet(lease, null);
            }
        }

        void cancel() {
            canceled.set(true);
            JdbcStatementCancellation lease = activeStatement.get();
            if (lease != null) cancelStatement(lease);
        }
    }

    private static void cancelStatement(JdbcStatementCancellation lease) {
        JdbcStatementCancellation.Result result = lease.cancelAndClose();
        if (result.claimed() && !result.closed()) {
            LOGGER.warn("EventTrail JDBC statement cancellation could not confirm statement closure ({})",
                    EventTrailDiagnostics.safeFailureSummary(result.failure()));
        } else if (result.failure() != null) {
            LOGGER.debug("EventTrail JDBC statement closed after cancellation reported a driver failure ({})",
                    EventTrailDiagnostics.safeFailureSummary(result.failure()));
        }
    }

    public record WriteBufferStats(
            int capacity,
            long payloadCapacityBytes,
            long maxSingleEntryBytes,
            int pending,
            long pendingPayloadBytes,
            long accepted,
            long written,
            long rejectedFull,
            long rejectedPayload,
            long rejectedOversized,
            long rejectedClosed,
            long permanentFailed,
            long shutdownLost,
            long successfulBatches,
            long bufferFullErrorLogs,
            boolean retrying,
            boolean writerAlive,
            boolean capacityHintAvailable,
            boolean acceptingWrites,
            // R8 (C1, C4): rows resolved in doubt since startup, also counted inside permanentFailed (they may
            // already be stored, so they are never counted lost), and the rows set aside right now (a gauge).
            long inDoubtWrites,
            int parkedWrites) {
        /** C4: the landed 19-component form; no in-doubt and no parked rows. */
        public WriteBufferStats(
                int capacity,
                long payloadCapacityBytes,
                long maxSingleEntryBytes,
                int pending,
                long pendingPayloadBytes,
                long accepted,
                long written,
                long rejectedFull,
                long rejectedPayload,
                long rejectedOversized,
                long rejectedClosed,
                long permanentFailed,
                long shutdownLost,
                long successfulBatches,
                long bufferFullErrorLogs,
                boolean retrying,
                boolean writerAlive,
                boolean capacityHintAvailable,
                boolean acceptingWrites) {
            this(capacity, payloadCapacityBytes, maxSingleEntryBytes, pending, pendingPayloadBytes, accepted, written,
                    rejectedFull, rejectedPayload, rejectedOversized, rejectedClosed, permanentFailed, shutdownLost,
                    successfulBatches, bufferFullErrorLogs, retrying, writerAlive, capacityHintAvailable,
                    acceptingWrites, 0L, 0);
        }

        /** C1: in-doubt rows stay inside permanentFailed but are never counted lost. */
        public long lostOrRejected() {
            return rejectedFull + rejectedPayload + rejectedOversized
                    + permanentFailed - inDoubtWrites + shutdownLost;
        }

        /** R8: rows discarded without commit confirmation that are not in doubt (permanentFailed minus in doubt). */
        public long discardedNotInDoubt() {
            return permanentFailed - inDoubtWrites;
        }

        public boolean saturated() {
            return acceptingWrites && !capacityHintAvailable;
        }

        public boolean impaired() {
            return !acceptingWrites || !writerAlive || retrying || saturated();
        }
    }

    /**
     * One admitted action: 1 to MAX_ROWS_PER_ACTION encoded rows in capture order, and their summed retained
     * bytes. One queue element; the writer never splits it across transactions (writer-01 2.5).
     */
    record PendingGroup(List<SchemaV1Row> rows, long retainedBytes, boolean admittedPast) {
        PendingGroup(List<SchemaV1Row> rows, long retainedBytes) {
            this(rows, retainedBytes, false);
        }

        PendingGroup {
            rows = List.copyOf(rows);
            if (rows.isEmpty() || rows.size() > MAX_ROWS_PER_ACTION) {
                throw new IllegalArgumentException("An EventTrail write group holds 1 to "
                        + MAX_ROWS_PER_ACTION + " rows, not " + rows.size());
            }
        }

        int size() {
            return rows.size();
        }
    }

    /** SAVED_AT_STOP: S2 (writer-spool design-02 6.8), moved into the spool's staging at the shutdown deadline. */
    private enum WriteResolution {
        WRITTEN, PERMANENT_FAILED, SHUTDOWN_LOST, SAVED_AT_STOP,
        /** R8 5e (C1): no proof either way; counted in permanentFailed and in inDoubt, never as lost. */
        IN_DOUBT
    }

    /** A spool unit's compare-and-set m -> n on its position row (design-01 7.2). */
    private record SpoolAdvance(String component, long from, long to) {}

    /** The advance updated no row: someone else moved the position, or an own late commit landed (M-3). */
    private static final class SpoolZeroRowAdvance extends SQLException {
        private SpoolZeroRowAdvance() { super("EventTrail spool position advance updated no row", "ETSP6"); }
    }

    /** The database refused the M-2 session limit (a proxy, a managed service): the spool runs without it. */
    private static final class SpoolSessionLimitRefused extends SQLException {
        private SpoolSessionLimitRefused(SQLException cause) {
            super("EventTrail spool session limit refused", "ETSP7", cause);
        }
    }

    /**
     * R-10 (r9): the connection failed while the M-2 session limit was being set (an outage, not a refusal): the
     * connection is evicted and the unit is retried with the limit, as N-2 does for the lock bound.
     */
    private static final class SpoolSessionLimitConnectionFailed extends SQLException {
        private SpoolSessionLimitConnectionFailed(SQLException cause) {
            super("EventTrail spool session limit: connection failed", cause.getSQLState(), cause);
        }
    }

    /**
     * MAJOR-4 (r2): the database refused the advance's 2 s lock bound: the spool runs without it, and a query
     * timeout on the advance is then the lock wait (replay paused).
     */
    private static final class SpoolAdvanceLockBoundRefused extends SQLException {
        private SpoolAdvanceLockBoundRefused(SQLException cause) {
            super("EventTrail spool advance lock bound refused", "ETSP7", cause);
        }
    }

    /**
     * N-2 (r3): the connection failed while the advance's lock bound was being set (an outage, not a refusal): the
     * connection is evicted and the unit is retried with the bound.
     */
    private static final class SpoolAdvanceLockBoundConnectionFailed extends SQLException {
        private SpoolAdvanceLockBoundConnectionFailed(SQLException cause) {
            super("EventTrail spool advance lock bound: connection failed", cause.getSQLState(), cause);
        }
    }

    /**
     * N-2 (r3): true when a failure while a spool session setting was being applied came from the connection, not
     * from the database refusing the setting: a connection outage state (SQLState class 08, or PostgreSQL's
     * 57P01-57P03) or a socket failure anywhere in the chain, an {@link SQLRecoverableException} or
     * {@link SQLTransientConnectionException} anywhere in the chain, or a connection that no longer reports itself
     * valid within {@value #SPOOL_BOUND_VALID_CHECK_SECONDS} s (or whose check fails).
     */
    static boolean isSpoolBoundConnectionFailure(Connection connection, SQLException failure) {
        if (EventTrailDiagnostics.isConnectionOutage(failure)) return true;
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (current instanceof SQLRecoverableException || current instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        if (connection == null) return true;
        try {
            return !connection.isValid(SPOOL_BOUND_VALID_CHECK_SECONDS);
        } catch (SQLException | RuntimeException checkFailure) {
            return true;
        }
    }

    record ConnectionAbortResult(
            boolean abortReturned,
            boolean closedByAbort,
            boolean closeInvoked,
            boolean closed,
            Throwable failure) {}

    private enum WritePressureReason {
        COUNT_CAPACITY("entry-count capacity saturated"),
        PAYLOAD_CAPACITY("retained-payload capacity saturated"),
        OVERSIZED_ENTRY("single entry exceeded the retained-size limit"),
        OVERSIZED_ACTION("one action exceeded the " + MAX_ROWS_PER_ACTION + "-row limit"),
        OVERSIZED_ACTION_PAYLOAD("one action exceeded the whole retained-payload limit");

        private final String description;

        WritePressureReason(String description) {
            this.description = description;
        }

        private String description() {
            return description;
        }
    }

    private static final class BatchWriteFailure extends Exception {
        private final boolean retrySafe;
        /** fix-03 A: the rollback failure that shows the connection was lost; null otherwise. */
        private final SQLException connectionLostBy;
        /** af-1 F7: the commit had been sent, so its outcome is unknown (the drop line's reason). */
        private final boolean commitSent;

        /** writer-spool m-4 (design-02 6.7): the failure came from the position statement, not from a row. */
        private final boolean inAdvance;
        private final boolean packetLimitTransport;
        private final boolean closedHikariLease;
        /**
         * R8: set only for a writer unit on a storage with session identity whose attempt failed with an uncertain
         * outcome (failed switch, failed rollback, or a commit whose outcome is unknown); null otherwise.
         */
        private UncertainAttempt uncertain;

        private BatchWriteFailure(SQLException cause, boolean retrySafe, SQLException connectionLostBy,
                                  boolean commitSent, boolean inAdvance, boolean packetLimitTransport,
                                  boolean closedHikariLease) {
            super(cause);
            this.retrySafe = retrySafe;
            this.connectionLostBy = connectionLostBy;
            this.commitSent = commitSent;
            this.inAdvance = inAdvance;
            this.packetLimitTransport = packetLimitTransport;
            this.closedHikariLease = closedHikariLease;
        }

        private boolean closedHikariLease() {
            return closedHikariLease;
        }

        private boolean packetLimitTransport() {
            return packetLimitTransport;
        }

        private boolean inAdvance() {
            return inAdvance;
        }

        private boolean retrySafe() {
            return retrySafe;
        }

        private boolean commitSent() {
            return commitSent;
        }

        /**
         * Non-null only for an attempt with no commit sent whose rollback failed with a connection outage: retry-safe
         * on storages without session identity; on those with it (R8 5b step 5) whatever the retry-safety.
         */
        private SQLException connectionLostBy() {
            return connectionLostBy;
        }

        private UncertainAttempt uncertain() {
            return uncertain;
        }

        @Override
        public synchronized SQLException getCause() {
            return (SQLException)super.getCause();
        }
    }

    /**
     * {@code textCheck}: T31-R4 text filters decided in Java after SQL; {@code nameCheck}: the {@code name:}
     * filter, always decided in Java after its SQL prefilter. Both null when SQL decides every row.
     * {@code keyedFamilies}: the thing filters decided on the stored keys (null when none), so the lookup can resolve
     * them on the names dictionary and build the WHERE again with their ids.
     */
    record WhereParts(String sql, List<Object> params, SearchFold.TextCheck textCheck, LoggedNameFilter nameCheck,
                      ThingFilters thingCheck, KeyedThings keyed, List<KeyedFamily> keyedFamilies) {
        WhereParts(String sql, List<Object> params, SearchFold.TextCheck textCheck) {
            this(sql, params, textCheck, null, null, null, null);
        }

        WhereParts(String sql, List<Object> params, SearchFold.TextCheck textCheck, LoggedNameFilter nameCheck) {
            this(sql, params, textCheck, nameCheck, null, null, null);
        }

        WhereParts(String sql, List<Object> params, SearchFold.TextCheck textCheck, LoggedNameFilter nameCheck,
                   ThingFilters thingCheck) {
            this(sql, params, textCheck, nameCheck, thingCheck, null, null);
        }

        /** True when SQL alone cannot decide the rows and {@link #executeJavaCheckedQuery} must check each one. */
        boolean javaChecked() {
            return textCheck != null || nameCheck != null || thingCheck != null;
        }
    }
    record HighWaterParts(String sql, List<Object> params) {}
    record DeleteParts(String sql, List<Object> params) {}
}
