package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ProductionAuditPayloadCodec;
import io.github.betapetey.eventtrail.audit.StoredListText;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** MySQL backend using the official MySQL Connector/J driver. */
public final class MySqlStorage extends AbstractJdbcStorage {
    static final String NULL_LOGGER = "com.mysql.cj.log.NullLogger";
    static final String ACQUIRE_SCHEMA_LOCK_SQL = "SELECT GET_LOCK(?, ?)";
    static final String RELEASE_SCHEMA_LOCK_SQL = "SELECT RELEASE_LOCK(?)";
    private static final String SERVER_ID_METADATA_SQL = """
            SELECT DATA_TYPE, CHARACTER_SET_NAME, COLLATION_NAME,
                   CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE
            FROM INFORMATION_SCHEMA.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?
            """;
    static final String THING_KEY_COLLATION_SQL = """
            SELECT COLLATION_NAME
            FROM INFORMATION_SCHEMA.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'thing_key'
            """;
    /**
     * The dictionary key's collation (Owner 1:05 AM 12-03): utf8mb4_0900_bin compares by code point and is NO PAD,
     * so case, accents and trailing spaces all count; utf8mb4_bin would ignore trailing spaces (PAD SPACE). In
     * MySQL Server since 8.0.17; EventTrail needs 8.4 or newer.
     */
    static final String THING_KEY_COLLATION = "utf8mb4_0900_bin";
    private static final String TABLE_CONTRACT_SQL = """
            SELECT t.ENGINE, c.DATA_TYPE, c.IS_NULLABLE, c.EXTRA
            FROM INFORMATION_SCHEMA.TABLES t
            JOIN INFORMATION_SCHEMA.COLUMNS c
              ON c.TABLE_SCHEMA = t.TABLE_SCHEMA AND c.TABLE_NAME = t.TABLE_NAME
            WHERE t.TABLE_SCHEMA = DATABASE() AND t.TABLE_NAME = ? AND c.COLUMN_NAME = 'id'
            """;
    /**
     * M-3 (Owner 9:44 PM 12-03, decision 6 B: shared databases are supported): the server's log-id index keeps the
     * log ids in order within each server, so this server's newest log id (the high-water read before every lookup,
     * {@code MAX(id)} for this server) is read from the end of its own part of the index while the statement is
     * planned, for every server that shares the database, whatever the other servers wrote after it. Without it
     * MySQL reads that id through every one of this server's entries. The read keeps its {@code MAX(id)} form: an
     * {@code ORDER BY id DESC LIMIT 1} form can be planned as a backward primary-key scan through the other servers'
     * newer rows instead of this index. A database made before it is refused at start as missing a required index,
     * never changed.
     */
    static final IndexSpec SERVER_LOG_ID_INDEX = indexSpec("idx_eventtrail_server_log_id", "server_ref", "id");
    /**
     * DB size A: the log row's list ids. One player index serves both the UUID and the name lookups (a player's
     * entries are found in the player list first). On MySQL the player index also holds the action after the time,
     * so a player's entries of chosen actions are counted from the index alone, and the position index also holds
     * the time, so an area search over a time window is counted from the index alone instead of reading every row
     * of the area. Each keeps the old index's columns as its leading columns, so every lookup the old one served it
     * serves too. The server's log-id index ({@link #SERVER_LOG_ID_INDEX}, M-3) is required as well.
     */
    static final List<IndexSpec> REQUIRED_INDEXES = List.of(
            indexSpec("idx_eventtrail_server_time", "server_ref", "timestamp"),
            indexSpec("idx_eventtrail_server_world_time", "server_ref", "world_ref", "timestamp"),
            indexSpec("idx_eventtrail_server_pos_time",
                    "server_ref", "world_ref", "pos_x", "pos_y", "pos_z", "timestamp"),
            indexSpec("idx_eventtrail_server_player_time_action",
                    "server_ref", "player_ref", "timestamp", "action_ref"),
            indexSpec("idx_eventtrail_server_action_time", "server_ref", "action_ref", "timestamp"),
            SERVER_LOG_ID_INDEX);
    /** Every list text column's collation (DB size A, Owner 1:04 AM 12-03): byte for byte, NO PAD. */
    static final String LIST_TEXT_COLLATION = THING_KEY_COLLATION;
    private static final String LIST_COLUMN_COLLATION_SQL = """
            SELECT COLLATION_NAME
            FROM INFORMATION_SCHEMA.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?
            """;
    private final String host;
    private final int port;
    private final String database;
    private final String username;
    private final String password;
    private final boolean ssl;
    private final String sslCaFile;
    private final Path tlsTemporaryDirectory;
    private final String schemaLockName;
    private MySqlTlsTrustStore tlsTrustStore;
    /**
     * R8 test seam (N2, M1): applied to the finished pool configuration before the pool is made, so a same-package
     * test can set a short {@code socketTimeout} or a DataSource-level JDBC wrapper. Null in production.
     */
    volatile Consumer<HikariConfig> poolConfigCustomizerForTest;

    public MySqlStorage(String serverId, String host, int port, String database, String username, String password, boolean ssl) {
        this(serverId, host, port, database, username, password, ssl, null);
    }

    public MySqlStorage(
            String serverId,
            String host,
            int port,
            String database,
            String username,
            String password,
            boolean ssl,
            String sslCaFile) {
        this(serverId, host, port, database, username, password, ssl, sslCaFile, null);
    }

    MySqlStorage(
            String serverId,
            String host,
            int port,
            String database,
            String username,
            String password,
            boolean ssl,
            String sslCaFile,
            Path tlsTemporaryDirectory) {
        super(serverId, ProductionAuditPayloadCodec.instance());
        this.host = host;
        this.port = port;
        this.database = database;
        this.username = username;
        this.password = password;
        this.ssl = ssl;
        this.sslCaFile = sslCaFile == null || sslCaFile.isBlank() ? null : sslCaFile;
        this.tlsTemporaryDirectory = tlsTemporaryDirectory;
        if (!ssl && this.sslCaFile != null) {
            throw new IllegalArgumentException("A MySQL CA file requires TLS");
        }
        if (ssl && this.sslCaFile == null) {
            throw new IllegalArgumentException(
                    "MySQL TLS requires an explicit CA certificate file");
        }
        this.schemaLockName = "eventtrail-schema-" + Integer.toUnsignedString(database.hashCode(), 16);
    }

    @Override
    protected HikariConfig createPoolConfig() {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("MySQL JDBC driver is missing from the EventTrail JAR", e);
        }

        if (tlsTrustStore != null) {
            throw new IllegalStateException("MySQL storage already owns a TLS truststore");
        }
        MySqlTlsTrustStore createdTrustStore = null;
        try {
            if (ssl) {
                createdTrustStore = MySqlTlsTrustStore.create(
                        Path.of(sslCaFile), tlsTemporaryDirectory);
            }
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(jdbcUrl(host, port));
            config.setDriverClassName("com.mysql.cj.jdbc.Driver");
            config.setUsername(username);
            config.setPassword(password);
            config.setCatalog(database);
            configureTransportSecurity(config, ssl, createdTrustStore);
            config.addDataSourceProperty(
                    "connectTimeout",
                    Integer.toString(EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get()));
            config.addDataSourceProperty(
                    "socketTimeout", Integer.toString(configuredSocketTimeoutMillis()));
            // R8 tests only (N2, M1): a short socket timeout, or a DataSource-level wrapper that HikariCP wraps.
            Consumer<HikariConfig> customizer = poolConfigCustomizerForTest;
            if (customizer != null) customizer.accept(config);
            tlsTrustStore = createdTrustStore;
            createdTrustStore = null;
            return config;
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalStateException(
                    "EventTrail could not create the verified MySQL TLS truststore", failure);
        } finally {
            closeTrustStoreQuietly(createdTrustStore);
        }
    }

    /**
     * R8 item 2 [F8]: a writer attempt's server session can be identified (CONNECTION_ID, server uuid, user and boot
     * time), so an uncertain attempt is resolved by a gone-proof and a lookup; no Connector/J {@code autoReconnect}
     * is set (item 3), so a lease never changes session under a captured identity.
     */
    @Override
    protected boolean supportsSessionIdentity() {
        return true;
    }

    /** R8 item 3: the one capture statement, validated; UNKNOWN on any SQLException or RuntimeException. */
    @Override
    protected SessionIdentity captureSessionIdentity(Connection connection, NameStatements seam, int timeoutSeconds) {
        return readSessionIdentity(connection, seam, timeoutSeconds);
    }

    @Override
    protected void acquireSchemaLock(Connection connection) throws SQLException {
        int timeoutSeconds = Math.max(1,
                (EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get() + 999) / 1_000);
        try (PreparedStatement statement = connection.prepareStatement(ACQUIRE_SCHEMA_LOCK_SQL)) {
            statement.setString(1, schemaLockName);
            statement.setInt(2, timeoutSeconds);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new SQLException("Timed out waiting for EventTrail MySQL schema initialization lock.");
                }
            }
        }
    }

    @Override
    protected void releaseSchemaLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(RELEASE_SCHEMA_LOCK_SQL)) {
            statement.setString(1, schemaLockName);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new SQLException("EventTrail MySQL schema initialization lock was not released.");
                }
            }
        }
    }

    /** Advisor MINOR-2: the read-only probe for the collation every EventTrail text column uses. */
    static final String COLLATION_PROBE_SQL =
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLLATIONS WHERE COLLATION_NAME = ?";
    static final String MISSING_COLLATION_MESSAGE = "EventTrail cannot use this MySQL server: it does not have the "
            + THING_KEY_COLLATION + " collation that EventTrail's tables need (MySQL 8.0.17 and newer have it;"
            + " EventTrail needs MySQL 8.4 or newer). Nothing was created. EventTrail storage stays off.";
    static final String PARTIAL_SCHEMA_ADVICE = " EventTrail storage stays off. MySQL cannot undo a table it has"
            + " made, so an interrupted first start can leave some EventTrail tables behind: drop every table whose"
            + " name starts with eventtrail_ in this database (only if it holds no records you need), or start"
            + " EventTrail with a new, empty database.";

    /**
     * Advisor MINOR-2: before the first CREATE of a fresh install, check the server has utf8mb4_0900_bin. A server
     * without it (MySQL before 8.0.17, MariaDB) would otherwise fail at the first table that names it, after MySQL
     * had already kept the tables made before it (DDL commits at once), and every later start would then be refused
     * as a partial schema.
     */
    @Override
    protected void checkBeforeFreshSchema(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(COLLATION_PROBE_SQL)) {
            statement.setString(1, THING_KEY_COLLATION);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getLong(1) < 1) throw new SQLException(MISSING_COLLATION_MESSAGE);
            }
        }
    }

    @Override
    protected String partialSchemaAdvice() {
        return PARTIAL_SCHEMA_ADVICE;
    }

    static int configuredSocketTimeoutMillis() {
        return JdbcTimeouts.socketTimeoutMillis(
                EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get(),
                EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get());
    }

    static boolean allowsPublicKeyRetrieval(boolean ssl) {
        return !ssl;
    }

    static String jdbcUrl(String host, int port) {
        return "jdbc:mysql://" + JdbcUrlSupport.hostForUrl(host) + ":" + port + "/";
    }

    static void configureTransportSecurity(
            HikariConfig config,
            boolean ssl,
            MySqlTlsTrustStore trustStore) {
        if (ssl != (trustStore != null)) {
            throw new IllegalArgumentException(
                    "Verified MySQL TLS requires exactly one run-owned truststore");
        }
        config.addDataSourceProperty("sslMode", ssl ? "VERIFY_IDENTITY" : "DISABLED");
        config.addDataSourceProperty("paranoid", "true");
        config.addDataSourceProperty("logger", NULL_LOGGER);
        config.addDataSourceProperty("openTelemetry", JdbcShutdownDiagnostics.enabled() ? "REQUIRED" : "DISABLED");
        if (ssl) {
            config.addDataSourceProperty("fallbackToSystemTrustStore", "false");
            config.addDataSourceProperty("fallbackToSystemKeyStore", "false");
            config.addDataSourceProperty("trustCertificateKeyStoreUrl", trustStore.url());
            config.addDataSourceProperty("trustCertificateKeyStoreType", "PKCS12");
            config.addDataSourceProperty(
                    "trustCertificateKeyStorePassword", trustStore.password());
        }
        config.addDataSourceProperty(
                "allowPublicKeyRetrieval", Boolean.toString(allowsPublicKeyRetrieval(ssl)));
    }

    Path activeTlsTrustStorePathForTesting() {
        return tlsTrustStore == null ? null : tlsTrustStore.pathForTesting();
    }

    @Override
    protected void closeBackendResources() throws IOException {
        MySqlTlsTrustStore current = tlsTrustStore;
        tlsTrustStore = null;
        if (current != null) current.close();
    }

    private static void closeTrustStoreQuietly(MySqlTlsTrustStore trustStore) {
        if (trustStore == null) return;
        try {
            trustStore.close();
        } catch (IOException ignored) {
            // MySqlTlsTrustStore has already registered deleteOnExit fallback.
        }
    }

    @Override
    public StorageTransportSecurity getTransportSecurity() {
        return ssl
                ? StorageTransportSecurity.verifiedTls(sslCaFile != null)
                : StorageTransportSecurity.disabled();
    }

    @Override
    protected String schemaVersionUpsertSql() {
        return """
                INSERT INTO eventtrail_schema_version (component, version, updated_at)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    updated_at = IF(VALUES(version) > version, VALUES(updated_at), updated_at),
                    version = GREATEST(version, VALUES(version))
                """;
    }

    // ---- writer-spool design-02 6.3 and 6.4 (M-1, M-2) ----
    private static final String VERSION_TABLE_ENGINE_SQL = """
            SELECT ENGINE FROM INFORMATION_SCHEMA.TABLES
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'eventtrail_schema_version'
            """;
    /** The values read before the spool changed them; writer thread or init only. */
    private long spoolPreviousWaitTimeout = -1L;
    private long spoolPreviousLockWaitTimeout = -1L;
    /** MAJOR-4 (r2): the session value before the advance's bound (writer thread only). */
    private long spoolPreviousAdvanceLockWaitTimeout = -1L;

    @Override
    protected int spoolBackendCode() {
        return DiskSpool.BACKEND_MYSQL;
    }

    /** M-1: the position row must be in a transactional table; InnoDB only (MariaDB's Aria is refused too). */
    @Override
    protected boolean spoolVersionTableTransactional(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(VERSION_TABLE_ENGINE_SQL);
             ResultSet result = statement.executeQuery()) {
            return result.next() && isTransactionalEngine(result.getString(1)) && !result.next();
        }
    }

    /** M-2 step 1: a dead client's transaction ends within about a minute; the value read before is restored. */
    @Override
    protected void spoolApplySessionLimit(Connection connection) throws SQLException {
        spoolPreviousWaitTimeout = readSessionValue(connection, "SELECT @@SESSION.wait_timeout");
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION wait_timeout = 60");
        }
    }

    @Override
    protected boolean spoolRestoreSessionLimit(Connection connection) {
        return restoreSpoolSessionValue(connection, "wait_timeout", spoolPreviousWaitTimeout);
    }

    /** M-2 step 2: the start-up check waits at most 2 s for the position row's lock. */
    @Override
    protected void spoolApplyInitLockBound(Connection connection) throws SQLException {
        // r6: cleared first, as the advance bound does, so a failed read never lets the restore SET a value that an
        // earlier start-up step left here.
        spoolPreviousLockWaitTimeout = -1L;
        spoolPreviousLockWaitTimeout = readSessionValue(connection, "SELECT @@SESSION.innodb_lock_wait_timeout");
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION innodb_lock_wait_timeout = 2");
        }
    }

    /** r5: a failure is recorded for {@link #spoolTakeRestoreFailure}; the caller then evicts the connection. */
    @Override
    protected boolean spoolRestoreInitLockBound(Connection connection) {
        return restoreSpoolSessionValue(connection, "innodb_lock_wait_timeout", spoolPreviousLockWaitTimeout);
    }

    /** MAJOR-4 (r2): the advance waits at most 2 s for the position row's lock; restored right after it. */
    @Override
    protected void spoolApplyAdvanceLockBound(Connection connection) throws SQLException {
        spoolPreviousAdvanceLockWaitTimeout = -1L;
        long previous = readSessionValue(connection, "SELECT @@SESSION.innodb_lock_wait_timeout");
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION innodb_lock_wait_timeout = 2");
        }
        spoolPreviousAdvanceLockWaitTimeout = previous;
    }

    @Override
    protected boolean spoolEndAdvanceLockBound(Connection connection) {
        return spoolRestoreAdvanceLockBound(connection);
    }

    @Override
    protected boolean spoolRestoreAdvanceLockBound(Connection connection) {
        long previous = spoolPreviousAdvanceLockWaitTimeout;
        spoolPreviousAdvanceLockWaitTimeout = -1L;
        return restoreSpoolSessionValue(connection, "innodb_lock_wait_timeout", previous);
    }

    /**
     * r4 (N-1, M-2): the first restore failure since the last call; the caller names it in its WARN. r5: the
     * start-up check's restore records it too. Used by one thread at a time (init, then the writer).
     */
    private SQLException spoolRestoreFailure;

    @Override
    protected SQLException spoolTakeRestoreFailure() {
        SQLException failure = spoolRestoreFailure;
        spoolRestoreFailure = null;
        return failure;
    }

    /**
     * Restores a session value the spool changed ({@code value < 0}: nothing was changed), recording its failure
     * for {@link #spoolTakeRestoreFailure}. Never throws. r5: used by all three restores (start-up and writer).
     */
    private boolean restoreSpoolSessionValue(Connection connection, String variable, long value) {
        if (value < 0) return true;
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION " + variable + " = " + value);
            return true;
        } catch (SQLException failure) {
            if (spoolRestoreFailure == null) spoolRestoreFailure = failure;
            return false;
        } catch (RuntimeException failure) {
            if (spoolRestoreFailure == null) {
                spoolRestoreFailure = new SQLException("MySQL restore of " + variable + " failed", failure);
            }
            return false;
        }
    }

    private static long readSessionValue(Connection connection, String sql) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            if (!result.next()) throw new SQLException("MySQL did not report a session value", "ETSP7");
            return result.getLong(1);
        }
    }

    @Override
    protected String createLogTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_logs (
                    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    server_ref INT NOT NULL,
                    timestamp BIGINT NOT NULL,
                    action_ref SMALLINT NOT NULL,
                    player_ref INT NOT NULL,
                    world_ref INT NOT NULL,
                    pos_x INT NOT NULL,
                    pos_y INT NOT NULL,
                    pos_z INT NOT NULL,
                    block_ref INT NULL,
                    extra_data LONGTEXT NULL
                ) ENGINE=InnoDB
                """;
    }

    /**
     * DB size A: each list's exact form. Every text column is utf8mb4 with {@link #LIST_TEXT_COLLATION} (byte for
     * byte, NO PAD), as long as {@link StoredListText}'s caps (Owner C4 B; a longer text is stored shortened and
     * marked, never refused). InnoDB's unique keys count 4 bytes per utf8mb4 character, at most 3072 bytes per key:
     * players (server_ref 4 + player_uuid 64x4+2 + player_name 512x4+2) = 2312 bytes, worlds (4 + 512x4+2) = 2054
     * bytes. The block list is unique on the SHA-256 of its text, so block_state is in no key: MEDIUMTEXT (16 MiB,
     * stored off the row, so the 65 535-byte row limit is not touched) holds the 1 MiB cap, which is a backstop only:
     * the 256 KiB single-entry limit at admission is reached first (own check M3).
     */
    @Override
    protected String createListTableSql(LogList list) {
        String text = " CHARACTER SET utf8mb4 COLLATE " + LIST_TEXT_COLLATION + " NOT NULL";
        String server = "server_ref INT NOT NULL, ";
        String body = switch (list) {
            case SERVER -> "server_ref INT NOT NULL AUTO_INCREMENT, server_id VARCHAR("
                    + StoredListText.SERVER_ID_CHARS + ")" + text
                    + ", PRIMARY KEY (server_ref), UNIQUE KEY uq_eventtrail_servers (server_id)";
            case ACTION -> "action_ref SMALLINT NOT NULL AUTO_INCREMENT, action_type VARCHAR("
                    + StoredListText.ACTION_CHARS + ")" + text
                    + ", PRIMARY KEY (action_ref), UNIQUE KEY uq_eventtrail_actions (action_type)";
            case PLAYER -> "player_ref INT NOT NULL AUTO_INCREMENT, " + server + "player_uuid VARCHAR("
                    + StoredListText.PLAYER_UUID_CHARS + ")" + text
                    + ", player_name VARCHAR(" + StoredListText.PLAYER_NAME_CHARS + ")" + text
                    + ", PRIMARY KEY (player_ref),"
                    + " UNIQUE KEY uq_eventtrail_players (server_ref, player_uuid, player_name)";
            case WORLD -> "world_ref INT NOT NULL AUTO_INCREMENT, " + server + "world VARCHAR("
                    + StoredListText.WORLD_CHARS + ")" + text
                    + ", PRIMARY KEY (world_ref), UNIQUE KEY uq_eventtrail_worlds (server_ref, world)";
            case BLOCK -> "block_ref INT NOT NULL AUTO_INCREMENT, " + server + "block_hash BINARY(32) NOT NULL,"
                    + " block_state MEDIUMTEXT" + text + ", PRIMARY KEY (block_ref),"
                    + " UNIQUE KEY uq_eventtrail_blocks (server_ref, block_hash)";
        };
        return "CREATE TABLE IF NOT EXISTS " + listTableName(list) + " (" + body + ") ENGINE=InnoDB";
    }

    /** A list text in the list column's own character set and collation (as {@link #thingKeyParameterSql}). */
    @Override
    protected String listTextParameterSql() {
        return "CONVERT(? USING utf8mb4) COLLATE " + LIST_TEXT_COLLATION;
    }

    /** Insert-if-absent: changes nothing on a duplicate and, unlike INSERT IGNORE, still reports every other error. */
    @Override
    protected String listInsertConflictSql(LogList list) {
        return " ON DUPLICATE KEY UPDATE " + list.idColumn + " = " + list.idColumn;
    }

    /** DB size A: a list text column must be {@link #LIST_TEXT_COLLATION}; anything else is refused, never changed. */
    @Override
    protected void validateListColumnCollation(Connection connection, String schema, String table, String column)
            throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(LIST_COLUMN_COLLATION_SQL)) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail MySQL name list column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail MySQL name list column metadata is ambiguous.");
                }
            }
        }
        if (!LIST_TEXT_COLLATION.equalsIgnoreCase(collation)) {
            throw new SQLException(listCollationMessage(table, column, collation, LIST_TEXT_COLLATION));
        }
    }

    /**
     * The names dictionary (schema version 2, ids addendum A): {@code thing_key} in utf8mb4_0900_bin
     * ({@link #THING_KEY_COLLATION}), so equality, ranges and the unique key go by code point with no padding; one
     * ID per (server, key). Advisor condition C2: {@code server_id} is utf8mb4_0900_bin too (NO PAD), like the six
     * list columns, so "Survival" and "Survival " never share a dictionary.
     */
    @Override
    protected String createThingNameTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_thing_names (
                    name_id BIGINT NOT NULL AUTO_INCREMENT,
                    server_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                    thing_key VARCHAR(515) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                    PRIMARY KEY (name_id),
                    UNIQUE KEY uq_eventtrail_thing_names_server_key (server_id, thing_key)
                ) ENGINE=InnoDB
                """;
    }

    /**
     * The per-row key table: clustered by (log_id, name_id), the order rows arrive in; the secondary key carries the
     * primary key's {@code log_id}.
     */
    @Override
    protected String createThingKeyTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_thing_keys (
                    log_id BIGINT NOT NULL,
                    name_id BIGINT NOT NULL,
                    timestamp BIGINT NOT NULL,
                    PRIMARY KEY (log_id, name_id)
                ) ENGINE=InnoDB
                """;
    }

    @Override
    protected List<IndexSpec> thingKeyIndexes() {
        return List.of(indexSpec("idx_eventtrail_thing_keys_name_time", "name_id", "timestamp"));
    }

    /**
     * Insert-if-absent on the unique key. {@code ON DUPLICATE KEY UPDATE name_id = name_id} changes nothing on a
     * duplicate and, unlike INSERT IGNORE, still reports every other error.
     */
    @Override
    protected String insertThingNamesSql(int count) {
        return "INSERT INTO eventtrail_thing_names (server_id, thing_key) VALUES "
                + String.join(", ", java.util.Collections.nCopies(count,
                        "(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_bin,"
                                + " CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_bin)"))
                + " ON DUPLICATE KEY UPDATE name_id = name_id";
    }

    @Override
    protected void validateStorageSchemaContract(Connection connection) throws SQLException {
        validateExternalColumnContract(connection);
        MySqlTableContract contract = readTableContract(connection);
        if (!isTransactionalEngine(contract.engine())) {
            throw new SQLException(
                    "EventTrail MySQL schema requires the transactional InnoDB storage engine.");
        }
        if (!isGeneratedIdColumn(
                contract.idDataType(), contract.idNullable(), contract.idExtra())) {
            throw new SQLException(
                    "EventTrail MySQL schema requires an auto-incrementing integer id primary key.");
        }
        if (!isExactServerIdColumn(readServerIdColumn(connection))) {
            throw new SQLException(
                    "EventTrail MySQL schema requires an exact server_id column in its server list.");
        }
    }

    /** Own check MINOR-2: the dictionary's thing_key must be utf8mb4_0900_bin (NO PAD); anything else is refused. */
    @Override
    protected void validateThingKeyCollation(Connection connection, String schema, String table) throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(THING_KEY_COLLATION_SQL)) {
            statement.setString(1, table);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail MySQL searchable-name column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail MySQL searchable-name column metadata is ambiguous.");
                }
            }
        }
        if (!isExactThingKeyCollation(collation)) {
            throw new SQLException(thingKeyCollationMessage(table, collation, THING_KEY_COLLATION));
        }
    }

    static boolean isExactThingKeyCollation(String collation) {
        return THING_KEY_COLLATION.equalsIgnoreCase(collation);
    }

    /**
     * Advisor condition C2: the dictionary's server_id must be utf8mb4_0900_bin (NO PAD), like the six list columns;
     * anything else (the utf8mb4_bin of the builds before C2 included) is refused, never changed. Read-only.
     */
    @Override
    protected void validateThingNameServerCollation(Connection connection, String schema, String table)
            throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(LIST_COLUMN_COLLATION_SQL)) {
            statement.setString(1, table);
            statement.setString(2, "server_id");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail MySQL searchable-name server column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail MySQL searchable-name server column metadata is ambiguous.");
                }
            }
        }
        if (!isExactThingKeyCollation(collation)) {
            throw new SQLException(thingNameServerCollationMessage(table, collation, THING_KEY_COLLATION));
        }
    }

    private static MySqlTableContract readTableContract(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(TABLE_CONTRACT_SQL)) {
            statement.setString(1, "eventtrail_logs");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException(
                            "EventTrail MySQL table metadata is unavailable.");
                }
                MySqlTableContract contract = new MySqlTableContract(
                        result.getString("ENGINE"),
                        result.getString("DATA_TYPE"),
                        result.getString("IS_NULLABLE"),
                        result.getString("EXTRA"));
                if (result.next()) {
                    throw new SQLException(
                            "EventTrail MySQL table metadata is ambiguous.");
                }
                return contract;
            }
        }
    }

    static boolean isTransactionalEngine(String engine) {
        return "innodb".equalsIgnoreCase(engine);
    }

    static boolean isGeneratedIdColumn(String dataType, String nullable, String extra) {
        if (dataType == null || nullable == null || extra == null) return false;
        String normalizedType = dataType.toLowerCase(Locale.ROOT);
        boolean integerType = switch (normalizedType) {
            case "tinyint", "smallint", "mediumint", "int", "integer", "bigint" -> true;
            default -> false;
        };
        return integerType
                && "NO".equalsIgnoreCase(nullable)
                && extra.toLowerCase(Locale.ROOT).contains("auto_increment");
    }

    private static ServerIdColumn readServerIdColumn(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SERVER_ID_METADATA_SQL)) {
            // DB size A: the server id is kept once, in the server list.
            statement.setString(1, "eventtrail_servers");
            statement.setString(2, "server_id");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail MySQL server_id column metadata is unavailable.");
                }
                ServerIdColumn column = new ServerIdColumn(
                        result.getString("DATA_TYPE"),
                        result.getString("CHARACTER_SET_NAME"),
                        result.getString("COLLATION_NAME"),
                        result.getLong("CHARACTER_MAXIMUM_LENGTH"),
                        result.getString("IS_NULLABLE"));
                if (result.next()) {
                    throw new SQLException("EventTrail MySQL server_id column metadata is ambiguous.");
                }
                return column;
            }
        }
    }

    static boolean isExactServerIdColumn(
            String dataType, String characterSet, String collation, long maximumLength, String nullable) {
        return isExactServerIdColumn(
                new ServerIdColumn(dataType, characterSet, collation, maximumLength, nullable));
    }

    private static boolean isExactServerIdColumn(ServerIdColumn column) {
        return "varchar".equalsIgnoreCase(column.dataType())
                && "utf8mb4".equalsIgnoreCase(column.characterSet())
                && LIST_TEXT_COLLATION.equalsIgnoreCase(column.collation())
                && column.maximumLength() == EventTrailConfig.MAX_EXTERNAL_SERVER_ID_LENGTH
                && "NO".equalsIgnoreCase(column.nullable());
    }

    private record ServerIdColumn(
            String dataType,
            String characterSet,
            String collation,
            long maximumLength,
            String nullable) {}

    private record MySqlTableContract(
            String engine,
            String idDataType,
            String idNullable,
            String idExtra) {}

    /**
     * Name-column design 3: Connector/J reports every new ID through getGeneratedKeys. The log rows go in as
     * multi-row INSERTs ({@link #multiRowLogInsert}; EventTrail still never sets rewriteBatchedStatements). For one
     * such INSERT MySQL gives the rows consecutive IDs in row order (a "simple insert", whose row count is known:
     * InnoDB reserves its auto-increment values in one step; MySQL documents gaps inside one statement only for bulk
     * inserts such as INSERT ... SELECT), and Connector/J reports them as the first ID plus auto_increment_increment
     * steps. The writer refuses the write unless the server reports exactly one row per row and the driver gives
     * exactly one ID per row; DbSuiteMySqlLogIdsTest checks the IDs against the table under the server's defaults.
     * KL-S7: Connector/J takes that step from the value it read when the connection was made, while the server uses
     * the session's value at the INSERT. So a part holds several rows only when the session's step, read in the
     * write's own transaction just before ({@link #packetLimitSql}), is exactly 1, and the driver's IDs must then be
     * one apart; otherwise every log row goes in alone, where the driver's ID is LAST_INSERT_ID.
     */
    @Override
    protected boolean logIdsFromGeneratedKeys() {
        return true;
    }

    @Override
    protected boolean multiRowLogInsert() {
        return true;
    }

    /**
     * The session's max_allowed_packet: MySQL fixes a session's value when the connection is made (the session value
     * is read-only), so this reads exactly the limit of the connection that sends the log INSERTs. With it, KL-S7: the
     * session's auto_increment_increment, which the server uses for the INSERTs that follow on this connection.
     */
    @Override
    protected String packetLimitSql() {
        return "SELECT @@SESSION.max_allowed_packet, @@SESSION.auto_increment_increment";
    }

    @Override
    protected PreparedStatement prepareLogInsert(Connection connection) throws SQLException {
        return prepareLogInsert(connection, 1);
    }

    @Override
    protected PreparedStatement prepareLogInsert(Connection connection, int rows) throws SQLException {
        return connection.prepareStatement(insertSql(rows), java.sql.Statement.RETURN_GENERATED_KEYS);
    }

    @Override
    protected void ensureSchemaIndexes(Connection connection) throws SQLException {
        ensureIndexes(connection, "eventtrail_logs", REQUIRED_INDEXES);
    }

    @Override
    protected void validateSchemaIndexes(Connection connection) throws SQLException {
        requireIndexes(connection, "eventtrail_logs", REQUIRED_INDEXES);
    }

    @Override
    protected String tableName() {
        return "eventtrail_logs";
    }

    @Override
    protected String containerAccessPhaseComparisonSql() {
        return "CAST(CONVERT(SUBSTR(COALESCE(extra_data,''),1,?) USING utf8mb4) AS BINARY)"
                + " = CAST(CONVERT(? USING utf8mb4) AS BINARY)";
    }

    @Override
    protected String asciiNeedleFoldSql(String textExpression) {
        // T31-R4. utf8mb4_bin: a Turkish database collation cannot lower 'I' to dotless i. The binary result is
        // compared byte for byte, so accents and trailing spaces count (no _ai_ci folding, no PAD SPACE).
        return "CAST(REPLACE(LOWER(REPLACE(REPLACE(CONVERT(" + textExpression + " USING utf8mb4) COLLATE utf8mb4_bin,"
                + " CHAR(0xC4B0 USING utf8mb4), 'I'), CHAR(0xE284AA USING utf8mb4), 'K')),"
                + " CHAR(0x69CC87 USING utf8mb4), 'i') AS BINARY)";
    }

    @Override
    protected String asciiTextLowerSql(String textExpression) {
        // T31-R4 fix F-A. The fold above without its REPLACEs (no-ops on pure ASCII text): the same LOWER under
        // utf8mb4_bin and the same BINARY result.
        return "CAST(LOWER(CONVERT(" + textExpression + " USING utf8mb4) COLLATE utf8mb4_bin) AS BINARY)";
    }

    @Override
    protected String searchNeedleSql() {
        return "CAST(CONVERT(? USING utf8mb4) AS BINARY)";
    }

    /**
     * Name-column design 2: a key value in the key column's own character set and collation (utf8mb4_0900_bin), so
     * the comparison uses the key index whatever the connection's character set, and is NO PAD (an explicit
     * COLLATE wins over the column's, so this must name the column's own collation).
     */
    @Override
    protected String thingKeyParameterSql() {
        return "CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_bin";
    }

    /**
     * Written for utf8mb4_bin, which compares with PAD SPACE: there a key that continues {@code lower} with a
     * character below U+0020 would sort before {@code lower} and fall outside the range. The bound sent is
     * {@code lower} without its trailing characters at or below U+0020 and without one more character: every key
     * starting with {@code lower} sorts after it under either collation. Under utf8mb4_0900_bin (NO PAD) the bound
     * is only lower than it needs to be, which is still right: the range only narrows the index scan; the LIKE
     * decides.
     */
    @Override
    protected String thingKeyRangeLowerBound(String lower) {
        return padSpaceSafeLowerBound(lower);
    }

    static String padSpaceSafeLowerBound(String lower) {
        int end = lower.length();
        while (end > 0 && lower.codePointBefore(end) <= ' ') end -= Character.charCount(lower.codePointBefore(end));
        if (end > 0) end -= Character.charCount(lower.codePointBefore(end));
        return lower.substring(0, end);
    }

    @Override
    protected String nonAsciiTextSql(String textExpression) {
        return "LENGTH(CONVERT(" + textExpression + " USING utf8mb4)) <> CHAR_LENGTH(CONVERT(" + textExpression
                + " USING utf8mb4))";
    }

    @Override
    protected String exactNameLikeSql(String textExpression) {
        // Lane xn r2 (review-01 MINOR-1). Byte for byte, like the other MySQL text comparisons above: the
        // column's character set and collation no longer matter (extra_data declares neither), so an _ai_ci or
        // latin1 database can neither lose a candidate nor fail with "Illegal mix of collations" for a typed name
        // outside Latin-1; and it is case-sensitive, so it returns fewer false candidates for the Java check.
        return "CAST(CONVERT(" + textExpression + " USING utf8mb4) AS BINARY) LIKE "
                + searchNeedleSql() + " ESCAPE '!'";
    }

    @Override
    protected boolean usesServerIdColumn() {
        return true;
    }

    @Override
    public String getBackendName() {
        return "MySQL";
    }

    @Override
    public StorageMaintenanceSnapshot maintenanceSnapshot() {
        return StorageMaintenanceSnapshot.external(StorageMaintenanceSnapshot.Backend.MYSQL);
    }
}
