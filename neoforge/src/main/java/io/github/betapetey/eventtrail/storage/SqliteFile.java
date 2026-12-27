package io.github.betapetey.eventtrail.storage;

import org.sqlite.JDBC;
import org.sqlite.SQLiteJDBCLoader;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.Callable;

/** The address of an SQLite file, and a connection to it with the SQLite library that EventTrail brings. */
public final class SqliteFile {
    static final String LIBRARY_UNUSABLE = "08001";

    private SqliteFile() {
    }

    /**
     * The address of exactly this file. Every part of EventTrail that opens an SQLite file gets its address here.
     *
     * @throws SQLException for a path with a question mark. The library would open another file, because it takes the rest
     *                      of the path for settings.
     */
    public static String address(Path file) throws SQLException {
        String path = file.toAbsolutePath().toString();
        if (path.indexOf('?') >= 0) throw new SQLException("SQLite can't open a path with a question mark in it");
        return "jdbc:sqlite:" + path;
    }

    /**
     * Opens a file and does nothing else with it. If the library can't be used on this system, the error has the SQL state
     * {@value #LIBRARY_UNUSABLE}; an error about the file comes from the library, unchanged.
     */
    public static Connection connect(String address) throws SQLException {
        return connect(address, SQLiteJDBCLoader::initialize);
    }

    /** @param library loads the library, and does nothing if it's loaded already */
    static Connection connect(String address, Callable<Boolean> library) throws SQLException {
        load(library);
        // Not DriverManager: that would take any SQLite driver, also one that another mod has put there.
        Connection connection = new JDBC().connect(address, new Properties());
        if (connection == null) throw new SQLException("The SQLite library doesn't accept the address of its file");
        return connection;
    }

    /** On its own, because the library reports its own absence and a broken file with the same kind of error. */
    private static void load(Callable<Boolean> library) throws SQLException {
        Throwable reason;
        try {
            if (library.call()) return;
            reason = new UnsatisfiedLinkError("The SQLite library didn't load");
        } catch (LinkageError | ReflectiveOperationException unusable) {
            reason = unusable;
        } catch (Exception unusable) {
            reason = new UnsatisfiedLinkError("The SQLite library didn't load").initCause(unusable);
        }
        throw new SQLException("SQLite can't be used on this system", LIBRARY_UNUSABLE, reason);
    }
}
