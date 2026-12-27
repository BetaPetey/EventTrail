package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.Database;
import io.github.betapetey.eventtrail.storage.BookTables.SqliteObject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The small table that says what this database is. Its name, fields and types never change: that's how an older EventTrail
 * notices that a log is newer and leaves it alone. Other parts keep rows of their own in it; they're none of our business here.
 */
public final class VersionMarker {
    public static final String TABLE = "eventtrail_schema_version";
    public static final String COMPONENT = "component";
    public static final String VERSION = "version";
    /** Milliseconds since 1970. Only for people who look into the database. */
    public static final String UPDATED_AT = "updated_at";
    static final List<String> FIELDS = List.of(COMPONENT, VERSION, UPDATED_AT);

    /** The row with the version of the tables. */
    static final String LAYOUT_ROW = "layout";
    /** The row with the version of the rules by which terms are worked out. */
    static final String SEARCH_RULES_ROW = "search_rules";

    /** SQLite doesn't hold a field to its type, so a version could be a text there. This is asked before one is read as a number. */
    static final String NOT_NUMBERS_ON_SQLITE = "SELECT COUNT(*) FROM " + TABLE + " WHERE " + COMPONENT + " IN ('" + LAYOUT_ROW + "', '"
        + SEARCH_RULES_ROW + "') AND typeof(" + VERSION + ") <> 'integer'";

    private static final String CREATE = "CREATE TABLE " + TABLE + " (" + COMPONENT + " VARCHAR(64) PRIMARY KEY, "
        + VERSION + " INTEGER NOT NULL, " + UPDATED_AT + " BIGINT NOT NULL)";

    private VersionMarker() {}

    static String createStatement(Database database) {
        return database == Database.MYSQL ? CREATE + BookTables.MYSQL_ENDING : CREATE;
    }

    /** As in {@link BookTables#describe}, for MySQL and PostgreSQL. */
    static SharedCatalog.Shape describe(Database database) {
        boolean mysql = database == Database.MYSQL;
        return new SharedCatalog.Shape(
            List.of(
                SharedCatalog.goodTable(database),
                // On PostgreSQL its text keeps the database's own rule. Two texts are equal there only if all bytes are.
                SharedCatalog.fieldLine(COMPONENT, mysql ? "varchar(64)" : "character varying(64)", false, "",
                    mysql ? BookTables.MYSQL_RULE : "default"),
                SharedCatalog.fieldLine(VERSION, mysql ? "int" : "integer", false, "", null),
                SharedCatalog.fieldLine(UPDATED_AT, "bigint", false, "", null)),
            List.of(new SharedCatalog.IndexShape(mysql ? "PRIMARY" : TABLE + "_pkey", true, true, List.of(COMPONENT), "")));
    }

    /** The table, and the index that SQLite makes by itself for a key that isn't a whole number. */
    static List<SqliteObject> sqliteObjects() {
        return List.of(
            new SqliteObject("table", TABLE, TABLE, createStatement(Database.SQLITE)),
            new SqliteObject("index", "sqlite_autoindex_" + TABLE + "_1", TABLE, null));
    }

    /** Our two versions, as far as they're there. */
    static Map<String, Long> readVersions(Connection connection) throws SQLException {
        Map<String, Long> versions = new HashMap<>();
        for (List<String> row : Sql.rows(connection, "SELECT " + COMPONENT + ", " + VERSION + " FROM " + TABLE
            + " WHERE " + COMPONENT + " IN (?, ?)", LAYOUT_ROW, SEARCH_RULES_ROW)) {
            versions.put(row.get(0), Long.valueOf(row.get(1)));
        }
        return versions;
    }

    /** Both in one statement, so that on MySQL no start can end between them. */
    static void writeVersions(Connection connection) throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + TABLE
            + " (" + COMPONENT + ", " + VERSION + ", " + UPDATED_AT + ") VALUES (?, ?, ?), (?, ?, ?)")) {
            statement.setString(1, LAYOUT_ROW);
            statement.setInt(2, BookTables.LAYOUT);
            statement.setLong(3, now);
            statement.setString(4, SEARCH_RULES_ROW);
            statement.setInt(5, BookTables.SEARCH_RULES);
            statement.setLong(6, now);
            statement.executeUpdate();
        }
    }
}
