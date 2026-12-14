package io.github.betapetey.eventtrail.storage;

import com.zaxxer.hikari.HikariConfig;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ProductionAuditPayloadCodec;
import io.github.betapetey.eventtrail.audit.StoredListText;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** PostgreSQL backend. */
public final class PostgreSqlStorage extends AbstractJdbcStorage {
    static final String STRICT_SAN_HOSTNAME_VERIFIER =
            "io.github.betapetey.eventtrail.jdbc.tls.EventTrailStrictSanHostnameVerifier";
    static final String SCHEMA_LOCK_SQL = "SELECT pg_advisory_xact_lock(?)";
    private static final long SCHEMA_LOCK_KEY = 0x4556545241494C31L;
    private static final String SERVER_ID_METADATA_SQL = """
            SELECT DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE
            FROM INFORMATION_SCHEMA.COLUMNS
            WHERE TABLE_CATALOG = current_database()
              AND TABLE_SCHEMA = current_schema()
              AND TABLE_NAME = ? AND COLUMN_NAME = ?
            """;
    private static final String ID_METADATA_SQL = """
            SELECT
                pg_catalog.format_type(id_attribute.atttypid, id_attribute.atttypmod)
                    AS data_type,
                id_attribute.attnotnull AS not_null,
                id_attribute.attidentity AS identity_kind,
                table_namespace.nspname AS table_schema,
                owned_sequence.sequence_schema,
                owned_sequence.sequence_name,
                owned_sequence.dependency_type,
                owned_sequence.sequence_oid,
                default_sequence.sequence_oid AS default_sequence_oid
            FROM pg_catalog.pg_class table_class
            JOIN pg_catalog.pg_namespace table_namespace
              ON table_namespace.oid = table_class.relnamespace
            JOIN pg_catalog.pg_attribute id_attribute
              ON id_attribute.attrelid = table_class.oid
             AND id_attribute.attname = 'id'
             AND id_attribute.attnum > 0
             AND NOT id_attribute.attisdropped
            LEFT JOIN LATERAL (
                SELECT
                    sequence_namespace.nspname AS sequence_schema,
                    sequence_class.relname AS sequence_name,
                    ownership.deptype AS dependency_type,
                    sequence_class.oid::BIGINT AS sequence_oid
                FROM pg_catalog.pg_depend ownership
                JOIN pg_catalog.pg_class sequence_class
                  ON sequence_class.oid = ownership.objid
                 AND sequence_class.relkind = 'S'
                JOIN pg_catalog.pg_namespace sequence_namespace
                  ON sequence_namespace.oid = sequence_class.relnamespace
                WHERE ownership.classid = 'pg_catalog.pg_class'::regclass
                  AND ownership.refclassid = 'pg_catalog.pg_class'::regclass
                  AND ownership.refobjid = table_class.oid
                  AND ownership.refobjsubid = id_attribute.attnum
                  AND ownership.deptype IN ('a', 'i')
            ) owned_sequence ON TRUE
            LEFT JOIN pg_catalog.pg_attrdef id_default
              ON id_default.adrelid = table_class.oid
             AND id_default.adnum = id_attribute.attnum
            LEFT JOIN LATERAL (
                SELECT referenced_sequence.oid::BIGINT AS sequence_oid
                FROM pg_catalog.pg_depend default_dependency
                JOIN pg_catalog.pg_class referenced_sequence
                  ON referenced_sequence.oid = default_dependency.refobjid
                 AND referenced_sequence.relkind = 'S'
                WHERE default_dependency.classid = 'pg_catalog.pg_attrdef'::regclass
                  AND default_dependency.objid = id_default.oid
                  AND default_dependency.refclassid = 'pg_catalog.pg_class'::regclass
            ) default_sequence ON TRUE
            WHERE table_namespace.nspname = current_schema()
              AND table_class.relname = ?
              AND table_class.relkind = 'r'
            """;
    /** The dictionary key column's collation name ({@code null} for none), in the given schema or the current one. */
    static final String THING_KEY_COLLATION_SQL = """
            SELECT key_collation.collname AS collation_name
            FROM pg_catalog.pg_class table_class
            JOIN pg_catalog.pg_namespace table_namespace
              ON table_namespace.oid = table_class.relnamespace
            JOIN pg_catalog.pg_attribute key_attribute
              ON key_attribute.attrelid = table_class.oid
             AND key_attribute.attname = 'thing_key'
             AND key_attribute.attnum > 0
             AND NOT key_attribute.attisdropped
            LEFT JOIN pg_catalog.pg_collation key_collation
              ON key_collation.oid = key_attribute.attcollation
            WHERE table_namespace.nspname = COALESCE(CAST(? AS TEXT), current_schema())
              AND table_class.relname = ?
              AND table_class.relkind = 'r'
            """;
    static final String THING_KEY_COLLATION = "C";
    static final String EXACT_CASE_PROBE_SQL =
            "SELECT CAST(? AS VARCHAR(64)) = CAST(? AS VARCHAR(64))";
    /** A list text column's collation name ({@code null} for none): schema, table, column. */
    static final String LIST_COLUMN_COLLATION_SQL = """
            SELECT text_collation.collname AS collation_name
            FROM pg_catalog.pg_class table_class
            JOIN pg_catalog.pg_namespace table_namespace
              ON table_namespace.oid = table_class.relnamespace
            JOIN pg_catalog.pg_attribute text_attribute
              ON text_attribute.attrelid = table_class.oid
             AND text_attribute.attnum > 0
             AND NOT text_attribute.attisdropped
            LEFT JOIN pg_catalog.pg_collation text_collation
              ON text_collation.oid = text_attribute.attcollation
            WHERE table_namespace.nspname = COALESCE(CAST(? AS TEXT), current_schema())
              AND table_class.relname = ?
              AND text_attribute.attname = ?
              AND table_class.relkind = 'r'
            """;
    /** Every list text column's collation (DB size A, Owner 1:04 AM 12-03): code point order, byte-exact. */
    static final String LIST_TEXT_COLLATION = THING_KEY_COLLATION;
    /**
     * DB size A: the log row's list ids. One player index serves both the UUID and the name lookups (a player's
     * entries are found in the player list first).
     */
    static final List<IndexSpec> REQUIRED_INDEXES = List.of(
            indexSpec("idx_eventtrail_server_time", "server_ref", "timestamp"),
            indexSpec("idx_eventtrail_server_world_time", "server_ref", "world_ref", "timestamp"),
            indexSpec("idx_eventtrail_server_pos", "server_ref", "world_ref", "pos_x", "pos_y", "pos_z"),
            indexSpec("idx_eventtrail_server_player_time", "server_ref", "player_ref", "timestamp"),
            indexSpec("idx_eventtrail_server_action_time", "server_ref", "action_ref", "timestamp"));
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

    @Override
    protected void acquireSchemaLock(Connection connection) throws SQLException {
        /*
         * PostgreSQL's CREATE TABLE IF NOT EXISTS can still race in the system
         * catalog when two sessions create the same relation simultaneously.
         * Serialize PostgreSQL's fresh catalog DDL through its first committed
         * EventTrail schema version; existing v1 schemas are then validated
         * without mutation.
         * The transaction releases the lock automatically on commit/rollback.
         */
        try (PreparedStatement statement = connection.prepareStatement(SCHEMA_LOCK_SQL)) {
            statement.setLong(1, SCHEMA_LOCK_KEY);
            statement.execute();
        }
    }

    static int configuredConnectTimeoutSeconds() {
        return JdbcTimeouts.connectTimeoutSeconds(EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get());
    }

    static int configuredSocketTimeoutSeconds() {
        return JdbcTimeouts.socketTimeoutSeconds(
                EventTrailConfig.DATABASE_CONNECTION_TIMEOUT_MS.get(),
                EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get());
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

    @Override
    protected String createIndexSql(String indexName, String table, String columns) {
        return "CREATE INDEX IF NOT EXISTS " + indexName + " ON " + table + " (" + columns + ")";
    }

    @Override
    protected String createLogTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_logs (
                    id BIGSERIAL PRIMARY KEY,
                    server_ref INTEGER NOT NULL,
                    timestamp BIGINT NOT NULL,
                    action_ref SMALLINT NOT NULL,
                    player_ref INTEGER NOT NULL,
                    world_ref INTEGER NOT NULL,
                    pos_x INTEGER NOT NULL,
                    pos_y INTEGER NOT NULL,
                    pos_z INTEGER NOT NULL,
                    block_ref INTEGER NULL,
                    extra_data TEXT NULL
                )
                """;
    }

    /**
     * DB size A: each list's exact form. Every text column is in the "C" collation ({@link #LIST_TEXT_COLLATION}:
     * code point order, byte-exact), as long as {@link StoredListText}'s caps (Owner C4 B; a longer text is stored
     * shortened and marked, never refused). A btree entry holds at most about 2704 bytes; the widest keys at 4 UTF-8
     * bytes per character are players (4 + 64x4 + 512x4 + headers, about 2330 bytes) and worlds (4 + 512x4 +
     * headers, about 2070 bytes). The block list is unique on the SHA-256 of its text, so block_state (TEXT, no
     * length limit) is in no key and holds the 1 MiB cap, which is a backstop only: the 256 KiB single-entry limit at
     * admission is reached first (own check M3).
     */
    @Override
    protected String createListTableSql(LogList list) {
        String text = " COLLATE \"" + LIST_TEXT_COLLATION + "\" NOT NULL";
        String server = "server_ref INTEGER NOT NULL, ";
        String body = switch (list) {
            case SERVER -> "server_ref SERIAL PRIMARY KEY, server_id VARCHAR(" + StoredListText.SERVER_ID_CHARS
                    + ")" + text + ", CONSTRAINT uq_eventtrail_servers UNIQUE (server_id)";
            case ACTION -> "action_ref SMALLSERIAL PRIMARY KEY, action_type VARCHAR(" + StoredListText.ACTION_CHARS
                    + ")" + text + ", CONSTRAINT uq_eventtrail_actions UNIQUE (action_type)";
            case PLAYER -> "player_ref SERIAL PRIMARY KEY, " + server + "player_uuid VARCHAR("
                    + StoredListText.PLAYER_UUID_CHARS + ")" + text
                    + ", player_name VARCHAR(" + StoredListText.PLAYER_NAME_CHARS + ")" + text
                    + ", CONSTRAINT uq_eventtrail_players UNIQUE (server_ref, player_uuid, player_name)";
            case WORLD -> "world_ref SERIAL PRIMARY KEY, " + server + "world VARCHAR(" + StoredListText.WORLD_CHARS
                    + ")" + text + ", CONSTRAINT uq_eventtrail_worlds UNIQUE (server_ref, world)";
            case BLOCK -> "block_ref SERIAL PRIMARY KEY, " + server + "block_hash BYTEA NOT NULL, block_state TEXT"
                    + text + ", CONSTRAINT uq_eventtrail_blocks UNIQUE (server_ref, block_hash)";
        };
        return "CREATE TABLE IF NOT EXISTS " + listTableName(list) + " (" + body + ")";
    }

    /** DB size A: a list text column must be in the "C" collation; anything else is refused, never changed. */
    @Override
    protected void validateListColumnCollation(Connection connection, String schema, String table, String column)
            throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(LIST_COLUMN_COLLATION_SQL)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            statement.setString(3, column);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail PostgreSQL name list column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail PostgreSQL name list column metadata is ambiguous.");
                }
            }
        }
        if (!LIST_TEXT_COLLATION.equals(collation)) {
            throw new SQLException(listCollationMessage(table, column, collation, LIST_TEXT_COLLATION));
        }
    }

    /**
     * Name-column design 3: the log rows go in as one batch; with the column name given, pgjdbc adds
     * {@code RETURNING "id"} and getGeneratedKeys gives every new ID in row order.
     */
    @Override
    protected boolean logIdsFromGeneratedKeys() {
        return true;
    }

    @Override
    protected PreparedStatement prepareLogInsert(Connection connection) throws SQLException {
        return connection.prepareStatement(insertSql(), new String[]{"id"});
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

    /**
     * The names dictionary (schema version 2, ids addendum A): {@code thing_key} in the "C" collation, so equality
     * and ranges go by code point; one ID per (server, key). Advisor condition C2: {@code server_id} is in "C" too,
     * like the six list columns, whatever the database's default collation.
     */
    @Override
    protected String createThingNameTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_thing_names (
                    name_id BIGSERIAL PRIMARY KEY,
                    server_id VARCHAR(64) COLLATE "C" NOT NULL,
                    thing_key VARCHAR(515) COLLATE "C" NOT NULL,
                    CONSTRAINT uq_eventtrail_thing_names_server_key UNIQUE (server_id, thing_key)
                )
                """;
    }

    /**
     * The per-row key table. The lookup index carries {@code log_id} as a plain last key column (an {@code INCLUDE
     * (log_id)} cannot be written through the shared index check; the index is used the same way).
     */
    @Override
    protected String createThingKeyTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS eventtrail_thing_keys (
                    log_id BIGINT NOT NULL,
                    name_id BIGINT NOT NULL,
                    timestamp BIGINT NOT NULL,
                    PRIMARY KEY (log_id, name_id)
                )
                """;
    }

    @Override
    protected void validateStorageSchemaContract(Connection connection) throws SQLException {
        validateExternalColumnContract(connection);
        PostgreSqlIdContract contract = readIdContract(connection);
        if (!isExpectedIdContract(contract)) {
            throw new SQLException(
                    "EventTrail PostgreSQL schema requires its exact BIGSERIAL id sequence contract.");
        }
        validateServerIdDefinition(connection);
        try (PreparedStatement statement = connection.prepareStatement(EXACT_CASE_PROBE_SQL)) {
            statement.setString(1, "Survival");
            statement.setString(2, "survival");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getBoolean(1)) {
                    throw new SQLException(
                            "EventTrail PostgreSQL schema requires exact-case server identity comparisons.");
                }
            }
        }
    }

    /** Own check MINOR-2: the dictionary's thing_key must be in the "C" collation (code point order). */
    @Override
    protected void validateThingKeyCollation(Connection connection, String schema, String table) throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(THING_KEY_COLLATION_SQL)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail PostgreSQL searchable-name column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail PostgreSQL searchable-name column metadata is ambiguous.");
                }
            }
        }
        if (!isExactThingKeyCollation(collation)) {
            throw new SQLException(thingKeyCollationMessage(table, collation, THING_KEY_COLLATION));
        }
    }

    static boolean isExactThingKeyCollation(String collation) {
        return THING_KEY_COLLATION.equals(collation);
    }

    /**
     * Advisor condition C2: the dictionary's server_id must be in the "C" collation, like the six list columns;
     * anything else (the database default of the builds before C2 included) is refused, never changed. Read-only.
     */
    @Override
    protected void validateThingNameServerCollation(Connection connection, String schema, String table)
            throws SQLException {
        String collation;
        try (PreparedStatement statement = connection.prepareStatement(LIST_COLUMN_COLLATION_SQL)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            statement.setString(3, "server_id");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException(
                            "EventTrail PostgreSQL searchable-name server column metadata is unavailable.");
                }
                collation = result.getString("COLLATION_NAME");
                if (result.next()) {
                    throw new SQLException("EventTrail PostgreSQL searchable-name server column metadata is ambiguous.");
                }
            }
        }
        if (!isExactThingKeyCollation(collation)) {
            throw new SQLException(thingNameServerCollationMessage(table, collation, THING_KEY_COLLATION));
        }
    }

    private static PostgreSqlIdContract readIdContract(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(ID_METADATA_SQL)) {
            statement.setString(1, "eventtrail_logs");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("EventTrail PostgreSQL id column metadata is unavailable.");
                }
                PostgreSqlIdContract contract = new PostgreSqlIdContract(
                        result.getString("DATA_TYPE"),
                        result.getBoolean("NOT_NULL"),
                        result.getString("IDENTITY_KIND"),
                        result.getString("TABLE_SCHEMA"),
                        result.getString("SEQUENCE_SCHEMA"),
                        result.getString("SEQUENCE_NAME"),
                        result.getString("DEPENDENCY_TYPE"),
                        nullableLong(result, "SEQUENCE_OID"),
                        nullableLong(result, "DEFAULT_SEQUENCE_OID"));
                if (result.next()) {
                    throw new SQLException("EventTrail PostgreSQL id column metadata is ambiguous.");
                }
                return contract;
            }
        }
    }

    private static Long nullableLong(ResultSet result, String column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : value;
    }

    static boolean isExpectedIdContract(PostgreSqlIdContract contract) {
        if (contract == null
                || !"bigint".equalsIgnoreCase(contract.dataType())
                || !contract.notNull()
                || contract.identityKind() == null
                || !contract.identityKind().isEmpty()
                || contract.tableSchema() == null
                || contract.tableSchema().isBlank()
                || !contract.tableSchema().equals(contract.sequenceSchema())
                || !"eventtrail_logs_id_seq".equals(contract.sequenceName())
                || !"a".equals(contract.dependencyType())
                || contract.sequenceOid() == null
                || contract.defaultSequenceOid() == null) {
            return false;
        }
        return contract.sequenceOid().equals(contract.defaultSequenceOid());
    }

    private static void validateServerIdDefinition(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SERVER_ID_METADATA_SQL)) {
            // DB size A: the server id is kept once, in the server list.
            statement.setString(1, "eventtrail_servers");
            statement.setString(2, "server_id");
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !isExactServerIdColumn(
                        result.getString("DATA_TYPE"),
                        result.getLong("CHARACTER_MAXIMUM_LENGTH"),
                        result.getString("IS_NULLABLE"))) {
                    throw new SQLException(
                            "EventTrail PostgreSQL schema requires server_id VARCHAR(64) NOT NULL.");
                }
                if (result.next()) {
                    throw new SQLException("EventTrail PostgreSQL server_id column metadata is ambiguous.");
                }
            }
        }
    }

    static boolean isExactServerIdColumn(String dataType, long maximumLength, String nullable) {
        return "character varying".equalsIgnoreCase(dataType)
                && maximumLength == EventTrailConfig.MAX_EXTERNAL_SERVER_ID_LENGTH
                && "NO".equalsIgnoreCase(nullable);
    }

    record PostgreSqlIdContract(
            String dataType,
            boolean notNull,
            String identityKind,
            String tableSchema,
            String sequenceSchema,
            String sequenceName,
            String dependencyType,
            Long sequenceOid,
            Long defaultSequenceOid) {}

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
        return "SUBSTR(COALESCE(extra_data,''),1,?) COLLATE \"C\" = ? COLLATE \"C\"";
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
    protected boolean usesServerIdColumn() {
        return true;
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
