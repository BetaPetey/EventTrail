package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.Database;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * The number of a kind of action, added if it's new.
 *
 * <p>There are only 32,767 of these numbers, and MySQL and PostgreSQL never give one back, not even when a save is taken back.
 * A save that fails and is tried again for hours would use them up if it added its kind each time. So a kind is added by
 * itself, before the save begins, and only if it isn't there.
 *
 * <p>MySQL can be set to count in steps of up to 65,535. The ninth kind could then be past the end already, so there a new
 * kind gets the next number instead of MySQL's own.
 */
public final class KindNumbers {
    static final String FIND = "SELECT " + BookTables.KIND_NO + " FROM " + BookTables.KIND + " WHERE " + BookTables.KIND_CODE + " = ?";
    private static final String ADD = "INSERT INTO " + BookTables.KIND + " (%s" + BookTables.KIND_CODE + ") SELECT %s WHERE NOT EXISTS (SELECT 1 FROM "
        + BookTables.KIND + " k WHERE k." + BookTables.KIND_CODE + " = ?)";
    /** Two servers that add different kinds in the same moment can ask for the same number; the slower one asks again. */
    static final int TRIES = 20;

    private KindNumbers() {}

    /**
     * @param connection with auto-commit on, so outside any save
     */
    public static int numberOf(Database database, Connection connection, String code) throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("A kind is added outside a save");
        }
        long number = Sql.number(connection, FIND, code);
        for (int left = TRIES; number < 0; left--) {
            SQLException refused = null;
            try {
                Sql.change(connection, addStatement(database), code, code);
            } catch (SQLException error) {
                refused = error; // most likely another server has just added the same kind
            }
            number = Sql.number(connection, FIND, code);
            if (number < 0 && (left == 1 || !numberTaken(refused))) {
                throw refused != null ? refused : new SQLException("A new kind of action can't be found again");
            }
        }
        return Math.toIntExact(number);
    }

    /** Another server was quicker: its number is the same (23...), or the two stood in each other's way (40...). */
    static boolean numberTaken(SQLException refused) {
        String state = refused == null ? null : refused.getSQLState();
        return state != null && (state.startsWith("23") || state.startsWith("40"));
    }

    static String addStatement(Database database) {
        return switch (database) {
            case SQLITE -> ADD.formatted("", "?");
            case MYSQL -> ADD.formatted(BookTables.KIND_NO + ", ", "(SELECT COALESCE(MAX(n." + BookTables.KIND_NO + "), 0) + 1 FROM " + BookTables.KIND
                + " n), ? FROM DUAL");
            case POSTGRESQL -> ADD.formatted("", "CAST(? AS varchar)");
        };
    }
}
