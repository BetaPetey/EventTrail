package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ProductionAuditPayloadCodec;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** PostgreSQL backend. */
public final class PostgreSqlStorage extends AbstractJdbcStorage {
    static final String STRICT_SAN_HOSTNAME_VERIFIER =
            "io.github.betapetey.eventtrail.jdbc.tls.EventTrailStrictSanHostnameVerifier";
    private final String host;
    private final int port;
    private final String database;
    private final String username;
    private final String password;
    private final boolean ssl;
    private final String sslCaFile;

    public PostgreSqlStorage(String serverId, String host, int port, String database, String username, String password, boolean ssl) {
        this(serverId, host, port, database, username, password, ssl, null);
    }

    public PostgreSqlStorage(
            String serverId,
            String host,
            int port,
            String database,
            String username,
            String password,
            boolean ssl,
            String sslCaFile) {
        super(serverId, ProductionAuditPayloadCodec.instance());
        this.host = host;
        this.port = port;
        this.database = database;
        this.username = username;
        this.password = password;
        this.ssl = ssl;
        this.sslCaFile = sslCaFile == null || sslCaFile.isBlank() ? null : sslCaFile;
        if (!ssl && this.sslCaFile != null) {
            throw new IllegalArgumentException("A PostgreSQL CA file requires TLS");
        }
    }

    @Override
    protected HikariConfig createPoolConfig() {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("PostgreSQL JDBC driver is missing from the EventTrail JAR", e);
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl(host, port));
        config.setDriverClassName("org.postgresql.Driver");
        config.setUsername(username);
        config.setPassword(password);
        config.addDataSourceProperty("PGDBNAME", database);
        configureTransportSecurity(config, ssl, sslCaFile);
        config.addDataSourceProperty("connectTimeout", configuredConnectTimeoutSeconds());
        config.addDataSourceProperty("socketTimeout", configuredSocketTimeoutSeconds());
        return config;
    }

    /** Longer than on MySQL, and still clearly shorter than the driver waits for an answer. */
    @Override
    protected java.time.Duration startWait() {
        return java.time.Duration.ofMillis(JdbcTimeouts.longestStartWaitMillis(
                EventTrailConfig.CONNECTION_TIMEOUT_MS.get(), EventTrailConfig.QUERY_TIMEOUT_SECONDS.get()));
    }

    static int configuredConnectTimeoutSeconds() {
        return JdbcTimeouts.connectTimeoutSeconds(EventTrailConfig.CONNECTION_TIMEOUT_MS.get());
    }

    static int configuredSocketTimeoutSeconds() {
        return JdbcTimeouts.socketTimeoutSeconds(
                EventTrailConfig.CONNECTION_TIMEOUT_MS.get(),
                EventTrailConfig.QUERY_TIMEOUT_SECONDS.get());
    }

    static String jdbcUrl(String host, int port) {
        return "jdbc:postgresql://" + JdbcUrlSupport.hostForUrl(host) + ":" + port + "/";
    }

    static void configureTransportSecurity(HikariConfig config, boolean ssl, String sslCaFile) {
        if (!ssl && sslCaFile != null && !sslCaFile.isBlank()) {
            throw new IllegalArgumentException("A PostgreSQL CA file requires TLS");
        }
        config.addDataSourceProperty("sslmode", ssl ? "verify-full" : "disable");
        if (sslCaFile != null && !sslCaFile.isBlank()) {
            config.addDataSourceProperty("sslrootcert", sslCaFile);
        }
        if (ssl) {
            config.addDataSourceProperty("sslhostnameverifier", STRICT_SAN_HOSTNAME_VERIFIER);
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
                ON CONFLICT (component) DO UPDATE SET
                    version = GREATEST(eventtrail_schema_version.version, EXCLUDED.version),
                    updated_at = CASE
                        WHEN EXCLUDED.version > eventtrail_schema_version.version THEN EXCLUDED.updated_at
                        ELSE eventtrail_schema_version.updated_at
                    END
                """;
    }

    // ---- writer-spool design-02 6.4 (M-2): transaction-scoped, so nothing to restore ----
    @Override
    protected int spoolBackendCode() {
        return DiskSpool.BACKEND_POSTGRESQL;
    }

    @Override
    protected void spoolApplySessionLimit(Connection connection) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL idle_in_transaction_session_timeout = '60s'");
        }
    }

    @Override
    protected void spoolApplyInitLockBound(Connection connection) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL lock_timeout = '2s'");
        }
    }

    /** MAJOR-4 (r2): the advance waits at most 2 s for the position row's lock (this transaction only). */
    @Override
    protected void spoolApplyAdvanceLockBound(Connection connection) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL lock_timeout = '2s'");
        }
    }

    /** MAJOR-4 (r2): back to the session's value right after the advance, so the row INSERT is unchanged. */
    @Override
    protected boolean spoolEndAdvanceLockBound(Connection connection) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL lock_timeout = DEFAULT");
        }
        return true;
    }

    /**
     * Name-column design 3: the log rows go in as one batch; with the column name given, pgjdbc adds
     * {@code RETURNING} with that name and getGeneratedKeys gives every new ID in row order.
     */
    @Override
    protected boolean logIdsFromGeneratedKeys() {
        return true;
    }

    @Override
    protected PreparedStatement prepareLogInsert(Connection connection) throws SQLException {
        return connection.prepareStatement(insertSql(), new String[]{BookTables.ENTRY_NO});
    }

    static final String PSQL_EXCEPTION = "org.postgresql.util.PSQLException";

    /**
     * pg9592: true only when a link of the failure chain (causes and next exceptions) is pgjdbc's PSQLException
     * holding the server's own error message, whose server SQLState is exactly 57P01 (admin_shutdown) or 57P02
     * (crash_shutdown) at severity exactly FATAL: the server ended this session, so its COMMIT can no longer land
     * later. PANIC is refused for both states: a crash can leave a durable commit briefly invisible, so a lookup could
     * read "absent" before it shows. A state without server metadata, a driver-made 08006 or EOF, any other state,
     * any other severity (PANIC, ERROR, WARNING, or one the server localized) give false and keep the landed outcome.
     * No message text is read. Reflective, as
     * {@link JdbcShutdownDiagnostics} reads pgjdbc's server message, so no pgjdbc type is linked here.
     */
    @Override
    protected boolean commitFailureEndedSession(SQLException failure) {
        for (Throwable current : EventTrailDiagnostics.failureChain(failure)) {
            if (serverEndedSession(current)) return true;
        }
        return false;
    }

    static boolean serverEndedSession(Throwable current) {
        if (current == null || !current.getClass().getName().equals(PSQL_EXCEPTION)) return false;
        try {
            Object server = current.getClass().getMethod("getServerErrorMessage").invoke(current);
            if (server == null) return false;
            Object state = server.getClass().getMethod("getSQLState").invoke(server);
            Object severity = server.getClass().getMethod("getSeverity").invoke(server);
            return ("57P01".equals(state) || "57P02".equals(state)) && "FATAL".equals(severity);
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * pg9592 MF-1: each lookup count also reads {@code pg_is_in_recovery()} in the same statement, so it is read on
     * the node that answered. A read-routing proxy (pgpool-II load balancing, for example) can send the auto-commit
     * lookup to a lagging standby that counts none of a commit the primary holds; true, NULL or an error there is no
     * proof, so the unit parks and is never resent.
     */
    @Override
    protected String lookupRecoveryExpression() {
        return "pg_is_in_recovery()";
    }

    @Override
    protected BookTables.Database database() {
        return BookTables.Database.POSTGRESQL;
    }

    @Override
    protected String containerAccessPhaseComparisonSql() {
        return "SUBSTR(COALESCE(" + EntrySql.DETAILS + ",''),1,?) COLLATE \"C\" = ? COLLATE \"C\"";
    }

    @Override
    protected String asciiNeedleFoldSql(String textExpression) {
        // T31-R4. lower() under "C" folds ASCII letters only, whatever the database locale (a tr_TR locale
        // would lower 'I' to dotless i); the comparison is byte for byte.
        return "replace(lower(replace(replace(" + textExpression + ", chr(304), 'I'), chr(8490), 'K') COLLATE \"C\"),"
                + " 'i' || chr(775), 'i') COLLATE \"C\"";
    }

    @Override
    protected String asciiTextLowerSql(String textExpression) {
        // T31-R4 fix F-A. The fold above without its replacements (no-ops on pure ASCII text): the same lower()
        // under "C" and the same "C" collation for the comparison.
        return "lower(" + textExpression + " COLLATE \"C\") COLLATE \"C\"";
    }

    @Override
    protected String nonAsciiTextSql(String textExpression) {
        return "octet_length(" + textExpression + ") <> char_length(" + textExpression + ")";
    }

    @Override
    protected String searchSelfTestTextSql() {
        return "CAST(? AS text)";
    }

    @Override
    public String getBackendName() {
        return "PostgreSQL";
    }

    @Override
    public StorageMaintenanceSnapshot maintenanceSnapshot() {
        return StorageMaintenanceSnapshot.external(StorageMaintenanceSnapshot.Backend.POSTGRESQL);
    }
}
