package io.github.betapetey.eventtrail.storage;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/**
 * The settings that each connection to the main SQLite database needs, because SQLite forgets them with the connection.
 *
 * <p>One object is made at the server's start and keeps what the settings file said then. A later change of the file
 * counts from the next start on.
 */
final class SqliteSettings {
    static final int WAIT_WHEN_BUSY_MILLIS = 5_000;

    /** What {@link SqliteContent#CAREFUL_SETTING} switches off. */
    private static final Setting CAREFUL = new Setting("trusted_schema", 0);

    private final List<Setting> settings;

    /** @param synchronous what {@code database.sqlite.synchronous} says: FULL (survives a power cut) or NORMAL */
    SqliteSettings(String synchronous) {
        this.settings = List.of(
                // First, because the others may already find the file busy.
                new Setting("busy_timeout", WAIT_WHEN_BUSY_MILLIS),
                new Setting("synchronous", synchronousNumber(synchronous)),
                // 2 is "in memory": a sort could otherwise put entries' texts into the system's temporary folder. The
                // command that shrinks the file counts on it, too, and measures the free memory first.
                new Setting("temp_store", 2));
    }

    /** For a new connection, before anybody else gets it. */
    void apply(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(SqliteContent.CAREFUL_SETTING);
            require(statement, CAREFUL);
            for (Setting setting : settings) {
                statement.execute("PRAGMA " + setting.name() + "=" + setting.value());
            }
        }
    }

    /** For each connection that's taken from the pool. Fails if a setting differs, so that nobody uses the connection. */
    void check(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (Setting setting : settings) require(statement, setting);
        }
    }

    private static void require(Statement statement, Setting setting) throws SQLException {
        try (ResultSet answer = statement.executeQuery("PRAGMA " + setting.name())) {
            String found = answer.next() ? answer.getString(1) : "unknown";
            if (!String.valueOf(setting.value()).equals(found)) {
                throw new SQLException("EventTrail doesn't use this connection to its SQLite file: the setting "
                        + setting.name() + " is " + found + " and has to be " + setting.value());
            }
        }
    }

    private static int synchronousNumber(String chosen) {
        return switch (chosen.toUpperCase(Locale.ROOT)) {
            case "FULL" -> 2;
            case "NORMAL" -> 1;
            default -> throw new IllegalArgumentException("database.sqlite.synchronous has to be FULL or NORMAL");
        };
    }

    private record Setting(String name, int value) {
    }
}
