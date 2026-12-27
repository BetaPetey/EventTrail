package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ProductionAuditPayloadCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.Consumer;

/** MySQL backend using the official MySQL Connector/J driver. */
public final class MySqlStorage extends AbstractJdbcStorage {
    static final String NULL_LOGGER = "com.mysql.cj.log.NullLogger";
    /**
     * For each new connection: a text that's too long is refused, never cut, whatever the server's own setting is.
     */
    static final String STRICT_MODE = "SET SESSION sql_mode = CONCAT(@@SESSION.sql_mode, ',STRICT_TRANS_TABLES')";
    private final String host;
    private final int port;
    private final String database;
    private final String username;
    private final String password;
    private final boolean ssl;
    private final String sslCaFile;
    private final Path tlsTemporaryDirectory;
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
                    Integer.toString(EventTrailConfig.CONNECTION_TIMEOUT_MS.get()));
            config.addDataSourceProperty(
                    "socketTimeout", Integer.toString(configuredSocketTimeoutMillis()));
            // The driver's own default, written out because it counts: with it, the driver asks for the strict mode, too.
            config.addDataSourceProperty("jdbcCompliantTruncation", "true");
            config.setConnectionInitSql(STRICT_MODE);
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

    static int configuredSocketTimeoutMillis() {
        return JdbcTimeouts.socketTimeoutMillis(
                EventTrailConfig.CONNECTION_TIMEOUT_MS.get(),
                EventTrailConfig.QUERY_TIMEOUT_SECONDS.get());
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

    /** A list text in the list column's own character set and collation (as {@link #thingKeyParameterSql}). */
    @Override
    protected String listTextParameterSql() {
        return "CONVERT(? USING utf8mb4) COLLATE " + BookTables.MYSQL_RULE;
    }

    /** Insert-if-absent: changes nothing on a duplicate and, unlike INSERT IGNORE, still reports every other error. */
    @Override
    protected String skipKnownSql(String numberColumn) {
        return " ON DUPLICATE KEY UPDATE " + numberColumn + " = " + numberColumn;
    }

    static boolean isTransactionalEngine(String engine) {
        return "innodb".equalsIgnoreCase(engine);
    }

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
    protected BookTables.Database database() {
        return BookTables.Database.MYSQL;
    }

    @Override
    protected String containerAccessPhaseComparisonSql() {
        return "CAST(CONVERT(SUBSTR(COALESCE(" + EntrySql.DETAILS + ",''),1,?) USING utf8mb4) AS BINARY)"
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
        return "CONVERT(? USING utf8mb4) COLLATE " + BookTables.MYSQL_RULE;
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
        // column's character set and collation don't matter, so an _ai_ci or
        // latin1 database can neither lose a candidate nor fail with "Illegal mix of collations" for a typed name
        // outside Latin-1; and it is case-sensitive, so it returns fewer false candidates for the Java check.
        return "CAST(CONVERT(" + textExpression + " USING utf8mb4) AS BINARY) LIKE "
                + searchNeedleSql() + " ESCAPE '!'";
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
