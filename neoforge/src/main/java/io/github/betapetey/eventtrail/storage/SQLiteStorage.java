package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ProductionAuditPayloadCodec;
import io.github.betapetey.eventtrail.commands.EventTrailQueryDispatcher;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.EventTrailFailure;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConnection;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/** Default zero-configuration local file backend. */
public class SQLiteStorage extends AbstractJdbcStorage {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final LinkOption[] NO_FOLLOW = {LinkOption.NOFOLLOW_LINKS};
    private static final int SCHEMA_LOCK_RETRY_ATTEMPTS = 20;
    private static final long SCHEMA_LOCK_RETRY_DELAY_MILLIS = 50L;
    /**
     * Every object that EventTrail's file may hold, for the check at the start and for shrinking. The texts to it are
     * the ones that make the tables ({@link #ownDefinitions}).
     */
    private static final java.util.Set<String> RECLAMATION_OBJECTS = java.util.Set.of(
            "table:logs:logs", "table:eventtrail_schema_version:eventtrail_schema_version",
            "table:sqlite_sequence:sqlite_sequence", "table:sqlite_stat1:sqlite_stat1", "table:sqlite_stat4:sqlite_stat4",
            "index:sqlite_autoindex_eventtrail_schema_version_1:eventtrail_schema_version",
            "index:idx_pos:logs", "index:idx_player_time:logs", "index:idx_time:logs", "index:idx_world_time:logs",
            "index:idx_action_time:logs",
            // Schema version 2: the names dictionary and its unique key, the per-row key table (WITHOUT ROWID) and
            // its lookup index.
            "table:thing_names:thing_names", "index:sqlite_autoindex_thing_names_1:thing_names",
            "table:thing_keys:thing_keys", "index:sqlite_autoindex_thing_keys_1:thing_keys",
            "index:idx_thing_keys_name_time:thing_keys",
            // DB size A: the four lists and their unique keys.
            "table:actions:actions", "index:sqlite_autoindex_actions_1:actions",
            "table:players:players", "index:sqlite_autoindex_players_1:players",
            "table:worlds:worlds", "index:sqlite_autoindex_worlds_1:worlds",
            "table:blocks:blocks", "index:sqlite_autoindex_blocks_1:blocks");
    /** DB size A: the log row's list ids; one player index serves both the UUID and the name lookups. */
    private static final List<IndexSpec> REQUIRED_INDEXES = List.of(
            indexSpec("idx_pos", "world_ref", "pos_x", "pos_y", "pos_z"),
            indexSpec("idx_player_time", "player_ref", "timestamp"),
            indexSpec("idx_time", "timestamp"),
            indexSpec("idx_world_time", "world_ref", "timestamp"),
            indexSpec("idx_action_time", "action_ref", "timestamp"));
    private static final String LIST_TABLE_SQL = "SELECT sql FROM main.sqlite_master WHERE type = 'table' AND name = ?";
    private final Path dbFile;
    private final boolean coordinateMutations;
    private final boolean initializeNewFileReclamation;
    private final SQLiteReclamationOperations reclamationOperations = new SQLiteReclamationOperations(this);
    private volatile SQLiteReclamationController reclamationController;
    private volatile boolean reclamationInitializationFailed;
    private volatile EventTrailConfig.SQLiteSynchronousMode synchronousMode;
    /** What the file held at this start, read once by the first connection. */
    private volatile List<SQLiteContentCheck.Row> contentAtStart;
    private volatile SQLiteFileOwnership fileOwnership;
    private volatile SQLiteMutationCoordinator mutations;
    private volatile StorageMaintenanceSnapshot maintenanceObservation =
            StorageMaintenanceSnapshot.unavailable(StorageMaintenanceSnapshot.Backend.SQLITE, 0L);

    public SQLiteStorage(Path eventTrailDirectory) {
        this(eventTrailDirectory, true);
    }

    /** Test-only fixed-core comparison arm; not a configuration or runtime option. */
    SQLiteStorage(Path eventTrailDirectory, boolean coordinateMutations) {
        this(eventTrailDirectory, coordinateMutations, true);
    }

    /** Explicit layout fixtures only; production always prepares positively new qualified files. */
    SQLiteStorage(Path eventTrailDirectory, boolean coordinateMutations, boolean initializeNewFileReclamation) {
        super(ProductionAuditPayloadCodec.instance());
        if (eventTrailDirectory == null) {
            throw new IllegalArgumentException("EventTrail storage directory is required");
        }
        this.dbFile = eventTrailDirectory.toAbsolutePath().normalize().resolve("eventtrail.db");
        this.coordinateMutations = coordinateMutations;
        this.initializeNewFileReclamation = initializeNewFileReclamation;
    }

    public Path getDbFile() {
        return ownedJdbcPath();
    }

    private Path ownedJdbcPath() {
        SQLiteFileOwnership owner = fileOwnership;
        return owner == null ? dbFile : owner.databasePath();
    }

    boolean mutationCoordinationEnabled() { return coordinateMutations; }

    SQLiteFileOwnership fileOwnership() { return fileOwnership; }
    SQLiteReclamationOperations reclamationOperations() { return reclamationOperations; }

    void verifyReclamationOwnership() throws SQLException {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator == null || !coordinateMutations) throw new SQLException("Coordinated SQLite ownership unavailable");
        coordinator.verifyOwnership();
    }

    <T> T ownedReclamationWork(MaintenanceOwnershipWork<T> work) throws SQLException {
        return withMaintenanceOwnership(work);
    }

    @Override public StorageMaintenanceSnapshot maintenanceSnapshot() {
        SQLiteReclamationController controller = reclamationController;
        return controller == null ? maintenanceObservation : controller.snapshot();
    }

    @Override public void afterRetentionMaintenance(long cutoff, RetentionResult result,
                                                   java.util.function.BooleanSupplier idleAdmission) {
        SQLiteReclamationController controller = reclamationController;
        if (controller == null) { refreshMaintenanceSnapshot(idleAdmission); return; }
        long started = System.nanoTime();
        try {
            ownedReclamationWork(() -> { controller.afterRetention(cutoff, result, idleAdmission); return null; });
        } catch (SQLException | RuntimeException unavailable) {
            LOGGER.warn("EventTrail SQLite optional reclamation could not be admitted/settled ({})",
                    EventTrailDiagnostics.safeFailureSummary(unavailable));
        } finally {
            controller.recordSettledSliceNanos(Math.max(0, System.nanoTime() - started));
        }
    }

    /** Idle-admitted background inspection only; operation admission remains separate. */
    @Override public void refreshMaintenanceSnapshot(java.util.function.BooleanSupplier idleAdmission) {
        java.util.Objects.requireNonNull(idleAdmission, "idleAdmission");
        if (!maintenanceObservationAdmitted(idleAdmission)) return;
        try {
            SQLiteReclamationController controller = reclamationController;
            if (controller != null) {
                controller.updateObservation(reclamationOperations.observe(idleAdmission));
                return;
            }
            StorageMaintenanceSnapshot inspected = withCoordinatedMaintenance(
                    System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100),
                    (connection, statement) -> maintenanceObservationAdmitted(idleAdmission)
                            ? inspectMaintenance(connection, statement) : null);
            // A join, queued investigation or writer while waiting is a skip, not a failed observation.
            if (inspected != null) {
                maintenanceObservation = inspected;
                if (reclamationInitializationFailed) publishReclamationInitializationFailure();
            }
        } catch (SQLException | RuntimeException unavailable) {
            if (!maintenanceObservationAdmitted(idleAdmission)) return;
            maintenanceObservation = StorageMaintenanceSnapshot.unavailable(
                    StorageMaintenanceSnapshot.Backend.SQLITE, System.currentTimeMillis());
            if (reclamationInitializationFailed) publishReclamationInitializationFailure();
        }
    }

    private boolean maintenanceObservationAdmitted(java.util.function.BooleanSupplier idleAdmission) {
        if (!idleAdmission.getAsBoolean() || !isReady() || Thread.currentThread().isInterrupted()) return false;
        var writes = getWriteBufferStats();
        var reads = getReadExecutorStats();
        return writes.acceptingWrites() && writes.pending() == 0 && writes.pendingPayloadBytes() == 0
                && !writes.retrying() && reads.queued() == 0 && reads.activeWorkers() == 0
                && reads.trackedOperations() == 0 && !EventTrailQueryDispatcher.hasOutstandingWork()
                && spoolWaitingActions() == 0;
    }

    private StorageMaintenanceSnapshot inspectMaintenance(Connection connection, Statement statement) throws SQLException {
        boolean ownTransaction = connection.getAutoCommit();
        Throwable primary = null;
        try {
            if (ownTransaction) connection.setAutoCommit(false);
            // Bounded schema metadata establishes the read snapshot; no audit-row/full scan.
            boolean recognizedObjects = recognizedReclamationObjects(statement);
            long mode = maintenancePragma(statement, "auto_vacuum");
            long pageSize = maintenancePragma(statement, "page_size");
            long pages = maintenancePragma(statement, "page_count");
            long free = maintenancePragma(statement, "freelist_count");
            StorageMaintenanceSnapshot.SQLiteMode knownMode = switch (mode <= 2 ? (int) mode : -1) {
                case 0 -> StorageMaintenanceSnapshot.SQLiteMode.NONE;
                case 1 -> StorageMaintenanceSnapshot.SQLiteMode.FULL;
                case 2 -> StorageMaintenanceSnapshot.SQLiteMode.INCREMENTAL;
                default -> StorageMaintenanceSnapshot.SQLiteMode.UNKNOWN;
            };
            var snapshot = StorageMaintenanceSnapshot.sqlite(knownMode, System.currentTimeMillis(), pageSize, pages, free,
                    observedLength(ownedJdbcPath()), observedLength(Path.of(ownedJdbcPath() + "-wal")),
                    observedLength(Path.of(ownedJdbcPath() + "-shm")));
            return recognizedObjects ? snapshot : new StorageMaintenanceSnapshot(snapshot.backend(), snapshot.scope(),
                    snapshot.sqliteMode(), StorageMaintenanceSnapshot.Capability.UNRECOGNIZED_OBJECTS,
                    snapshot.reclamationState(), snapshot.observedAtMillis(), snapshot.observation(), snapshot.allocation(), null);
        } catch (SQLException | RuntimeException | Error failure) { primary = failure; throw failure;
        } finally {
            if (ownTransaction) {
                Throwable cleanupFailure = null;
                try { connection.rollback(); } catch (SQLException | RuntimeException | Error failure) { cleanupFailure = failure; }
                if (cleanupFailure == null) {
                    try { connection.setAutoCommit(true); } catch (SQLException | RuntimeException | Error failure) { cleanupFailure = failure; }
                }
                if (cleanupFailure != null) {
                    try { discardFailedConnection(dataSource, connection); }
                    catch (RuntimeException cleanup) { cleanupFailure.addSuppressed(cleanup); }
                    if (primary != null) { if (cleanupFailure != primary) primary.addSuppressed(cleanupFailure); }
                    else if (cleanupFailure instanceof SQLException sql) throw sql;
                    else if (cleanupFailure instanceof RuntimeException runtime) throw runtime;
                    else throw (Error) cleanupFailure;
                }
            }
        }
    }

    private static long maintenancePragma(Statement statement, String fixedName) throws SQLException {
        try (ResultSet rows = statement.executeQuery("PRAGMA main." + fixedName)) {
            if (!rows.next()) throw new SQLException("SQLite maintenance observation unavailable");
            long value = rows.getLong(1);
            if (rows.wasNull() || value < 0L || rows.next()) throw new SQLException("Invalid SQLite maintenance observation");
            return value;
        }
    }

    private static Long observedLength(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, NO_FOLLOW);
            return attributes.isRegularFile() && !attributes.isSymbolicLink() ? attributes.size() : null;
        } catch (java.nio.file.NoSuchFileException absent) { return 0L; }
        catch (IOException | SecurityException unavailable) { return null; }
    }

    /** Metadata-only eligibility; it does not widen ordinary schema acceptance or remove foreign objects. */
    static boolean recognizedReclamationObjects(Statement statement) throws SQLException {
        int count = 0; boolean recognized = true;
        try (ResultSet rows = statement.executeQuery("SELECT type,name,tbl_name FROM main.sqlite_master LIMIT 33")) {
            while (rows.next()) {
                count++;
                recognized &= RECLAMATION_OBJECTS.contains(rows.getString(1) + ":" + rows.getString(2) + ":" + rows.getString(3));
            }
        }
        return recognized && count > 0 && count <= RECLAMATION_OBJECTS.size();
    }

    @Override
    protected EventTrailFailure backendAccessFailure() {
        SQLiteMutationCoordinator coordinator = mutations;
        return coordinator == null ? null : coordinator.accessFailureSnapshot();
    }

    SQLiteMutationCoordinator.Snapshot mutationSnapshot() {
        SQLiteMutationCoordinator coordinator = mutations;
        return coordinator == null ? null : coordinator.snapshot();
    }

    @Override
    protected void beforePoolCreation() throws Exception {
        if (!readDeadlinesSupported()) {
            LOGGER.info("EventTrail: the loaded SQLite driver does not keep a progress handler per connection, so"
                    + " SQLite searches cannot be stopped at their time limit on this driver; a long search runs"
                    + " to its end");
        }
        synchronousMode = EventTrailConfig.sqliteSynchronousMode();
        SQLiteFileOwnership owner = SQLiteFileOwnership.acquire(dbFile);
        fileOwnership = owner;
        mutations = new SQLiteMutationCoordinator(owner, coordinateMutations, this::storageOperationsQuiescent);
        String named = SQLiteContentCheck.unexpectedJournal(dbFile);
        if (named != null) {
            throw SQLiteContentCheck.refusal(EventTrailFailure.Code.SQLITE_UNEXPECTED_JOURNAL,
                    dbFile.getFileName() + "-journal", named, EventTrailFailure.Phase.STORAGE_INITIALIZATION);
        }
    }

    @Override protected void afterSchemaInitialization() {
        if (!coordinateMutations || !initializeNewFileReclamation) return;
        if (reclamationInitializationFailed) { publishReclamationInitializationFailure(); return; }
        try {
            SQLiteReclamationOperations.Observation baseline;
            try (MutationScope mutation = beginMutation(MutationKind.SCHEMA, Long.MAX_VALUE);
                 Connection connection = dataSource.getConnection()) {
                mutation.enterNative();
                configureConnection(connection);
                baseline = reclamationOperations.observeInitial(connection);
            }
            maintenanceObservation = baseline.snapshot();
            SQLiteFileOwnership owner = fileOwnership;
            SQLiteReclamationController controller = new SQLiteReclamationController(this,
                    new SQLiteReclamationStateFile(owner), owner.stableBinding());
            // State publication is outside the SQLite native interval, still owned by initialization.
            controller.initialize(baseline);
            reclamationController = controller;
        } catch (IOException | SQLException | RuntimeException unavailable) {
            reclamationInitializationFailed = true;
            publishReclamationInitializationFailure();
            LOGGER.warn("EventTrail SQLite automatic reclamation initialization unavailable; normal storage and retention remain enabled ({})",
                    EventTrailDiagnostics.safeFailureSummary(unavailable));
        }
    }

    private void publishReclamationInitializationFailure() {
        StorageMaintenanceSnapshot base = maintenanceObservation;
        maintenanceObservation = new StorageMaintenanceSnapshot(base.backend(), base.scope(), base.sqliteMode(),
                base.capability(), StorageMaintenanceSnapshot.State.FAILED, base.observedAtMillis(),
                base.observation(), base.allocation(), null,
                new StorageMaintenanceSnapshot.PolicyStatus(null, null, "UNAVAILABLE", null, null, null, null,
                        null, null, SQLiteReclamationOperations.MAX_PAGES, null, null, null, null,
                        "RECLAMATION_INITIALIZATION_UNAVAILABLE"));
    }

    @Override
    protected void configurePoolLifecycle(HikariConfig config) {
        if (config.getConnectionInitSql() != null || config.getConnectionTestQuery() != null
                || config.getDataSourceClassName() != null || config.getDataSourceJNDI() != null) {
            throw new IllegalArgumentException("SQLite ownership requires the EventTrail physical factory without " +
                    "Hikari initialization/test SQL, datasource class or JNDI overrides");
        }
        SQLiteMutationCoordinator coordinator = mutations;
        DataSource original = config.getDataSource();
        SQLiteMutationCoordinator.ConnectionFactory factory = original == null
                ? () -> DriverManager.getConnection("jdbc:sqlite:" + ownedJdbcPath())
                : original::getConnection;
        config.setDataSource(coordinator.dataSource(factory, this::configurePhysicalConnection));
    }

    @Override
    protected MutationScope beginMutation(MutationKind kind, long deadlineNanos) throws SQLException {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator == null) throw new SQLException("SQLite physical ownership is not initialized", "08003");
        return coordinator.begin(deadlineNanos);
    }

    @Override
    protected void beforeDataSourceClose() {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator != null) coordinator.seal();
    }

    @Override
    protected void closeBackendResources() {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator == null) return;
        coordinator.requestRelease();
        SQLiteMutationCoordinator.Snapshot snapshot = coordinator.snapshot();
        if (!snapshot.ownershipReleased()) {
            LOGGER.warn("EventTrail SQLite file ownership remains retained: mutation scopes={}, physical handles={}, " +
                            "creations={}, retirement helpers={}, poisoned={}. A successor cannot open this file until actual native quiescence is established.",
                    snapshot.mutationScopes(), snapshot.physicalConnections(), snapshot.creations(),
                    snapshot.retirementHelpers(), snapshot.poisoned());
        }
    }

    @Override
    protected void backendOperationFinished() {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator != null) coordinator.attemptRelease();
    }

    @Override
    protected int poolSize() {
        // A small pool is enough for a single SQLite file. WAL permits readers
        // alongside the single queued writer without creating excessive handles.
        return 3;
    }

    @Override
    protected HikariConfig createPoolConfig() {
        try {
            SQLiteFileOwnership owner = fileOwnership;
            requirePoolPath(ownedJdbcPath(), owner == null ? null : owner::verifyCurrent);
            Class.forName("org.sqlite.JDBC");
        } catch (Exception e) {
            throw new IllegalStateException("Unable to initialize SQLite JDBC", e);
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + ownedJdbcPath());
        config.setDriverClassName("org.sqlite.JDBC");
        return config;
    }

    @FunctionalInterface interface OwnedPathVerification { void verify() throws IOException; }

    static void requirePoolPath(Path database, OwnedPathVerification retained) throws IOException {
        // Standalone configuration inspection retains its original behavior.
        // Production has an owner: never recreate a lost directory authority.
        if (retained == null) requireSafeStoragePath(database);
        else retained.verify();
    }

    @Override
    protected void configureConnection(Connection connection) throws SQLException {
        SQLiteMutationCoordinator coordinator = mutations;
        if (coordinator != null) coordinator.verifyOwnership();
        // Existing idle borrowers must not wait for another connection's native
        // mutation. Older Xerial setQueryTimeout persistently changes the
        // timeout property and native handler; its getter may remain a stale
        // constructor snapshot. Restore the effective connection-local policy
        // while the logical borrow is still exclusively
        // owned here; this does not write/checkpoint the database or take either
        // mutation gate. Factory setup owns immutable synchronous/temp settings.
        restoreBusyTimeout(connection);
        verifyConnectionSettings(connection);
    }

    @Override
    protected void discardFailedConnection(HikariDataSource source, Connection connection) {
        // A partially configured handle is not a usable captured-policy handle.
        // Eviction stays Hikari-owned and its physical close remains tracked.
        if (mutations != null) source.evictConnection(connection);
    }

    /**
     * SQLite discards an uncertain write connection by eviction only, as the setup-failure discard above: no abort
     * and no physical close of its own (the physical close runs under the native gate on HikariCP's closer, or
     * inline on the writer thread, which already holds that re-entrant gate). A connection that is not a HikariCP
     * proxy, or a storage without physical ownership, is never counted as discarded: the batch fails closed and
     * nothing is added to the failure (writer-01 2.2 step 4).
     */
    @Override
    protected boolean discardUncertainWriteConnection(Connection connection, SQLException failure) {
        if (connection == null) return true;
        try {
            if (mutations == null || !takesPoolBranch(connection)) return false;
            evictFromPool(connection);
            return true;
        } catch (SQLException | RuntimeException evictFailure) {
            addSuppressedFailure(failure, evictFailure);
            return false;
        }
    }

    /**
     * R8 item 8: on the direct insert path SQLite discards an uncertain connection by eviction only, with no abort
     * (the physical close runs under the native gate, as above).
     */
    @Override
    protected boolean abortBeforeWriteOwnerEviction() {
        return false;
    }

    /**
     * SQLite's own database-wide refusals, compared only on SQLite: result code 13 SQLITE_FULL and 8
     * SQLITE_READONLY (writer-01 2.7). Replaces the MySQL/PostgreSQL list, so their vendor numbers are never
     * compared with SQLite result codes.
     */
    @Override
    protected boolean isDatabaseWideWriteRefusal(SQLException failure) {
        int code = failure.getErrorCode();
        return code == 13 || code == 8;
    }

    /**
     * SQLite's busy/locked text, compared only on SQLite (writer-01 review-01 MINOR-1). The SQLite driver's
     * messages are SQLite's own error text (plus a batch entry index for a batch) and carry no bound values, so
     * this text cannot come from row data. Result codes 5 SQLITE_BUSY and 6 SQLITE_LOCKED are already shared
     * checks. Replaces the MySQL vendor numbers, which are not SQLite result codes.
     */
    /** MINOR-11 (r2): SQLITE_BUSY (5) and SQLITE_LOCKED (6), with their extended result codes. */
    @Override
    protected boolean isSpoolBusyResultCode(int code) {
        return (code & 0xFF) == 5 || (code & 0xFF) == 6;
    }

    @Override
    protected boolean isLockContentionWriteFailure(SQLException failure) {
        String message = failure.getMessage();
        if (message == null) return false;
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("database is locked") || lower.contains("database is busy");
    }

    @Override
    protected void abortWriteConnection(Connection connection) {
        try {
            // The owned physical wrapper always dispatches off this caller,
            // even when JDBC is supplied a direct executor. Do not then run
            // Hikari's logical rollback/close concurrently with its borrower.
            connection.abort(Runnable::run);
        } catch (Throwable failure) {
            SQLiteMutationCoordinator coordinator = mutations;
            if (coordinator != null) coordinator.poison(failure);
            LOGGER.warn("EventTrail SQLite physical retirement could not be dispatched; file ownership remains retained ({})",
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    private void configurePhysicalConnection(Connection connection) throws SQLException {
        // Update the public driver property and native handler. Historical
        // getters may still expose a cached constructor value; native PRAGMA
        // verification, not that getter, establishes the effective setting.
        restoreBusyTimeout(connection);
        try (Statement st = connection.createStatement()) {
            SQLiteContentCheck.restrictSchema(st);
            // requireOwnContent judges the answer, so the pool doesn't try again.
            if (contentAtStart == null) contentAtStart = SQLiteContentCheck.read(st);
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA synchronous=" + synchronousMode.name());
            st.execute("PRAGMA temp_store=MEMORY");
        }
        verifyConnectionSettings(connection);
    }

    /** The file has to be exactly as EventTrail makes it. */
    private void requireOwnContent(Connection connection) throws SQLException {
        List<SQLiteContentCheck.Row> rows = contentAtStart;
        if (rows == null) {
            try (Statement statement = connection.createStatement()) { rows = SQLiteContentCheck.read(statement); }
            contentAtStart = rows;
        }
        String found = SQLiteContentCheck.otherKind(rows);
        if (found == null) {
            String older = olderFormat(rows);
            if (older != null) throw new SQLException(older);
            found = SQLiteContentCheck.unexpected(rows, RECLAMATION_OBJECTS, ownDefinitions());
        }
        if (found == null) return;
        throw new SQLException("EventTrail does not use its SQLite file: it holds something that EventTrail does not make",
                SQLiteContentCheck.refusal(EventTrailFailure.Code.SQLITE_UNEXPECTED_CONTENT,
                        String.valueOf(dbFile.getFileName()), found, EventTrailFailure.Phase.SCHEMA_INITIALIZATION));
    }

    /** The texts that make this file's objects. Changing a table there changes what the check expects, too. */
    private List<String> ownDefinitions() {
        List<String> made = new java.util.ArrayList<>(List.of(schemaVersionTableSql(), createLogTableSql(),
                createThingNameTableSql(), createThingKeyTableSql()));
        for (LogList list : activeLists()) made.add(createListTableSql(list));
        for (IndexSpec index : REQUIRED_INDEXES) {
            made.add(createIndexSql(index.name(), tableName(), String.join(", ", index.columns())));
        }
        for (IndexSpec index : thingKeyIndexes()) {
            made.add(createIndexSql(index.name(), thingKeyTableName(), String.join(", ", index.columns())));
        }
        return made;
    }

    /** The message for a database of an older format, or null. It isn't used either; it only says so in its own words. */
    private String olderFormat(List<SQLiteContentCheck.Row> rows) {
        boolean version = false;
        boolean names = false;
        boolean textRows = false;
        for (SQLiteContentCheck.Row row : rows) {
            version |= row.name().equals(SCHEMA_VERSION_TABLE);
            names |= row.name().equals(thingNameTableName());
            textRows |= row.name().equals(tableName()) && row.text() != null && row.text().contains("player_name");
        }
        return !version || !textRows ? null : names ? EARLIER_LAYOUT_MESSAGE : OLD_FORMAT_MESSAGE;
    }

    private static void restoreBusyTimeout(Connection connection) throws SQLException {
        connection.unwrap(SQLiteConnection.class).setBusyTimeout(5000);
    }

    /** SQLite virtual-machine steps between two deadline checks of a read (a check is one clock read). */
    static final int READ_DEADLINE_CHECK_STEPS = 1_000;

    /** Read deadline handlers registered and not yet cleared (test view: 0 when no read statement runs). */
    private final AtomicInteger registeredReadDeadlines = new AtomicInteger();

    /**
     * sqlite-timeout-01 own check MAJOR-1: whether the loaded Xerial driver keeps a progress handler per connection,
     * probed once per class load from the driver's own classes (no field is read or made accessible). The pinned
     * 3.53.2.1 does: NativeDB declares the instance field {@code long progressHandler} that holds each connection's
     * handler, and register_progress_handler/clear_progress_handler are NativeDB instance methods. An older driver
     * allowed by the jar-in-jar range may keep one handler for the whole process; two overlapping reads would then
     * share it and a clear under a running read could crash the JVM, so such a driver keeps the old behaviour (no read
     * deadline). The probe never throws: anything unexpected reads as "not per connection".
     */
    private static final boolean DRIVER_KEEPS_PROGRESS_HANDLER_PER_CONNECTION = probePerConnectionProgressHandler();

    static boolean probePerConnectionProgressHandler() {
        try {
            Class<?> nativeDb = Class.forName("org.sqlite.core.NativeDB", false,
                    SQLiteConnection.class.getClassLoader());
            Field handlerField = nativeDb.getDeclaredField("progressHandler");
            if (handlerField.getType() != long.class || Modifier.isStatic(handlerField.getModifiers())) return false;
            Method register = nativeDb.getMethod("register_progress_handler", int.class, ProgressHandler.class);
            Method clear = nativeDb.getMethod("clear_progress_handler");
            if (Modifier.isStatic(register.getModifiers()) || Modifier.isStatic(clear.getModifiers())) return false;
            ProgressHandler.class.getMethod("setHandler", Connection.class, int.class, ProgressHandler.class);
            ProgressHandler.class.getMethod("clearHandler", Connection.class);
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException notConfirmed) {
            return false;
        }
    }

    /** Package-private seam: whether reads get a deadline; tests force the fallback by overriding it. */
    boolean readDeadlinesSupported() {
        return DRIVER_KEEPS_PROGRESS_HANDLER_PER_CONNECTION;
    }

    /**
     * sqlite-timeout-01 (Owner 9:11 PM 12-02: a search that times out must say plainly it did not finish). The Xerial
     * driver's setQueryTimeout is a busy timeout only (JDBC3Statement.withConnectionTimeout sets the connection's busy
     * timeout for the call), so a read busy in SQLite's own work, such as a COUNT or a sort over many rows, ran to its
     * end however long that took. Here each lookup, inspect and status read statement's work gets a SQLite progress
     * handler on its connection: once {@code seconds} (the limit the caller set with setQueryTimeout) has passed, the
     * handler stops the statement (SQLITE_INTERRUPT) and the failure is reported as the read time limit
     * (SQLTimeoutException, classed TIMEOUT), so a lookup shows "search did not finish" or, when a scan had already
     * checked rows, its partial result. The handler is registered and cleared on the read worker's own thread, only
     * around this statement's work, on a connection the read borrowed alone; no write passes through here. Once
     * retired it never stops anything, even if clearing it failed. On a driver without per-connection progress
     * handlers ({@link #readDeadlinesSupported()} false) the read runs as before, with no deadline.
     */
    @Override
    protected <T> T runBoundedReadStatement(Statement statement, int seconds, java.util.concurrent.Callable<T> work)
            throws Exception {
        if (seconds <= 0 || !readDeadlinesSupported()) return work.call();
        SQLiteConnection sqlite = statement.getConnection().unwrap(SQLiteConnection.class);
        ReadDeadline deadline = new ReadDeadline(
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds));
        try {
            registeredReadDeadlines.incrementAndGet();
            ProgressHandler.setHandler(sqlite, READ_DEADLINE_CHECK_STEPS, deadline);
            return work.call();
        } catch (Exception failure) {
            if (!deadline.stopped()) throw failure;
            throw new SQLTimeoutException("EventTrail SQLite read ran past its " + seconds
                    + " s query time limit and was stopped", "HYT00", failure);
        } finally {
            deadline.retire();
            try {
                ProgressHandler.clearHandler(sqlite);
            } catch (SQLException | RuntimeException clearFailure) {
                // Retired above, so a handler left on the connection never stops a later statement.
                LOGGER.warn("EventTrail SQLite read deadline could not be cleared from its connection ({})",
                        EventTrailDiagnostics.safeFailureSummary(clearFailure));
            }
            registeredReadDeadlines.decrementAndGet();
        }
    }

    int registeredReadDeadlinesForTest() {
        return registeredReadDeadlines.get();
    }

    /** One read statement's deadline; called back by SQLite on the statement's own thread. */
    private static final class ReadDeadline extends ProgressHandler {
        private final long deadlineNanos;
        private volatile boolean retired;
        private volatile boolean stopped;

        private ReadDeadline(long deadlineNanos) {
            this.deadlineNanos = deadlineNanos;
        }

        @Override
        protected int progress() {
            if (retired || System.nanoTime() - deadlineNanos < 0L) return 0;
            stopped = true;
            return 1;
        }

        boolean stopped() {
            return stopped;
        }

        void retire() {
            retired = true;
        }
    }

    private void verifyConnectionSettings(Connection connection) throws SQLException {
        EventTrailConfig.SQLiteSynchronousMode policy = synchronousMode;
        if (policy == null) policy = EventTrailConfig.sqliteSynchronousMode();
        int expected = policy == EventTrailConfig.SQLiteSynchronousMode.FULL ? 2 : 1;
        try (Statement statement = connection.createStatement()) {
            for (String pragma : List.of("synchronous", "temp_store", "busy_timeout")) {
                int required = pragma.equals("synchronous") ? expected : pragma.equals("temp_store") ? 2 : 5000;
                try (ResultSet result = statement.executeQuery("PRAGMA " + pragma)) {
                    if (!result.next() || result.getInt(1) != required) {
                        throw new SQLException("SQLite borrowed connection does not match its captured " + pragma + " policy");
                    }
                }
            }
        }
    }

    @Override
    protected void prepareSchemaConnection(Connection connection) throws SQLException {
        requireOwnContent(connection);
        prepareNewFileReclamation(connection);
        for (int attempt = 1; attempt <= SCHEMA_LOCK_RETRY_ATTEMPTS; attempt++) {
            try (Statement st = connection.createStatement()) {
                try (ResultSet journal = st.executeQuery("PRAGMA journal_mode=WAL")) {
                    if (!journal.next() || !"wal".equalsIgnoreCase(journal.getString(1))) {
                        throw new SQLException("SQLite did not establish the required WAL journal mode");
                    }
                }
                try (ResultSet result = st.executeQuery("SELECT sqlite_version()")) {
                    if (!result.next()) throw new SQLException("SQLite runtime did not report a native core version");
                    LOGGER.info("EventTrail SQLite runtime: JDBC={}, native core={}, synchronous={}, mutation coordination={}. " +
                                    "Support requires an EventTrail-owned trusted file with no uncontrolled external writers/checkpointers; " +
                                    "this is not whole-pack security clearance.",
                            connection.getMetaData().getDriverVersion(), result.getString(1),
                            synchronousMode, coordinateMutations);
                }
                return;
            } catch (SQLException failure) {
                if (!isSqliteBusy(failure) || attempt == SCHEMA_LOCK_RETRY_ATTEMPTS) throw failure;
                try {
                    Thread.sleep(SCHEMA_LOCK_RETRY_DELAY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    SQLException interruptedFailure = new SQLException(
                            "Interrupted while waiting for SQLite schema initialization", interrupted);
                    interruptedFailure.addSuppressed(failure);
                    throw interruptedFailure;
                }
            }
        }
    }

    private void prepareNewFileReclamation(Connection connection) {
        SQLiteFileOwnership owner = fileOwnership;
        if (!initializeNewFileReclamation || !coordinateMutations || reclamationInitializationFailed
                || owner == null || !owner.createdDatabase()) return;
        try (Statement statement = connection.createStatement()) {
            owner.verifyCurrent();
            // CREATE_NEW, not an empty sqlite_master alone, establishes permission to prepare the layout.
            try (ResultSet rows = statement.executeQuery("SELECT name FROM main.sqlite_master LIMIT 1")) {
                if (rows.next()) return; // Schema retry: never alter an already established layout.
            }
            if (!SQLiteReclamationOperations.runtimeIdentity(connection)
                    || !SQLiteReclamationOperations.qualifiedRuntime(connection.getMetaData().getDriverVersion(),
                    SQLiteReclamationOperations.nativeVersion(statement))
                    || SQLiteReclamationOperations.scalar(statement, "PRAGMA main.page_size") != 4096) return;
            statement.executeUpdate("PRAGMA main.auto_vacuum=INCREMENTAL");
            if (SQLiteReclamationOperations.scalar(statement, "PRAGMA main.auto_vacuum") != 2)
                throw new SQLException("New-file incremental layout readback failed");
            owner.verifyCurrent();
        } catch (IOException | SQLException | RuntimeException unavailable) {
            reclamationInitializationFailed = true;
            LOGGER.warn("EventTrail SQLite new-file reclamation capability unavailable; normal storage remains enabled ({})",
                    EventTrailDiagnostics.safeFailureSummary(unavailable));
        }
    }

    private static boolean isSqliteBusy(SQLException failure) {
        return failure.getErrorCode() == 5 || failure.getErrorCode() == 6;
    }

    enum CheckpointMode { PASSIVE, FULL, RESTART, TRUNCATE }

    record CheckpointResult(int busy, int logFrames, int checkpointedFrames) {}

    final CheckpointResult checkpoint(CheckpointMode mode) throws SQLException {
        if (mode == null) throw new IllegalArgumentException("SQLite checkpoint mode is required");
        int[] result = executeCoordinatedCheckpoint("PRAGMA wal_checkpoint(" + mode.name() + ")");
        return new CheckpointResult(result[0], result[1], result[2]);
    }

    /** writer-spool design-02 6.1: at synchronous=NORMAL a WAL commit is not synced; deletes wait for a checkpoint. */
    @Override
    protected boolean spoolCommitNeedsCheckpoint() {
        return synchronousMode == EventTrailConfig.SQLiteSynchronousMode.NORMAL;
    }

    /**
     * design-02 6.1 with the Advisor's m-4: a coordinated PASSIVE checkpoint confirms the writer's last commit
     * before the call only when it was not busy, the target is in WAL ({@code logFrames >= 0}) and every frame was
     * copied ({@code checkpointedFrames == logFrames}). Called by the writer between units, never in a transaction.
     */
    @Override
    protected boolean spoolCheckpointConfirms() throws SQLException {
        CheckpointResult result = checkpoint(CheckpointMode.PASSIVE);
        return checkpointConfirms(result);
    }

    static boolean checkpointConfirms(CheckpointResult result) {
        return result.busy() == 0 && result.logFrames() >= 0 && result.checkpointedFrames() == result.logFrames();
    }

    @Override
    protected boolean prepareSchemaRetry(SQLException failure, int failedAttempts)
            throws SQLException {
        if (!isSqliteBusy(failure) || failedAttempts >= SCHEMA_LOCK_RETRY_ATTEMPTS) {
            return false;
        }
        try {
            Thread.sleep(SCHEMA_LOCK_RETRY_DELAY_MILLIS);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            SQLException interruptedFailure = new SQLException(
                    "Interrupted while retrying SQLite schema initialization", interrupted);
            interruptedFailure.addSuppressed(failure);
            throw interruptedFailure;
        }
    }

    @Override
    protected String createLogTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS logs (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    timestamp   INTEGER NOT NULL,
                    action_ref  INTEGER NOT NULL,
                    player_ref  INTEGER NOT NULL,
                    world_ref   INTEGER NOT NULL,
                    pos_x       INTEGER NOT NULL,
                    pos_y       INTEGER NOT NULL,
                    pos_z       INTEGER NOT NULL,
                    block_ref   INTEGER,
                    extra_data  TEXT
                )
                """;
    }

    /** DB size A: the lists have no prefix here, like the other SQLite tables. */
    @Override
    protected String listTablePrefix() {
        return "";
    }

    /**
     * DB size A: a list's text columns compare BINARY (SQLite's default: byte for byte). The table is created without
     * any COLLATE clause, so one found in its definition means it was changed outside EventTrail: refused.
     */
    @Override
    protected void validateListColumnCollation(Connection connection, String schema, String table, String column)
            throws SQLException {
        String definition = listDefinition(connection, table);
        if (definition == null) throw new SQLException(listCollationMessage(table, column, null, "BINARY"));
        if (!definition.toUpperCase(java.util.Locale.ROOT).contains("COLLATE")) return;
        // Refused: the message names the text column whose own definition has the clause (else this column).
        String named = column;
        for (LogList list : activeLists()) {
            if (!listTableName(list).equals(table)) continue;
            for (String text : list.textColumns) {
                if (java.util.regex.Pattern.compile("(?i)(^|[(,])\\s*[\"`\\[]?" + text + "[\"`\\]]?\\s[^,]*(?<!\\w)COLLATE(?!\\w)")
                        .matcher(definition).find()) {
                    named = text;
                    break;
                }
            }
        }
        throw new SQLException(listCollationMessage(table, named, "not BINARY", "BINARY"));
    }

    /**
     * DB size A: a list's ids come from AUTOINCREMENT, so SQLite never hands out a removed entry's id again (a plain
     * INTEGER PRIMARY KEY may reuse the largest one after the list cleanup, and an old row would then name the new
     * entry). A list whose id column lacks it was made by an earlier test build of this format or changed outside
     * EventTrail: refused, never changed.
     */
    @Override
    protected void validateListIdsNeverReused(Connection connection, String table, LogList list) throws SQLException {
        String definition = listDefinition(connection, table);
        if (definition == null || !java.util.regex.Pattern.compile("(?i)(^|[(,])\\s*[\"`\\[]?" + list.idColumn
                + "[\"`\\]]?\\s+INTEGER\\b[^,]*(?<!\\w)AUTOINCREMENT(?!\\w)").matcher(definition).find()) {
            throw new SQLException(listIdReuseMessage(table));
        }
    }

    /** The plain refusal of a SQLite list made without AUTOINCREMENT. */
    static String listIdReuseMessage(String table) {
        return "EventTrail cannot use this database: its name list '" + table + "' was made without AUTOINCREMENT,"
                + " so SQLite could give a removed entry's number to a new one and old rows would then show the wrong"
                + " name. It was made by an earlier test build or changed outside EventTrail. EventTrail storage stays"
                + " off: start EventTrail with a new, empty database.";
    }

    /** A SQLite list's CREATE TABLE text, as stored (null when SQLite keeps none). */
    private static String listDefinition(Connection connection, String table) throws SQLException {
        try (java.sql.PreparedStatement statement = connection.prepareStatement(LIST_TABLE_SQL)) {
            statement.setString(1, table);
            try (java.sql.ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail SQLite name list definition is unavailable.");
                }
                return result.getString(1);
            }
        }
    }

    @Override
    protected String thingNameTableName() {
        return "thing_names";
    }

    @Override
    protected String thingKeyTableName() {
        return "thing_keys";
    }

    /**
     * The names dictionary (schema version 2, ids addendum A): BINARY collation by default, so exact by code. Its ids
     * come from AUTOINCREMENT (Advisor condition C1, like the lists), so a removed name's id is never handed out again.
     */
    @Override
    protected String createThingNameTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS thing_names (
                    name_id   INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
                    thing_key TEXT    NOT NULL UNIQUE
                )
                """;
    }

    /**
     * Advisor condition C1: the dictionary's {@code name_id} must be AUTOINCREMENT, or SQLite could give a removed
     * name's id to a new one and old rows' searchable names would then point at the wrong name. Read-only: a
     * dictionary made without it is refused with {@link #thingNameIdReuseMessage}, never changed.
     */
    @Override
    protected void validateThingNameIdsNeverReused(Connection connection, String table) throws SQLException {
        String definition = listDefinition(connection, table);
        if (definition == null || !java.util.regex.Pattern.compile(
                "(?i)(^|[(,])\\s*[\"`\\[]?name_id[\"`\\]]?\\s+INTEGER\\b[^,]*(?<!\\w)AUTOINCREMENT(?!\\w)")
                .matcher(definition).find()) {
            throw new SQLException(thingNameIdReuseMessage(table));
        }
    }

    /** The plain refusal of a SQLite searchable-name table made without AUTOINCREMENT. */
    static String thingNameIdReuseMessage(String table) {
        return "EventTrail cannot use this database: its searchable-name table '" + table + "' was made without"
                + " AUTOINCREMENT, so SQLite could give a removed name's number to a new one and old rows would then"
                + " be found under the wrong name. It was made by an earlier test build or changed outside EventTrail."
                + " EventTrail storage stays off: start EventTrail with a new, empty database.";
    }

    /** The per-row key table: WITHOUT ROWID, clustered by (log_id, name_id). */
    @Override
    protected String createThingKeyTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS thing_keys (
                    log_id    INTEGER NOT NULL,
                    name_id   INTEGER NOT NULL,
                    timestamp INTEGER NOT NULL,
                    PRIMARY KEY (log_id, name_id)
                ) WITHOUT ROWID
                """;
    }

    @Override
    protected String schemaVersionUpsertSql() {
        return """
                INSERT INTO eventtrail_schema_version (component, version, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(component) DO UPDATE SET
                    version = MAX(eventtrail_schema_version.version, excluded.version),
                    updated_at = CASE
                        WHEN excluded.version > eventtrail_schema_version.version THEN excluded.updated_at
                        ELSE eventtrail_schema_version.updated_at
                    END
                """;
    }

    @Override
    protected String createIndexSql(String indexName, String table, String columns) {
        return "CREATE INDEX IF NOT EXISTS " + indexName + " ON " + table + " (" + columns + ")";
    }

    @Override
    protected void ensureSchemaIndexes(Connection connection) throws SQLException {
        ensureIndexes(connection, "logs", REQUIRED_INDEXES);
        LOGGER.info("EventTrail SQLite storage schema is ready");
    }

    @Override
    protected void validateSchemaIndexes(Connection connection) throws SQLException {
        requireIndexes(connection, "logs", REQUIRED_INDEXES);
        try (Statement statement = connection.createStatement()) {
            maintenanceObservation = inspectMaintenance(connection, statement);
        } catch (SQLException | RuntimeException unavailable) {
            // Reporting is subordinate to normal schema/storage correctness.
            maintenanceObservation = StorageMaintenanceSnapshot.unavailable(
                    StorageMaintenanceSnapshot.Backend.SQLITE, System.currentTimeMillis());
        }
    }

    @Override
    protected int consistentReadTransactionIsolation() {
        // Xerial SQLite supports SERIALIZABLE rather than JDBC REPEATABLE_READ.
        return Connection.TRANSACTION_SERIALIZABLE;
    }

    static void requireSafeStoragePath(Path databaseFile) throws IOException {
        Path normalizedDatabase = databaseFile.toAbsolutePath().normalize();
        Path directory = normalizedDatabase.getParent();
        if (directory == null) {
            throw new IOException("EventTrail SQLite path has no storage directory.");
        }
        Path parent = directory.getParent();
        if (parent == null) {
            throw new IOException("EventTrail storage directory has no parent.");
        }
        requireSafeDirectory(parent, null);
        if (Files.notExists(directory, NO_FOLLOW)) {
            Files.createDirectory(directory);
        }
        requireSafeDirectory(directory, parent);
        if (Files.exists(normalizedDatabase, NO_FOLLOW)) {
            requireSafeRegularFile(normalizedDatabase, directory);
        }
    }

    private static void requireSafeDirectory(Path directory, Path expectedParent) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(
                directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (Files.isSymbolicLink(directory) || attributes.isSymbolicLink()
                || attributes.isOther() || !attributes.isDirectory()) {
            throw new IOException("EventTrail storage path is not a regular non-symbolic directory.");
        }
        if (expectedParent != null) {
            Path actualParent = directory.toRealPath().getParent();
            Path requiredParent = expectedParent.toRealPath();
            if (actualParent == null || !actualParent.equals(requiredParent)) {
                throw new IOException("EventTrail storage directory resolves outside its expected parent.");
            }
        }
    }

    private static void requireSafeRegularFile(Path file, Path expectedParent) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(
                file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (Files.isSymbolicLink(file) || attributes.isSymbolicLink()
                || attributes.isOther() || !attributes.isRegularFile()) {
            throw new IOException("EventTrail SQLite target is not a regular non-symbolic file.");
        }
        Path actualParent = file.toRealPath().getParent();
        Path requiredParent = expectedParent.toRealPath();
        if (actualParent == null || !actualParent.equals(requiredParent)) {
            throw new IOException("EventTrail SQLite target resolves outside its storage directory.");
        }
    }

    @Override
    protected String tableName() {
        return "logs";
    }

    @Override
    protected boolean usesServerIdColumn() {
        return false;
    }

    @Override
    public String getBackendName() {
        return "SQLite";
    }

    @Override
    protected String containerAccessPhaseComparisonSql() {
        // SQLite LIKE folds ASCII case regardless of a column's BINARY collation.
        return "CAST(SUBSTR(COALESCE(extra_data,''),1,?) AS BLOB) = CAST(? AS BLOB)";
    }

    @Override
    public StorageTransportSecurity getTransportSecurity() {
        return StorageTransportSecurity.local();
    }

}
