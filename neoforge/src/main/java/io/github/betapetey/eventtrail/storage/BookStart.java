package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.Database;
import io.github.betapetey.eventtrail.storage.BookTables.SqliteObject;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Makes the log, finds it in order, or refuses the database. It never converts, completes or repairs one.
 * Blocks while it works, so don't call it on the server thread. It opens and closes no connection by itself.
 */
public final class BookStart {
    /** What other parts do during the start with SQLite, in this order. */
    public interface SqliteSteps {
        /** Takes the lock of {@code eventtrail.db}. False if another server has it. */
        boolean lock() throws IOException;

        /** Opens the first connection: a plain one, without WAL and without any other setting that's kept in the file. */
        Connection open() throws SQLException;

        /** The log can be used. WAL, the waiting room and everything after them belong here and nowhere earlier. */
        void ready(Connection first) throws SQLException;
    }

    /**
     * The check of another part for a journal that lies beside the file. SQLite would play it into the file on opening, so it's
     * asked before the first connection. Journals that a start of ours leaves when it's killed have to pass.
     */
    @FunctionalInterface
    public interface JournalCheck {
        /** Answers with its message if the file must not be opened. It never opens the file with SQLite and never touches a lock file. */
        Optional<String> refusal(Path file) throws IOException;
    }

    /** The safety check of another part. It only reads, and answers with its message if this database must not be used. */
    @FunctionalInterface
    public interface SafetyCheck {
        Optional<String> refusal(Connection connection) throws SQLException;
    }

    private static final int TRIES = 20;
    private static final long PAUSE_MS = 50;
    private static final int SQLITE_BUSY = 5;
    private static final int SQLITE_LOCKED = 6;
    /** Free space can be given back to the disk only with this size. */
    private static final int PAGE_SIZE = 4096;

    /** One name per database of the MySQL server, at most 64 characters. NULL if no database is chosen. */
    static final String MYSQL_LOCK_NAME = "SELECT CONCAT('eventtrail_book_', LEFT(SHA2(DATABASE(), 256), 40))";
    static final String MYSQL_LOCK = "SELECT GET_LOCK(?, CAST(? AS SIGNED))";
    static final String MYSQL_UNLOCK = "SELECT RELEASE_LOCK(?)";
    static final String POSTGRESQL_LOCK = "SELECT pg_advisory_xact_lock(" + 0x4554_4C42_7374_6172L + ")";
    private static final String POSTGRESQL_WAITED_TOO_LONG = "55P03";

    private BookStart() {}

    /**
     * The whole start with SQLite. If the result isn't ready, the caller closes its connection before anybody tries again, and
     * gives the lock back after that.
     */
    public static StartResult sqliteInOrder(Path file, JournalCheck journal, SqliteSteps steps) {
        try {
            if (!steps.lock()) {
                return StartResult.busy();
            }
            Optional<StartResult> refusal = firstLook(file);
            if (refusal.isPresent()) {
                return refusal.get();
            }
            Optional<String> leftover = journal.refusal(file); // after the look, so that an old log is called an old log
            if (leftover.isPresent()) {
                return StartResult.unsafeJournal(leftover.get());
            }
            Connection first = steps.open();
            StartResult result = sqlite(first);
            if (result.ready()) {
                steps.ready(first);
            }
            return result;
        } catch (IOException error) {
            return StartResult.unreadableFile();
        } catch (SQLException | RuntimeException error) {
            return StartResult.error(error);
        }
    }

    /**
     * Looks at the file without SQLite. An answer means: refused, open nothing.
     *
     * <p>Only call it while this process has no connection to the file, so never again after the first one was opened.
     */
    public static Optional<StartResult> firstLook(Path file) {
        try {
            return switch (SqliteFileHead.look(file)) {
                case NEW, OURS -> Optional.empty();
                case OLDER -> Optional.of(StartResult.older(Database.SQLITE));
                case NEWER -> Optional.of(StartResult.newer(Database.SQLITE));
                case NOT_OURS -> Optional.of(StartResult.notOurs());
            };
        } catch (IOException error) {
            return Optional.of(StartResult.unreadableFile());
        }
    }

    /**
     * Goes on where {@link #firstLook} found nothing to refuse, on the first and only connection to the file.
     *
     * <p>From here on, only what the connection sees counts. SQLite may have taken back, on opening, what the first look saw.
     */
    public static StartResult sqlite(Connection connection) {
        try {
            connection.setAutoCommit(true); // the transactions here are begun and ended in words
            String library = connection.getMetaData().getDatabaseProductVersion();
            if (tooOld(library)) {
                return StartResult.unsuitable("the SQLite library in use is " + Difference.plain(library) + ", and EventTrail needs "
                    + SqliteLibrary.OLDEST + " or newer. Another mod may have brought the old one", "Update that mod, or let EventTrail use MySQL or PostgreSQL.");
            }
            Sql.run(connection, SqliteContent.CAREFUL_SETTING);
            for (int attempt = 1; ; attempt++) {
                try {
                    return sqliteOnce(connection);
                } catch (SQLException error) {
                    int code = error.getErrorCode() & 0xFF; // the rest of the number only says more about the same thing
                    if (code != SQLITE_BUSY && code != SQLITE_LOCKED) {
                        throw error;
                    }
                    if (attempt == TRIES || !pause()) {
                        return StartResult.busy();
                    }
                }
            }
        } catch (SQLException | RuntimeException error) {
            return StartResult.error(error);
        }
    }

    static boolean tooOld(String library) {
        return SqliteLibrary.olderThan(library, SqliteLibrary.OLDEST);
    }

    private static StartResult sqliteOnce(Connection connection) throws SQLException {
        // Asked outside a transaction: one that writes would already settle how a new file is laid out.
        if (SqliteContent.read(connection).isEmpty() && carries(connection, 0, 0)) {
            markNewFile(connection);
        }
        Sql.run(connection, "BEGIN IMMEDIATE");
        boolean ended = false;
        try {
            StartResult result = checkOrMake(connection);
            Sql.run(connection, result.outcome() == StartResult.Outcome.MADE_NEW ? "COMMIT" : "ROLLBACK");
            ended = true;
            return result;
        } finally {
            if (!ended) {
                rollBack(connection);
            }
        }
    }

    /**
     * Puts our numbers into the new file in one transaction, before anything else. Without them, a crash in the next steps
     * would leave a file that looks like an old one.
     *
     * <p>The order matters. Alone, the auto_vacuum setting already writes a file, still without our numbers. And after
     * BEGIN IMMEDIATE it comes too late: the first page exists by then, and it stays off for good.
     */
    private static void markNewFile(Connection connection) throws SQLException {
        if ("wal".equalsIgnoreCase(Sql.text(connection, "PRAGMA journal_mode"))) {
            throw new IllegalStateException("The start needs a connection without WAL");
        }
        Sql.run(connection, "PRAGMA page_size=" + PAGE_SIZE);
        Sql.run(connection, "BEGIN");
        boolean ended = false;
        try {
            Sql.run(connection, "PRAGMA auto_vacuum=INCREMENTAL"); // from here on, nobody else can write
            if (SqliteContent.read(connection).isEmpty() && carries(connection, 0, 0)) {
                if (Sql.number(connection, "PRAGMA auto_vacuum") != 2 || Sql.number(connection, "PRAGMA page_size") != PAGE_SIZE) {
                    throw new IllegalStateException("SQLite didn't take the settings for a new file");
                }
                Sql.run(connection, "PRAGMA application_id=" + BookTables.SQLITE_APPLICATION_ID);
                Sql.run(connection, "PRAGMA user_version=" + BookTables.LAYOUT);
                Sql.run(connection, "COMMIT");
                ended = true;
            }
        } finally {
            if (!ended) {
                rollBack(connection);
            }
        }
    }

    private static StartResult checkOrMake(Connection connection) throws SQLException {
        List<SqliteObject> found = SqliteContent.read(connection);
        if (!found.isEmpty()) {
            Optional<Difference> difference = SqliteContent.difference(found);
            if (difference.isPresent()) {
                return StartResult.differs(difference.get(), Database.SQLITE);
            }
        }
        // Never build in a file without our numbers, and never go on in one: the next start would take it for an old log.
        if (!carries(connection, BookTables.SQLITE_APPLICATION_ID, BookTables.LAYOUT)) {
            return StartResult.differs(Difference.changed("the numbers at the beginning of the file aren't EventTrail's"), Database.SQLITE);
        }
        if (!found.isEmpty()) {
            if (Sql.number(connection, VersionMarker.NOT_NUMBERS_ON_SQLITE) != 0) {
                return StartResult.differs(Difference.changed("its version isn't a number"), Database.SQLITE);
            }
            StartResult version = judgeVersions(VersionMarker.readVersions(connection), Database.SQLITE);
            return version != null ? version : StartResult.alreadyOurs(List.of());
        }
        for (String statement : BookTables.createStatements(Database.SQLITE)) {
            Sql.run(connection, statement);
        }
        if (SqliteContent.difference(connection).isPresent()) {
            throw new IllegalStateException("The new tables aren't as they should be");
        }
        VersionMarker.writeVersions(connection);
        return StartResult.madeNew();
    }

    private static boolean carries(Connection connection, int applicationId, int version) throws SQLException {
        return Sql.number(connection, "PRAGMA application_id") == applicationId && Sql.number(connection, "PRAGMA user_version") == version;
    }

    /**
     * The whole start with MySQL or PostgreSQL, on the schema that the connection uses. The caller closes the connection.
     *
     * @param safety is asked before anything else
     * @param oldNames the tables of older versions; a single one is enough to refuse
     * @param wait how long another server's start may keep this one waiting
     */
    public static StartResult shared(Database database, Connection connection, SafetyCheck safety, Set<String> oldNames, Duration wait) {
        try {
            connection.setAutoCommit(true);
            Optional<String> refusal = safety.refusal(connection);
            if (refusal.isPresent()) {
                return StartResult.unsafe(refusal.get());
            }
            return switch (database) {
                case MYSQL -> mysql(connection, oldNames, wait);
                case POSTGRESQL -> postgresql(connection, oldNames, wait);
                case SQLITE -> throw new IllegalArgumentException("SQLite has a start of its own");
            };
        } catch (SQLException error) {
            return POSTGRESQL_WAITED_TOO_LONG.equals(error.getSQLState()) ? StartResult.busy() : StartResult.error(error);
        } catch (RuntimeException error) {
            return StartResult.error(error);
        }
    }

    private static StartResult mysql(Connection connection, Set<String> oldNames, Duration wait) throws SQLException {
        String lock = Sql.text(connection, MYSQL_LOCK_NAME);
        if (lock == null) {
            return StartResult.unsuitable("no database is chosen", "Write its name into the address in EventTrail's settings.");
        }
        if (Sql.number(connection, MYSQL_LOCK, lock, Long.toString(Math.max(1, wait.toSeconds()))) != 1) {
            return StartResult.busy();
        }
        try {
            StartResult known = judge(connection, Database.MYSQL, oldNames);
            return known != null ? known : makeOnMysql(connection);
        } finally {
            try {
                Sql.text(connection, MYSQL_UNLOCK, lock);
            } catch (SQLException ignored) {
                // Then the connection is gone, and MySQL has taken the lock back with it.
            }
        }
    }

    private static StartResult makeOnMysql(Connection connection) throws SQLException {
        boolean something = false;
        try {
            for (String statement : BookTables.createStatements(Database.MYSQL)) {
                Sql.run(connection, statement);
                something = true;
            }
            Optional<Difference> difference = SharedCatalog.compareAll(connection, Database.MYSQL).difference();
            if (difference.isPresent()) {
                return StartResult.halfMade(difference.get().words());
            }
            VersionMarker.writeVersions(connection);
            return StartResult.madeNew();
        } catch (SQLException error) {
            boolean connectionLost = error.getSQLState() == null || error.getSQLState().startsWith("08");
            if (something || connectionLost) {
                return StartResult.halfMade(StartResult.cause(error));
            }
            throw error; // the very first table was refused: nothing was made
        }
    }

    private static StartResult postgresql(Connection connection, Set<String> oldNames, Duration wait) throws SQLException {
        connection.setAutoCommit(false);
        boolean committed = false;
        try {
            // Under a stricter level, the start would go on with the view from before it waited for the lock.
            Sql.run(connection, "SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
            Sql.run(connection, "SET LOCAL lock_timeout = '" + Math.max(1, wait.toMillis()) + "ms'");
            Sql.run(connection, POSTGRESQL_LOCK);
            List<String> schema = Sql.rows(connection, SharedCatalog.POSTGRESQL_SCHEMA).get(0);
            StartResult elsewhere = logInAnotherSchema(connection, schema.get(0), oldNames);
            if (elsewhere != null) {
                return elsewhere;
            }
            if (schema.get(0) == null) {
                return StartResult.unsuitable("the database user has no schema to work in", "Make one, and let the user work in it.");
            }
            // From here on, a name means this schema and no other, even if somebody makes a new schema meanwhile. Temporary
            // tables would come first if they weren't named.
            String path = "search_path TO " + schema.get(1) + ", pg_temp";
            Sql.run(connection, "SET LOCAL " + path);
            StartResult known = judge(connection, Database.POSTGRESQL, oldNames);
            if (known != null) {
                return known.ready() ? known.forConnections("SET " + path) : known;
            }
            for (String statement : BookTables.createStatements(Database.POSTGRESQL)) {
                Sql.run(connection, statement);
            }
            if (SharedCatalog.compareAll(connection, Database.POSTGRESQL).difference().isPresent()) {
                throw new IllegalStateException("The new tables aren't as they should be");
            }
            VersionMarker.writeVersions(connection);
            connection.commit();
            committed = true;
            return StartResult.madeNew().forConnections("SET " + path);
        } finally {
            try {
                if (!committed) {
                    connection.rollback();
                }
                connection.setAutoCommit(true);
            } catch (SQLException ignored) {
                // Then the connection is gone, and PostgreSQL takes back by itself whatever wasn't committed.
            }
        }
    }

    /**
     * On PostgreSQL, a user can suddenly work in another schema first, for example because one with the user's own name was made
     * or "public" was taken out of the search path. A new log there would be empty and hide the old one. So every schema of the
     * database is looked at. Null means: that's not so.
     *
     * @param first null if the user has no schema to work in
     */
    private static StartResult logInAnotherSchema(Connection connection, String first, Set<String> oldNames) throws SQLException {
        Set<String> names = new HashSet<>(oldNames);
        names.addAll(BookTables.tableNames(Database.POSTGRESQL));
        List<List<String>> found = Sql.rows(connection, SharedCatalog.POSTGRESQL_ALL_SCHEMAS).stream()
            // Elsewhere, a view or the like with one of our names is somebody's own work and no log.
            .filter(table -> names.contains(table.get(1)) && (table.get(0).equals(first) || table.get(2).equals("ordinary"))).toList();
        if (found.isEmpty() || found.stream().anyMatch(table -> table.get(0).equals(first))) {
            return null; // what's in the first schema is judged as always
        }
        Map<String, Boolean> logs = new LinkedHashMap<>(); // every schema with a log, and whether that one is old
        for (List<String> table : found) {
            logs.merge(table.get(0), oldNames.contains(table.get(1)), Boolean::logicalOr);
        }
        return StartResult.inAnotherSchema(logs, first);
    }

    /** What the database is, only by reading. Null means: nothing of ours and nothing old is there, so the log can be made. */
    private static StartResult judge(Connection connection, Database database, Set<String> oldNames) throws SQLException {
        Set<String> present = SharedCatalog.tableNames(connection, database);
        if (present.stream().anyMatch(oldNames::contains)) {
            return StartResult.older(database);
        }
        Optional<StartResult> unsuitable = SharedCatalog.unsuitable(connection, database);
        if (unsuitable.isPresent()) {
            return unsuitable.get();
        }
        if (BookTables.tableNames(database).stream().noneMatch(present::contains)) {
            return null;
        }
        if (!present.contains(VersionMarker.TABLE)) {
            return StartResult.differs(Difference.missing("the table " + VersionMarker.TABLE + " is missing"), database);
        }
        if (!SharedCatalog.fieldNames(connection, database, VersionMarker.TABLE).containsAll(VersionMarker.FIELDS)) {
            return StartResult.differs(Difference.changed("the table " + VersionMarker.TABLE + " has other fields"), database);
        }
        // The versions first: a newer layout would otherwise look like a damaged one.
        StartResult version = judgeVersions(VersionMarker.readVersions(connection), database);
        if (version != null) {
            return version;
        }
        SharedCatalog.Findings findings = SharedCatalog.compareAll(connection, database);
        if (findings.difference().isPresent()) {
            return StartResult.differs(findings.difference().get(), database);
        }
        Optional<StartResult> counters = database == Database.POSTGRESQL ? SharedCatalog.refuseCounters(connection) : Optional.empty();
        return counters.orElseGet(() -> StartResult.alreadyOurs(findings.notices()));
    }

    /** Null if both versions are the ones we know. */
    static StartResult judgeVersions(Map<String, Long> versions, Database database) {
        Long layout = versions.get(VersionMarker.LAYOUT_ROW);
        Long rules = versions.get(VersionMarker.SEARCH_RULES_ROW);
        if (layout != null && (layout == 1 || layout == 2)) {
            return StartResult.older(database);
        }
        if ((layout != null && layout > BookTables.LAYOUT) || (rules != null && rules > BookTables.SEARCH_RULES)) {
            return StartResult.newer(database);
        }
        if (layout == null || rules == null) {
            return StartResult.differs(Difference.missing("its version is missing"), database);
        }
        if (layout != BookTables.LAYOUT || rules != BookTables.SEARCH_RULES) {
            return StartResult.differs(Difference.changed("its version is one that never was"), database);
        }
        return null;
    }

    private static void rollBack(Connection connection) {
        try {
            Sql.run(connection, "ROLLBACK");
        } catch (SQLException ignored) {
            // SQLite has already ended the transaction by itself, or the connection is gone and it ends with it.
        }
    }

    private static boolean pause() {
        try {
            Thread.sleep(PAUSE_MS);
            return true;
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
