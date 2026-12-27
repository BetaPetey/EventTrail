package io.github.betapetey.eventtrail.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Every table, field and index of the log, for all three databases. No other file spells such a name.
 *
 * <p>An entry is one line of the log. Texts that repeat stand once in a list, and the entry holds their numbers.
 * A term is a search name, and a tie says which entry has which term.
 */
public final class BookTables {
    public enum Database { SQLITE, MYSQL, POSTGRESQL }

    /** The version of this layout. Older logs carry 1 or 2. */
    public static final int LAYOUT = 3;
    /**
     * The version of the rules by which terms are worked out. Once a version with this layout is out, a change to them
     * ({@link ThingFilter#keyName}, {@link WordGaps}) needs a new number.
     */
    public static final int SEARCH_RULES = 1;
    /** Stands in the first 100 bytes of our SQLite file: "ETLB". */
    public static final int SQLITE_APPLICATION_ID = 0x45544C42;

    public static final String SERVER = "eventtrail_book_server";
    public static final String KIND = "eventtrail_book_kind";
    public static final String PLAYER = "eventtrail_book_player";
    public static final String DIMENSION = "eventtrail_book_dimension";
    public static final String SUBJECT = "eventtrail_book_subject";
    public static final String TERM = "eventtrail_book_term";
    public static final String ENTRY = "eventtrail_book_entry";
    public static final String TIE = "eventtrail_book_tie";

    /** The two that hold nearly everything: the ones to shrink after a purge. */
    public static final List<String> BIG_TABLES = List.of(ENTRY, TIE);

    public static final String SERVER_NO = "server_no";
    public static final String SERVER_IDENT = "server_ident";
    public static final String KIND_NO = "kind_no";
    public static final String KIND_CODE = "kind_code";
    public static final String PLAYER_NO = "player_no";
    public static final String PLAYER_IDENT = "player_ident";
    /** The name the player had at that moment. */
    public static final String NAME_THEN = "name_then";
    public static final String DIMENSION_NO = "dimension_no";
    public static final String DIMENSION_IDENT = "dimension_ident";
    public static final String SUBJECT_NO = "subject_no";
    /** SHA-256 of the UTF-8 bytes, because the text can be too long for a key. */
    public static final String SUBJECT_SHA256 = "subject_sha256";
    public static final String SUBJECT_TEXT = "subject_text";
    public static final String TERM_NO = "term_no";
    public static final String TERM_TEXT = "term_text";
    public static final String ENTRY_NO = "entry_no";
    public static final String HAPPENED_MS = "happened_ms";
    public static final String AT_X = "at_x";
    public static final String AT_Y = "at_y";
    public static final String AT_Z = "at_z";
    public static final String DETAIL_TEXT = "detail_text";

    /** Compares byte for byte, and a space at the end counts. */
    static final String MYSQL_RULE = "utf8mb4_0900_bin";
    static final String POSTGRESQL_RULE = "C";

    enum Type { SMALL, WHOLE, LARGE, SHORT_TEXT, LONG_TEXT, HASH }

    record Field(String name, Type type, int length, boolean mayBeEmpty) {
        boolean isText() {
            return type == Type.SHORT_TEXT || type == Type.LONG_TEXT;
        }
    }

    /**
     * {@code reason} names the questions that need this index: Q-1 one block, Q-2 the newest number, Q-3 a search, Q-4 the
     * parts of an explosion, Q-5 the number of a text, Q-6 the oldest entries and deleting them, Q-7 the newest time,
     * Q-8 opened and closed containers in a search for a block or an item. An index without such a reason only costs time.
     */
    record Index(String name, boolean unique, List<String> fields, String reason) {}

    /** {@code counts}: the first field is a number that the database gives out, rising and never twice. */
    record Table(String name, boolean counts, List<Field> fields, List<String> key, String keyReason, List<Index> indexes) {}

    private BookTables() {}

    /** All tables in the order in which they're made. */
    static List<Table> tables(Database database) {
        boolean shared = database != Database.SQLITE;
        List<Table> tables = new ArrayList<>();
        if (shared) {
            tables.add(list(SERVER, number(SERVER_NO, Type.WHOLE), false, List.of(SERVER_IDENT), "Q-5", text(SERVER_IDENT, 64)));
        }
        tables.add(list(KIND, number(KIND_NO, Type.SMALL), false, List.of(KIND_CODE), "Q-5", text(KIND_CODE, 64)));
        tables.add(list(PLAYER, number(PLAYER_NO, Type.WHOLE), shared, List.of(PLAYER_IDENT, NAME_THEN), "Q-5, Q-3",
            text(PLAYER_IDENT, 64), text(NAME_THEN, 512)));
        tables.add(list(DIMENSION, number(DIMENSION_NO, Type.WHOLE), shared, List.of(DIMENSION_IDENT), "Q-5", text(DIMENSION_IDENT, 512)));
        tables.add(list(SUBJECT, number(SUBJECT_NO, Type.WHOLE), shared, List.of(SUBJECT_SHA256), "Q-5, Q-4",
            new Field(SUBJECT_SHA256, Type.HASH, 32, false), new Field(SUBJECT_TEXT, Type.LONG_TEXT, 0, false)));
        tables.add(list(TERM, number(TERM_NO, Type.LARGE), shared, List.of(TERM_TEXT), "Q-5, Q-3", text(TERM_TEXT, 515)));
        tables.add(entry(database));
        tables.add(new Table(TIE, false,
            List.of(number(ENTRY_NO, Type.LARGE), number(TERM_NO, Type.LARGE), number(HAPPENED_MS, Type.LARGE)),
            List.of(ENTRY_NO, TERM_NO), "Q-6",
            List.of(index(TIE, "term", "Q-3", TERM_NO, HAPPENED_MS, ENTRY_NO))));
        return List.copyOf(tables);
    }

    private static Table entry(Database database) {
        List<Field> fields = new ArrayList<>();
        // The widest numbers first and the long text last: PostgreSQL then leaves no gaps between them, and reading a number
        // never has to step over the text.
        fields.add(number(ENTRY_NO, Type.LARGE));
        fields.add(number(HAPPENED_MS, Type.LARGE));
        if (database != Database.SQLITE) {
            fields.add(number(SERVER_NO, Type.WHOLE));
        }
        // What an entry is about, then where, then who.
        fields.add(new Field(SUBJECT_NO, Type.WHOLE, 0, true));
        fields.add(number(AT_X, Type.WHOLE));
        fields.add(number(AT_Z, Type.WHOLE));
        fields.add(number(AT_Y, Type.WHOLE));
        fields.add(number(DIMENSION_NO, Type.WHOLE));
        fields.add(number(PLAYER_NO, Type.WHOLE));
        fields.add(number(KIND_NO, Type.SMALL));
        fields.add(new Field(DETAIL_TEXT, Type.LONG_TEXT, 0, true));

        // Kinds stand at the end of the player and place indexes so that a count needs nothing but the index.
        if (database == Database.SQLITE) {
            // SQLite adds the entry's number to the end of every index by itself. The dimension and the subject stand in the
            // time index for Q-8. SQLite takes it there only if the statement writes "+dimension_no = ?".
            return new Table(ENTRY, true, fields, List.of(ENTRY_NO), "Q-2, Q-3, Q-6", List.of(
                index(ENTRY, "place", "Q-1, Q-3", DIMENSION_NO, AT_X, AT_Z, AT_Y, HAPPENED_MS, KIND_NO),
                index(ENTRY, "time", "Q-3, Q-4, Q-6, Q-7, Q-8", HAPPENED_MS, KIND_NO, DIMENSION_NO, SUBJECT_NO),
                index(ENTRY, "player", "Q-3", PLAYER_NO, HAPPENED_MS, KIND_NO)));
        }
        List<Index> indexes = new ArrayList<>();
        if (database == Database.MYSQL) {
            indexes.add(index(ENTRY, "mark", "Q-2", SERVER_NO, ENTRY_NO));
        }
        indexes.add(index(ENTRY, "place", "Q-1, Q-3", SERVER_NO, DIMENSION_NO, AT_X, AT_Z, AT_Y, HAPPENED_MS, ENTRY_NO, KIND_NO));
        // Carries the place, too: "around me in the last day" then needs one day's part instead of that area's 90 days.
        indexes.add(index(ENTRY, "time", "Q-3, Q-4, Q-6, Q-7, Q-8",
            SERVER_NO, HAPPENED_MS, ENTRY_NO, KIND_NO, DIMENSION_NO, AT_X, AT_Z, AT_Y, SUBJECT_NO));
        indexes.add(index(ENTRY, "player", "Q-3", SERVER_NO, PLAYER_NO, HAPPENED_MS, ENTRY_NO, KIND_NO));
        // MySQL wants the counting field at the front of a key. PostgreSQL gets no key on the number alone: for Q-2 its
        // planner could then walk back through the entries of other servers. So nothing but the counter keeps a number
        // from being given twice there, and every start looks at the counter (SharedCatalog.refuseCounters).
        return database == Database.MYSQL
            ? new Table(ENTRY, true, fields, List.of(ENTRY_NO), "Q-3, Q-6", indexes)
            : new Table(ENTRY, true, fields, List.of(SERVER_NO, ENTRY_NO), "Q-2, Q-3, Q-6", indexes);
    }

    private static Table list(String name, Field number, boolean perServer, List<String> once, String reason, Field... texts) {
        List<Field> fields = new ArrayList<>(List.of(number));
        List<String> unique = new ArrayList<>();
        if (perServer) {
            fields.add(number(SERVER_NO, Type.WHOLE));
            unique.add(SERVER_NO);
        }
        fields.addAll(List.of(texts));
        unique.addAll(once);
        return new Table(name, true, fields, List.of(number.name()), "Q-3",
            List.of(new Index(name + "_once", true, unique, reason)));
    }

    private static Field number(String name, Type type) {
        return new Field(name, type, 0, false);
    }

    private static Field text(String name, int length) {
        return new Field(name, Type.SHORT_TEXT, length, false);
    }

    private static Index index(String table, String ending, String reason, String... fields) {
        return new Index(table + "_" + ending, false, List.of(fields), reason);
    }

    /** All statements that make the log, in order. The marker comes first, so that an older EventTrail refuses even a half-made log. */
    static List<String> createStatements(Database database) {
        List<String> statements = new ArrayList<>();
        statements.add(VersionMarker.createStatement(database));
        for (Table table : tables(database)) {
            statements.add(tableStatement(database, table));
            if (database != Database.MYSQL) {
                table.indexes().forEach(index -> statements.add(indexStatement(table, index)));
            }
        }
        return statements;
    }

    static String tableStatement(Database database, Table table) {
        List<String> parts = new ArrayList<>();
        for (Field field : table.fields()) {
            boolean counts = table.counts() && field == table.fields().get(0);
            String rule = database == Database.POSTGRESQL && field.isText() ? " COLLATE \"" + POSTGRESQL_RULE + "\"" : "";
            parts.add(field.name() + " " + typeName(database, field) + rule + switch (database) {
                case SQLITE -> counts ? " PRIMARY KEY AUTOINCREMENT" : field.mayBeEmpty() ? "" : " NOT NULL";
                case MYSQL -> counts ? " NOT NULL AUTO_INCREMENT" : field.mayBeEmpty() ? " NULL" : " NOT NULL";
                case POSTGRESQL -> counts ? " GENERATED ALWAYS AS IDENTITY" : field.mayBeEmpty() ? "" : " NOT NULL";
            });
        }
        String key = "PRIMARY KEY (" + String.join(", ", table.key()) + ")";
        String ending = switch (database) {
            case SQLITE -> {
                if (table.counts()) {
                    yield " STRICT";
                }
                parts.add(key);
                yield " STRICT, WITHOUT ROWID";
            }
            case MYSQL -> {
                parts.add(key);
                for (Index index : table.indexes()) {
                    parts.add((index.unique() ? "UNIQUE KEY " : "KEY ") + index.name() + " (" + String.join(", ", index.fields()) + ")");
                }
                yield MYSQL_ENDING;
            }
            case POSTGRESQL -> {
                parts.add("CONSTRAINT " + keyName(database, table) + " " + key);
                // Counting from an index alone works only where a vacuum has been. 20 % new rows before one would be weeks here.
                yield BIG_TABLES.contains(table.name()) ? " WITH (autovacuum_vacuum_insert_scale_factor = 0.01)" : "";
            }
        };
        return "CREATE TABLE " + table.name() + " (" + String.join(", ", parts) + ")" + ending;
    }

    /** Written out, because a server's own defaults may be another engine, another comparison or a row format with short keys. */
    static final String MYSQL_ENDING =
        " ENGINE=InnoDB ROW_FORMAT=DYNAMIC DEFAULT CHARACTER SET utf8mb4 COLLATE " + MYSQL_RULE;

    static String indexStatement(Table table, Index index) {
        return (index.unique() ? "CREATE UNIQUE INDEX " : "CREATE INDEX ") + index.name() + " ON " + table.name()
            + " (" + String.join(", ", index.fields()) + ")";
    }

    private static String keyName(Database database, Table table) {
        return database == Database.MYSQL ? "PRIMARY" : table.name() + "_pk";
    }

    private static String typeName(Database database, Field field) {
        return switch (database) {
            case SQLITE -> field.isText() ? "TEXT" : field.type() == Type.HASH ? "BLOB" : "INTEGER";
            case MYSQL -> switch (field.type()) {
                case SMALL -> "SMALLINT";
                case WHOLE -> "INT";
                case LARGE -> "BIGINT";
                case SHORT_TEXT -> "VARCHAR(" + field.length() + ")";
                case LONG_TEXT -> "MEDIUMTEXT"; // TEXT ends at 64 KiB
                case HASH -> "BINARY(" + field.length() + ")";
            };
            case POSTGRESQL -> switch (field.type()) {
                case SMALL -> "smallint";
                case WHOLE -> "integer";
                case LARGE -> "bigint";
                case SHORT_TEXT -> "varchar(" + field.length() + ")";
                case LONG_TEXT -> "text";
                case HASH -> "bytea";
            };
        };
    }

    /** What MySQL or PostgreSQL has to say about this table when it's exactly ours, in the words of {@link SharedCatalog}. */
    static SharedCatalog.Shape describe(Database database, Table table) {
        List<String> lines = new ArrayList<>();
        lines.add(SharedCatalog.goodTable(database));
        for (Field field : table.fields()) {
            boolean counts = table.counts() && field == table.fields().get(0);
            String type = typeName(database, field).toLowerCase(Locale.ROOT);
            if (database == Database.POSTGRESQL) {
                type = type.replace("varchar", "character varying"); // the full name is what PostgreSQL reports
            }
            String rule = !field.isText() ? null : database == Database.MYSQL ? MYSQL_RULE : POSTGRESQL_RULE;
            lines.add(SharedCatalog.fieldLine(field.name(), type, field.mayBeEmpty(), counts ? SharedCatalog.COUNTS : "", rule));
        }
        List<SharedCatalog.IndexShape> indexes = new ArrayList<>();
        indexes.add(new SharedCatalog.IndexShape(keyName(database, table), true, true, table.key(), ""));
        for (Index index : table.indexes()) {
            indexes.add(new SharedCatalog.IndexShape(index.name(), false, index.unique(), index.fields(), ""));
        }
        return new SharedCatalog.Shape(lines, indexes);
    }

    /** False on PostgreSQL: a text with character zero (U+0000) makes the whole save fail there. Put a mark in its place before. */
    public static boolean canStoreCharacterZero(Database database) {
        return database != Database.POSTGRESQL;
    }

    /**
     * Belongs right after SELECT in the statement that looks for a server's oldest entries, which has to call the entries
     * {@code e}. Empty where nothing is needed.
     *
     * <p>Without it, MySQL may take the place index and jump from place to place (a skip scan). It then reads only this server's
     * entries, but all the old ones, and sorts them, only to hand out the first 1,000. With a lot to delete, it would do so
     * again for every 1,000. The time index has them in order already.
     */
    public static String oldestFirstHint(Database database) {
        return database == Database.MYSQL ? "/*+ INDEX(e " + ENTRY + "_time) */ " : "";
    }

    /** One row of {@code sqlite_schema}. {@code sql} is null for an index that SQLite makes by itself. */
    public record SqliteObject(String type, String name, String table, String sql) {}

    /** Everything that may be in our SQLite file, and nothing else may: tables, indexes and what SQLite adds by itself. */
    public static List<SqliteObject> sqliteContent() {
        List<SqliteObject> content = new ArrayList<>(VersionMarker.sqliteObjects());
        // SQLite's own notebook for AUTOINCREMENT.
        content.add(new SqliteObject("table", "sqlite_sequence", "sqlite_sequence", "CREATE TABLE sqlite_sequence(name,seq)"));
        for (Table table : tables(Database.SQLITE)) {
            content.add(new SqliteObject("table", table.name(), table.name(), tableStatement(Database.SQLITE, table)));
            for (Index index : table.indexes()) {
                content.add(new SqliteObject("index", index.name(), table.name(), indexStatement(table, index)));
            }
        }
        return List.copyOf(content);
    }

    /** The names of all our tables, the marker included. */
    public static List<String> tableNames(Database database) {
        List<String> names = new ArrayList<>(List.of(VersionMarker.TABLE));
        tables(database).forEach(table -> names.add(table.name()));
        return names;
    }
}
