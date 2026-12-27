package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.util.EventTrailFailure;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** EventTrail checks its SQLite files before it uses them: a file has to be exactly as EventTrail makes it. */
final class SQLiteContentCheck {
    /** More than EventTrail makes. */
    private static final int MAX_ROWS = 100;
    private static final int MAX_TEXT = 4_000;
    /** Longer than any name that EventTrail gives. */
    private static final int MAX_NAME = 200;
    /** SQLite's own tables: the counters of AUTOINCREMENT, and what an admin's ANALYZE leaves. */
    private static final List<String> MADE_BY_SQLITE = List.of("CREATE TABLE sqlite_sequence(name,seq)",
            "CREATE TABLE sqlite_stat1(tbl,idx,stat)", "CREATE TABLE sqlite_stat4(tbl,idx,neq,nlt,ndlt,sample)");
    private static final Pattern NAME = Pattern.compile("^CREATE (?:TABLE|INDEX|UNIQUE INDEX) ([^ (]+)");

    /** The eight bytes that mark a SQLite journal. */
    private static final long JOURNAL_MAGIC = 0xd9d505f920a163d7L;
    private static final int MAX_JOURNAL_NAME = 1 << 18;
    static final String UNREADABLE_JOURNAL = "journal that can't be read";

    private SQLiteContentCheck() {}

    /** One row of SQLite's own list of what the file holds, as stored. {@code whole}: all of the text was read. */
    record Row(String kind, String name, String table, String text, boolean whole) {
        private String key() { return kind + ":" + name + ":" + table; }

        private String described() {
            return (text != null && text.startsWith("CREATE VIRTUAL") ? "virtual table" : shortened(kind)) + " '" + shortened(name) + "'";
        }
    }

    /** A journal beside the file, normal after a crash, has to be one that EventTrail's own use of SQLite leaves; or null. */
    static String unexpectedJournal(Path database) {
        Path journal = database.resolveSibling(database.getFileName() + "-journal");
        try {
            if (!Files.readAttributes(journal, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
                return UNREADABLE_JOURNAL;
            }
        } catch (NoSuchFileException none) {
            return null;
        } catch (IOException | RuntimeException unreadable) {
            return UNREADABLE_JOURNAL;
        }
        try (SeekableByteChannel file = Files.newByteChannel(journal, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long rest = file.size() - 16;
            if (rest <= 0) return null;
            ByteBuffer end = read(file, rest, 16);
            int length = end.getInt();
            int sum = end.getInt();
            if (end.getLong() != JOURNAL_MAGIC || length <= 0 || length > rest || length > MAX_JOURNAL_NAME) return null;
            int unsigned = 0;
            int signed = 0;
            for (byte one : read(file, rest - length, length).array()) {
                unsigned += one & 0xFF;
                signed += one;
            }
            return sum == unsigned || sum == signed ? "unexpected journal" : null;
        } catch (IOException | RuntimeException unreadable) {
            return UNREADABLE_JOURNAL;
        }
    }

    private static ByteBuffer read(SeekableByteChannel file, long from, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        file.position(from);
        while (bytes.hasRemaining()) if (file.read(bytes) < 0) throw new IOException("The journal became shorter");
        return bytes.flip();
    }

    /** SQLite's advice for every application, on each connection. SQLite before 3.31 doesn't know it and gives no row. */
    static void restrictSchema(Statement statement) throws SQLException {
        statement.execute("PRAGMA trusted_schema=OFF");
        // execute, not executeQuery: the driver refuses a question without an answer.
        if (!statement.execute("PRAGMA trusted_schema")) return;
        try (ResultSet setting = statement.getResultSet()) {
            if (setting.next() && setting.getInt(1) != 0) {
                throw new SQLException("SQLite did not keep its trusted_schema setting");
            }
        }
    }

    /** SQLite's own list of what the file holds. */
    static List<Row> read(Statement statement) throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (ResultSet result = statement.executeQuery("SELECT " + beginning("type") + ", " + beginning("name") + ", "
                + beginning("tbl_name") + ", substr(sql, 1, " + MAX_TEXT + "), length(CAST(sql AS BLOB))"
                + " FROM main.sqlite_master LIMIT " + MAX_ROWS)) {
            while (result.next()) {
                String text = result.getString(4);
                long bytes = result.getLong(5);
                rows.add(new Row(result.getString(1), result.getString(2), result.getString(3), text,
                        bytes == (text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length)));
            }
        }
        return List.copyOf(rows);
    }

    /** Keeps the message short. */
    private static String shortened(String value) {
        return value == null || value.length() <= 60 ? value : value.substring(0, 60) + "...";
    }

    private static String beginning(String column) {
        return "CAST(substr(CAST(" + column + " AS BLOB), 1, " + MAX_NAME + ") AS TEXT)";
    }

    /** The first row that isn't an ordinary table or index, or null. */
    static String otherKind(List<Row> rows) {
        for (Row row : rows) {
            String text = row.text();
            boolean table = "table".equals(row.kind()) && text != null && text.startsWith("CREATE TABLE ");
            boolean index = "index".equals(row.kind()) && (text == null || text.startsWith("CREATE INDEX ")
                    || text.startsWith("CREATE UNIQUE INDEX "));
            if (row.name() == null || !table && !index) return row.described();
        }
        return null;
    }

    /**
     * The first row that isn't one of {@code objects} ("kind:name:table") with the text that makes it, or null.
     * {@code definitions} are the statements that make the objects; SQLite's own tables are always fine if listed.
     */
    static String unexpected(List<Row> rows, Set<String> objects, Collection<String> definitions) {
        Map<String, String> texts = new HashMap<>();
        for (List<String> source : List.of(MADE_BY_SQLITE, List.copyOf(definitions))) {
            for (String definition : source) {
                String text = normal(definition);
                Matcher name = NAME.matcher(text);
                if (name.find()) texts.put(name.group(1), text);
            }
        }
        Set<String> seen = new HashSet<>();
        for (Row row : rows) {
            if (!objects.contains(row.key()) || !seen.add(row.key())) return row.described();
            boolean same = row.whole() && (row.text() == null
                    ? row.name().startsWith("sqlite_autoindex_")
                    : normal(row.text()).equals(texts.get(row.name())));
            if (!same) return "changed " + row.described();
        }
        return null;
    }

    /** One form for a statement as EventTrail writes it and as SQLite stores it. */
    static String normal(String sql) {
        return sql.strip().replaceAll("\\s+", " ").replaceAll(" ?([(),]) ?", "$1")
                .replaceFirst("^(CREATE (?:TABLE|INDEX|UNIQUE INDEX) )IF NOT EXISTS ", "$1")
                .replaceFirst("^(CREATE (?:TABLE|INDEX|UNIQUE INDEX) )\"(\\w+)\"", "$1$2")
                .replaceFirst("^(CREATE (?:INDEX|UNIQUE INDEX) \\w+ ON )\"(\\w+)\"", "$1$2");
    }

    /** The refusal for the server log and the status: which file, what was found and what to do. */
    static EventTrailFailure.FailureIOException refusal(EventTrailFailure.Code code, String file, String found,
                                                        EventTrailFailure.Phase phase) {
        EventTrailFailure failure = new EventTrailFailure(code, phase,
                EventTrailFailure.Backend.SQLITE, EventTrailFailure.FileRole.DATABASE, found + " in " + file);
        if (found.equals(UNREADABLE_JOURNAL)) {
            failure = failure.withAction("First start the server once more: another program may only have held the file for a moment."
                    + " If this message comes again: " + code.action());
        }
        return new EventTrailFailure.FailureIOException(failure, null);
    }
}
