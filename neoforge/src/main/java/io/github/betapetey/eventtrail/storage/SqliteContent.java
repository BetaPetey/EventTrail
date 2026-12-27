package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.SqliteObject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Compares everything that a SQLite file holds with everything that ours may hold, each definition letter for letter. */
public final class SqliteContent {
    /** Set on every connection to the file, before anything else is done with it. */
    public static final String CAREFUL_SETTING = "PRAGMA trusted_schema=OFF";

    /**
     * A bit more than our longest definition. Names and definitions are read only up to this length. What's longer can't be ours,
     * and its number of bytes says so without the rest of it.
     */
    static final int READ_AT_MOST = 100 + BookTables.sqliteContent().stream()
        .mapToInt(ours -> ours.sql() == null ? 0 : ours.sql().length()).max().orElse(0);

    /**
     * What SQLite itself adds when somebody runs ANALYZE, for example with a tool for looking into databases. Both only help it
     * choose an index. They may be there or not.
     */
    static final List<SqliteObject> STATISTICS = List.of(
        new SqliteObject("table", "sqlite_stat1", "sqlite_stat1", "CREATE TABLE sqlite_stat1(tbl,idx,stat)"),
        new SqliteObject("table", "sqlite_stat4", "sqlite_stat4", "CREATE TABLE sqlite_stat4(tbl,idx,neq,nlt,ndlt,sample)"));

    /** One object more than may be there is enough to know that there's too much, however many there are. */
    static final String READ = "SELECT " + beginningAndBytes("type") + ", " + beginningAndBytes("name") + ", " + beginningAndBytes("tbl_name")
        + ", " + beginningAndBytes("sql") + " FROM sqlite_schema LIMIT " + (BookTables.sqliteContent().size() + STATISTICS.size() + 1);

    private SqliteContent() {}

    private static String beginningAndBytes(String field) {
        return "substr(" + field + ", 1, " + READ_AT_MOST + "), length(CAST(" + field + " AS BLOB))";
    }

    /** What isn't read whole never equals ours. It's the bytes that count: a character zero ends a text for SQLite, but not its bytes. */
    private static String whole(String beginning, String bytes) {
        return beginning == null || beginning.getBytes(StandardCharsets.UTF_8).length == Long.parseLong(bytes)
            ? beginning : beginning + " (not read whole)";
    }

    /** The first thing in the file that isn't as we make it, in plain words, or nothing. */
    public static Optional<String> difference(Connection connection) throws SQLException {
        return difference(read(connection)).map(Difference::words);
    }

    static List<SqliteObject> read(Connection connection) throws SQLException {
        List<SqliteObject> found = new ArrayList<>();
        for (List<String> row : Sql.rows(connection, READ)) {
            found.add(new SqliteObject(whole(row.get(0), row.get(1)), whole(row.get(2), row.get(3)),
                whole(row.get(4), row.get(5)), whole(row.get(6), row.get(7))));
        }
        return found;
    }

    /** The order means nothing: shrinking the file with VACUUM changes it. */
    static Optional<Difference> difference(List<SqliteObject> found) {
        Map<String, SqliteObject> missing = new LinkedHashMap<>();
        for (SqliteObject ours : BookTables.sqliteContent()) {
            missing.put(ours.name(), ours);
        }
        STATISTICS.forEach(own -> missing.put(own.name(), own));
        // What's too much comes before what's missing: it tells more about what happened to the file.
        for (SqliteObject object : found) {
            SqliteObject ours = missing.remove(object.name());
            if (ours == null) {
                return Optional.of(Difference.changed(tooMuch(object)));
            }
            if (!ours.equals(object)) {
                return Optional.of(Difference.changed("the definition of " + ours.name() + " isn't the one that it should have"));
            }
        }
        return missing.values().stream().filter(ours -> !STATISTICS.contains(ours)).findFirst()
            .map(ours -> Difference.missing("the " + ours.type() + " " + ours.name() + " is missing"));
    }

    private static String tooMuch(SqliteObject object) {
        String what = "it holds the " + Difference.plain(object.type() + " " + object.name());
        // Other statistics than the two above, from a very old SQLite.
        return String.valueOf(object.name()).startsWith("sqlite_stat") ? what + ", made by a database tool" : what + ", which isn't from EventTrail";
    }
}
