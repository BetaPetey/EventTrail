package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.EntryConverter;
import io.github.betapetey.eventtrail.audit.FlatEntry;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import net.minecraft.core.BlockPos;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * How an entry stands in the database: the statement that stores it, the start of every question about entries, and the
 * way from a row back to an entry.
 *
 * <p>It holds no connection and never changes, so the writing thread and the reading threads can share it.
 */
final class EntrySql {
    static final int MOST_ENTRIES_AT_ONCE = 100;

    // Short names of the tables inside a question.
    static final String AS_ENTRY = "e";
    private static final String AS_KIND = "k";
    private static final String AS_PLAYER = "p";
    private static final String AS_DIMENSION = "d";
    private static final String AS_SUBJECT = "s";

    /** The entries alone, for a FROM. */
    static final String ENTRIES = BookTables.ENTRY + " " + AS_ENTRY;

    // What conditions call the fields. All with their table, because several of them stand in two tables.
    static final String NUMBER = AS_ENTRY + "." + BookTables.ENTRY_NO;
    static final String TIME = AS_ENTRY + "." + BookTables.HAPPENED_MS;
    /** Not on SQLite. */
    static final String SERVER_NO = AS_ENTRY + "." + BookTables.SERVER_NO;
    static final String KIND_NO = AS_ENTRY + "." + BookTables.KIND_NO;
    static final String PLAYER_NO = AS_ENTRY + "." + BookTables.PLAYER_NO;
    static final String DIMENSION_NO = AS_ENTRY + "." + BookTables.DIMENSION_NO;
    static final String X = AS_ENTRY + "." + BookTables.AT_X;
    static final String Y = AS_ENTRY + "." + BookTables.AT_Y;
    static final String Z = AS_ENTRY + "." + BookTables.AT_Z;
    static final String SUBJECT_NO = AS_ENTRY + "." + BookTables.SUBJECT_NO;
    static final String DETAILS = AS_ENTRY + "." + BookTables.DETAIL_TEXT;
    static final String KIND_CODE = AS_KIND + "." + BookTables.KIND_CODE;
    static final String PLAYER_ID = AS_PLAYER + "." + BookTables.PLAYER_IDENT;
    static final String PLAYER_NAME = AS_PLAYER + "." + BookTables.NAME_THEN;
    static final String DIMENSION_ID = AS_DIMENSION + "." + BookTables.DIMENSION_IDENT;
    static final String ABOUT = AS_SUBJECT + "." + BookTables.SUBJECT_TEXT;

    /** Entries that waited on disk are stored late, so the number only decides between entries of the same time. */
    static final String NEWEST_FIRST = " ORDER BY " + TIME + " DESC, " + NUMBER + " DESC";

    private static final String TEN_VALUES = String.join(", ",
            PLAYER_ID, PLAYER_NAME, KIND_CODE, ABOUT, DETAILS, DIMENSION_ID, X, Y, Z, TIME);

    private static final char ZERO = '\0';
    private static final char MARK_FOR_ZERO = '\uFFFD';

    private static final StoredField SERVER_FIELD = new StoredField(BookTables.SERVER_NO,
            (statement, at, entry, numbers, index) -> statement.setLong(at, numbers.server()));

    /** Each stored field with its value. The statement's text and its values both come from here, so they can't differ. */
    private static final List<StoredField> FIELDS = List.of(
            new StoredField(BookTables.PLAYER_NO,
                    (statement, at, entry, numbers, index) -> statement.setLong(at, numbers.player()[index])),
            new StoredField(BookTables.KIND_NO,
                    (statement, at, entry, numbers, index) -> statement.setLong(at, numbers.kind()[index])),
            new StoredField(BookTables.SUBJECT_NO,
                    (statement, at, entry, numbers, index) -> {
                        long subject = numbers.subject()[index];
                        if (subject < 0L) statement.setNull(at, Types.INTEGER);
                        else statement.setLong(at, subject);
                    }),
            new StoredField(BookTables.DETAIL_TEXT,
                    (statement, at, entry, numbers, index) -> {
                        String details = entry.what().details();
                        if (details == null || details.isEmpty()) statement.setNull(at, Types.VARCHAR);
                        else statement.setString(at, details);
                    }),
            new StoredField(BookTables.DIMENSION_NO,
                    (statement, at, entry, numbers, index) -> statement.setLong(at, numbers.dimension()[index])),
            new StoredField(BookTables.AT_X,
                    (statement, at, entry, numbers, index) -> statement.setInt(at, entry.where().x())),
            new StoredField(BookTables.AT_Y,
                    (statement, at, entry, numbers, index) -> statement.setInt(at, entry.where().y())),
            new StoredField(BookTables.AT_Z,
                    (statement, at, entry, numbers, index) -> statement.setInt(at, entry.where().z())),
            new StoredField(BookTables.HAPPENED_MS,
                    (statement, at, entry, numbers, index) -> statement.setLong(at, entry.epochMillis())));

    private final BookTables.Database database;
    private final EntryConverter converter;
    private final List<StoredField> stored;
    private final String question;

    EntrySql(BookTables.Database database, EntryConverter converter) {
        this.database = Objects.requireNonNull(database, "database");
        this.converter = Objects.requireNonNull(converter, "converter");
        List<StoredField> fields = new ArrayList<>(FIELDS);
        if (isShared()) fields.add(0, SERVER_FIELD);
        this.stored = List.copyOf(fields);
        this.question = "SELECT " + TEN_VALUES + from()
                + join(AbstractJdbcStorage.LogList.PLAYER)
                + join(AbstractJdbcStorage.LogList.KIND)
                + join(AbstractJdbcStorage.LogList.SUBJECT)
                + join(AbstractJdbcStorage.LogList.DIMENSION);
    }

    /**
     * The entry as this database can keep it. Has to be called before anything of the entry is looked up or stored.
     *
     * <p>PostgreSQL refuses a text with character zero, and with it everything else in the same save. So the entry gets a
     * mark in its place. Every other text, and every text on SQLite and MySQL, stays as it is.
     */
    FlatEntry storable(FlatEntry entry) {
        if (database != BookTables.Database.POSTGRESQL) return entry;
        return new FlatEntry(
                new FlatEntry.Who(storable(entry.who().id()), storable(entry.who().name())),
                new FlatEntry.What(
                        storable(entry.what().kindCode()),
                        storable(entry.what().about()),
                        storable(entry.what().details())),
                new FlatEntry.Where(
                        storable(entry.where().dimension()),
                        entry.where().x(), entry.where().y(), entry.where().z()),
                entry.epochMillis());
    }

    /** The same for a single text that goes into this database or is compared with one there, such as a search name. */
    String storable(String text) {
        if (text == null || database != BookTables.Database.POSTGRESQL) return text;
        return text.replace(ZERO, MARK_FOR_ZERO);
    }

    /** The statement that stores so many entries at once. The database gives each its number. */
    String insertText(int entries) {
        if (entries < 1 || entries > MOST_ENTRIES_AT_ONCE) {
            throw new IllegalArgumentException("Can't store " + entries + " entries with one statement");
        }
        String names = stored.stream().map(StoredField::name).collect(Collectors.joining(", "));
        String oneEntry = "(" + String.join(", ", Collections.nCopies(stored.size(), "?")) + ")";
        return "INSERT INTO " + BookTables.ENTRY + " (" + names + ") VALUES "
                + String.join(", ", Collections.nCopies(entries, oneEntry));
    }

    /**
     * Fills in one entry of a statement from {@link #insertText}.
     *
     * @param index          which numbers of the batch belong to this entry
     * @param firstParameter where this entry begins in the statement
     * @return where the next entry begins
     */
    int bind(PreparedStatement statement, FlatEntry entry, AbstractJdbcStorage.RowRefs numbers, int index,
             int firstParameter) throws SQLException {
        int at = firstParameter;
        for (StoredField field : stored) field.value().put(statement, at++, entry, numbers, index);
        return at;
    }

    /** Gives the ten values of each entry. Conditions, order and limit come after it, beginning with " WHERE ". */
    StringBuilder startOfQuestion() {
        return new StringBuilder(question);
    }

    /** Counts entries, with only those lists joined that the conditions name; each one costs time for every entry. */
    StringBuilder startOfCount(Set<AbstractJdbcStorage.LogList> named) {
        return new StringBuilder("SELECT COUNT(*) FROM ").append(source(named));
    }

    /** The entries with only these lists joined, for a FROM. */
    String source(Set<AbstractJdbcStorage.LogList> named) {
        StringBuilder sql = new StringBuilder(ENTRIES);
        for (AbstractJdbcStorage.LogList list : AbstractJdbcStorage.LogList.values()) {
            if (named.contains(list)) sql.append(join(list));
        }
        return sql.toString();
    }

    /** Ends the question about one block, after the conditions for the server and the dimension. */
    static void appendNewestAt(StringBuilder sql, List<Object> params, BlockPos block, int atMost) {
        sql.append(" AND ").append(X).append(" = ? AND ").append(Y).append(" = ? AND ").append(Z).append(" = ?")
                .append(NEWEST_FIRST).append(" LIMIT ?");
        params.add(block.getX());
        params.add(block.getY());
        params.add(block.getZ());
        params.add(atMost);
    }

    /**
     * Adds "in the cube around this block", edges included. Without a block or with radius 0, a search isn't limited to
     * an area and nothing is added.
     */
    static void appendCube(StringBuilder sql, List<Object> params, BlockPos center, int radius) {
        if (radius < 0) throw new IllegalArgumentException("A radius can't be negative");
        if (center == null || radius == 0) return;
        appendBetween(sql, params, X, center.getX(), radius);
        appendBetween(sql, params, Y, center.getY(), radius);
        appendBetween(sql, params, Z, center.getZ(), radius);
    }

    private static void appendBetween(StringBuilder sql, List<Object> params, String field, int middle, int radius) {
        sql.append(" AND ").append(field).append(" BETWEEN ? AND ?");
        params.add(edge((long) middle - radius));
        params.add(edge((long) middle + radius));
    }

    /** An int would jump from the largest number to the smallest here, and the search would find nothing. */
    private static int edge(long wanted) {
        return Math.clamp(wanted, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /**
     * Makes an entry from the current row of a question that began with {@link #startOfQuestion}. A row that doesn't make
     * a true entry fails the whole question. Leaving it out would tell an admin that nothing happened there.
     *
     * @throws SQLException if the database or the connection failed; that says nothing about the entry
     */
    TrailEntry readOne(ResultSet row) throws SQLException {
        try {
            return converter.decode(new FlatEntry(
                    new FlatEntry.Who(
                            row.getString(BookTables.PLAYER_IDENT),
                            row.getString(BookTables.NAME_THEN)),
                    new FlatEntry.What(
                            row.getString(BookTables.KIND_CODE),
                            row.getString(BookTables.SUBJECT_TEXT),
                            row.getString(BookTables.DETAIL_TEXT)),
                    new FlatEntry.Where(
                            row.getString(BookTables.DIMENSION_IDENT),
                            Math.toIntExact(number(row, BookTables.AT_X)),
                            Math.toIntExact(number(row, BookTables.AT_Y)),
                            Math.toIntExact(number(row, BookTables.AT_Z))),
                    number(row, BookTables.HAPPENED_MS)));
        } catch (RuntimeException unreadable) {
            throw EventTrailQueryException.dataReadFailure(unreadable);
        }
    }

    /** JDBC gives 0 for a missing number, and 0 is a real place and a real time. */
    private static long number(ResultSet row, String field) throws SQLException {
        long value = row.getLong(field);
        if (row.wasNull()) throw new IllegalArgumentException("A stored entry has no " + field);
        return value;
    }

    /** An SQLite file belongs to one server alone; the other two databases keep the server with each entry. */
    private boolean isShared() {
        return database != BookTables.Database.SQLITE;
    }

    private static String from() {
        return " FROM " + ENTRIES;
    }

    private String join(AbstractJdbcStorage.LogList list) {
        return switch (list) {
            case PLAYER -> join(BookTables.PLAYER, AS_PLAYER, BookTables.PLAYER_NO, isShared());
            case KIND -> join(BookTables.KIND, AS_KIND, BookTables.KIND_NO, false);
            case SUBJECT -> join(BookTables.SUBJECT, AS_SUBJECT, BookTables.SUBJECT_NO, isShared());
            case DIMENSION -> join(BookTables.DIMENSION, AS_DIMENSION, BookTables.DIMENSION_NO, isShared());
            case SERVER -> throw new IllegalArgumentException("Entries are limited to a server by its number");
        };
    }

    /**
     * LEFT JOIN, so that an entry whose number leads nowhere still comes along and is reported as unreadable. The server
     * is compared too: a number that belongs to another server must not lend this entry its name.
     */
    private static String join(String table, String shortName, String numberField, boolean perServer) {
        String sameNumber = shortName + "." + numberField + " = " + AS_ENTRY + "." + numberField;
        String sameServer = perServer
                ? " AND " + shortName + "." + BookTables.SERVER_NO + " = " + AS_ENTRY + "." + BookTables.SERVER_NO
                : "";
        return " LEFT JOIN " + table + " " + shortName + " ON " + sameNumber + sameServer;
    }

    private record StoredField(String name, Value value) {
    }

    @FunctionalInterface
    private interface Value {
        void put(PreparedStatement statement, int at, FlatEntry entry, AbstractJdbcStorage.RowRefs numbers, int index)
                throws SQLException;
    }
}
