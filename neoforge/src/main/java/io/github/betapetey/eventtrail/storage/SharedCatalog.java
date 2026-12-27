package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.Database;
import io.github.betapetey.eventtrail.storage.BookTables.Table;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reads how our tables look on MySQL or PostgreSQL and compares that with how we make them. Only the schema in use counts,
 * and other people's tables are never looked at more closely than by name.
 *
 * <p>Both sides are put into the same short sentences, one per table and field. So any difference is found, and the sentence
 * can go into the server log.
 */
final class SharedCatalog {
    /** @param more what's unusual about it, for example that it's only for some rows */
    record IndexShape(String name, boolean primary, boolean unique, List<String> fields, String more) {
        String words() {
            return (primary ? "a primary key" : unique ? "a unique index" : "an index") + " over " + String.join(", ", fields) + more;
        }
    }

    /** @param lines the table, its fields in order, and rules on it that aren't ours. Empty if there's no such table. */
    record Shape(List<String> lines, List<IndexShape> indexes) {}

    /** @param notices what isn't ours but does no harm */
    record Findings(Optional<Difference> difference, List<String> notices) {}

    static final String COUNTS = ", counts up by itself";

    static final String MYSQL_NAMES = "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()";
    static final String MYSQL_TABLE = """
        SELECT CONCAT(TABLE_TYPE, ' in ', COALESCE(ENGINE, 'no engine'))
        FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?""";
    static final String MYSQL_FIELDS = """
        SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE,
          CONCAT(CASE WHEN EXTRA = '' THEN '' WHEN EXTRA = 'auto_increment' THEN ', counts up by itself' ELSE CONCAT(', ', EXTRA) END,
            CASE WHEN COLUMN_DEFAULT IS NULL THEN '' ELSE ', fills itself in' END),
          COLLATION_NAME
        FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION""";
    static final String MYSQL_INDEXES = """
        SELECT INDEX_NAME, CASE WHEN INDEX_NAME = 'PRIMARY' THEN 'yes' ELSE 'no' END, CASE WHEN NON_UNIQUE = 0 THEN 'yes' ELSE 'no' END,
          CONCAT(COALESCE(COLUMN_NAME, '(something worked out)'),
            CASE WHEN SUB_PART IS NULL THEN '' ELSE CONCAT(' (only ', SUB_PART, ' characters)') END,
            CASE WHEN COLLATION = 'A' THEN '' ELSE ' backwards' END),
          CONCAT(CASE WHEN IS_VISIBLE = 'YES' THEN '' ELSE ', switched off' END, CASE WHEN INDEX_TYPE = 'BTREE' THEN '' ELSE ', another kind' END)
        FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY INDEX_NAME, SEQ_IN_INDEX""";
    static final String MYSQL_RULES = """
        SELECT CONCAT(LOWER(CONSTRAINT_TYPE), ' ', CONSTRAINT_NAME) FROM information_schema.TABLE_CONSTRAINTS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND CONSTRAINT_TYPE IN ('CHECK', 'FOREIGN KEY') ORDER BY CONSTRAINT_NAME""";

    // PostgreSQL's information_schema hides what belongs to others, so its own catalog is asked.
    static final String POSTGRESQL_NAMES = """
        SELECT c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'v', 'm', 'f')""";
    /** The schema where new tables would be made, as it is and as it's written in a statement. NULL if there's none. */
    static final String POSTGRESQL_SCHEMA = "SELECT current_schema(), pg_catalog.quote_ident(current_schema())";
    /** What stands in every schema of the database but PostgreSQL's own, also where the user has no rights. The search path's come first. */
    static final String POSTGRESQL_ALL_SCHEMAS = """
        SELECT n.nspname, c.relname, CASE WHEN c.relkind = 'r' THEN 'ordinary' ELSE 'something else' END
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
        ORDER BY COALESCE(array_position(current_schemas(false), n.nspname), 2147483647), n.nspname, c.relname""";
    /** Appended to a FROM: only rows about the one table. The placeholder is the field that holds the table's number. */
    private static final String THIS_TABLE = " JOIN pg_catalog.pg_class c ON c.oid = %s JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
        + " WHERE n.nspname = current_schema() AND c.relname = ?";
    static final String POSTGRESQL_TABLE = """
        SELECT CASE WHEN c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity THEN 'an ordinary table'
          WHEN c.relkind = 'r' AND c.relpersistence = 'u' THEN 'an UNLOGGED table, which a crash empties'
          WHEN c.relrowsecurity THEN 'a table that hides rows (row level security)' ELSE 'something other than an ordinary table' END
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND c.relname = ? AND c.relkind IN ('r', 'p', 'v', 'm', 'f')""";
    static final String POSTGRESQL_FIELDS = """
        SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod), CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END,
          CASE a.attidentity WHEN '' THEN '' WHEN 'a' THEN COALESCE(
              (SELECT CASE WHEN s.seqcycle OR s.seqincrement <> 1 THEN ', counts, but can give a number twice' ELSE ', counts up by itself' END
               FROM pg_catalog.pg_depend d JOIN pg_catalog.pg_sequence s ON s.seqrelid = d.objid
               WHERE d.classid = 'pg_catalog.pg_class'::regclass AND d.refclassid = 'pg_catalog.pg_class'::regclass
                 AND d.refobjid = a.attrelid AND d.refobjsubid = a.attnum AND d.deptype = 'i'), ', counts without a sequence of its own')
            ELSE ', counts, but takes other numbers, too' END || CASE WHEN a.atthasdef THEN ', fills itself in' ELSE '' END,
          (SELECT CASE WHEN m.nspname = 'pg_catalog' THEN o.collname::text ELSE m.nspname::text || '.' || o.collname::text END
           FROM pg_catalog.pg_collation o JOIN pg_catalog.pg_namespace m ON m.oid = o.collnamespace WHERE o.oid = a.attcollation)
        FROM pg_catalog.pg_attribute a""" + THIS_TABLE.formatted("a.attrelid") + " AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum";
    static final String POSTGRESQL_INDEXES = """
        SELECT i.relname, CASE WHEN x.indisprimary THEN 'yes' ELSE 'no' END, CASE WHEN x.indisunique THEN 'yes' ELSE 'no' END,
          COALESCE(a.attname::text, '(something worked out)')
            || CASE WHEN k.place > x.indnkeyatts THEN ' (only carried along)'
                 WHEN (x.indoption[(k.place - 1)::int] & 1) = 1 THEN ' backwards'
                 WHEN NOT p.opcdefault THEN ' (in another order)'
                 WHEN o.oid <> a.attcollation THEN ' compared by ' || o.collname::text ELSE '' END,
          CASE WHEN x.indisvalid AND x.indisready AND x.indislive THEN '' ELSE ', not finished' END
            || CASE WHEN x.indpred IS NULL THEN '' ELSE ', only for some rows' END
            || CASE WHEN t.amname = 'btree' THEN '' ELSE ', another kind' END
        FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid JOIN pg_catalog.pg_am t ON t.oid = i.relam
         CROSS JOIN LATERAL unnest(x.indkey) WITH ORDINALITY AS k(field, place)
         LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.field
         LEFT JOIN pg_catalog.pg_opclass p ON p.oid = x.indclass[(k.place - 1)::int]
         LEFT JOIN pg_catalog.pg_collation o ON o.oid = x.indcollation[(k.place - 1)::int]"""
        + THIS_TABLE.formatted("x.indrelid") + " ORDER BY i.relname, k.place";
    // Keys and unique rules show up as indexes already.
    static final String POSTGRESQL_RULES = """
        SELECT CASE r.contype WHEN 'c' THEN 'check ' WHEN 'f' THEN 'foreign key ' ELSE 'exclusion ' END || r.conname::text
        FROM pg_catalog.pg_constraint r""" + THIS_TABLE.formatted("r.conrelid") + " AND r.contype IN ('c', 'f', 'x') ORDER BY r.conname";

    /**
     * The highest entry number of all servers, without reading all entries: it jumps from server to server in the key. The
     * ties count, too, because a new entry must not inherit those of an old one.
     */
    static final String POSTGRESQL_HIGHEST_ENTRY = """
        WITH RECURSIVE jump(no) AS (SELECT MIN(e.%1$s) FROM %3$s e
          UNION ALL SELECT (SELECT MIN(e.%1$s) FROM %3$s e WHERE e.%1$s > jump.no) FROM jump WHERE jump.no IS NOT NULL)
        SELECT GREATEST((SELECT MAX((SELECT MAX(e.%2$s) FROM %3$s e WHERE e.%1$s = jump.no)) FROM jump WHERE jump.no IS NOT NULL),
          (SELECT MAX(t.%2$s) FROM %4$s t))""".formatted(BookTables.SERVER_NO, BookTables.ENTRY_NO, BookTables.ENTRY, BookTables.TIE);

    /**
     * Whether we may see a counter, whether we may read it directly, and the last number it gave: NULL if it gave none yet, or
     * if we may not see it. Unlike the counter itself, this view needs only the right USAGE.
     */
    static final String POSTGRESQL_COUNTER = """
        SELECT CASE WHEN has_sequence_privilege(q.name, 'USAGE, SELECT') THEN 'yes' ELSE 'no' END,
          CASE WHEN has_sequence_privilege(q.name, 'SELECT') THEN 'yes' ELSE 'no' END, q.last_value
        FROM (SELECT format('%I.%I', s.schemaname, s.sequencename) AS name, s.last_value FROM pg_catalog.pg_sequences s) q WHERE q.name = ?""";

    private SharedCatalog() {}

    static Set<String> tableNames(Connection connection, Database database) throws SQLException {
        return firstValues(Sql.rows(connection, database == Database.MYSQL ? MYSQL_NAMES : POSTGRESQL_NAMES));
    }

    static Set<String> fieldNames(Connection connection, Database database, String table) throws SQLException {
        return firstValues(Sql.rows(connection, database == Database.MYSQL ? MYSQL_FIELDS : POSTGRESQL_FIELDS, table));
    }

    private static Set<String> firstValues(List<List<String>> rows) {
        return rows.stream().map(row -> row.get(0)).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** Why this server or schema can't hold our log at all, or nothing. Asked before anything is made. */
    static Optional<StartResult> unsuitable(Connection connection, Database database) throws SQLException {
        if (database == Database.POSTGRESQL) {
            Optional<StartResult> tooOld = olderThan(connection, "PostgreSQL ", 13, 0);
            if (tooOld.isPresent()) {
                return tooOld;
            }
            // In any other encoding, some names and texts couldn't be stored.
            return "UTF8".equals(Sql.text(connection, "SHOW server_encoding")) ? Optional.empty()
                : Optional.of(StartResult.unsuitable("the database doesn't use the encoding UTF8", "Make a new database with the encoding UTF8."));
        }
        if (Sql.number(connection, "SELECT COUNT(*) FROM information_schema.COLLATIONS WHERE COLLATION_NAME = ?", BookTables.MYSQL_RULE) != 1
            || Sql.text(connection, "SELECT VERSION()").toLowerCase(Locale.ROOT).contains("mariadb")) {
            return Optional.of(StartResult.unsuitable("EventTrail needs MySQL 8.4 or newer with the comparison rule " + BookTables.MYSQL_RULE,
                "Use such a server. MariaDB doesn't work."));
        }
        // MySQL 8.0.17 to 8.3 know the rule, too, but EventTrail was never tried with them.
        Optional<StartResult> tooOld = olderThan(connection, "MySQL ", 8, 4);
        if (tooOld.isPresent()) {
            return tooOld;
        }
        // Smaller pages allow only short keys, and the fourth table would fail after three are made.
        if (Sql.number(connection, "SELECT @@innodb_page_size") < 16384) {
            return Optional.of(StartResult.unsuitable("MySQL's innodb_page_size is smaller than 16384", "Use a MySQL server with innodb_page_size at 16384."));
        }
        // Without strict mode, MySQL cuts a text that's too long and only warns.
        String mode = Sql.text(connection, "SELECT @@SESSION.sql_mode");
        return mode != null && (mode.contains("STRICT_TRANS_TABLES") || mode.contains("STRICT_ALL_TABLES"))
            ? Optional.empty() : Optional.of(StartResult.unsuitable("the connection to MySQL doesn't work in strict mode",
                "Add STRICT_TRANS_TABLES to sql_mode on the MySQL server."));
    }

    /** The driver knows the version since it connected. It says 0 if it can't read the server's text, and then nobody is refused. */
    private static Optional<StartResult> olderThan(Connection connection, String name, int major, int minor) throws SQLException {
        int hasMajor = connection.getMetaData().getDatabaseMajorVersion();
        int hasMinor = connection.getMetaData().getDatabaseMinorVersion();
        return hasMajor < 1 || hasMajor > major || hasMajor == major && hasMinor >= minor ? Optional.empty()
            : Optional.of(StartResult.unsuitable("this server is " + name + hasMajor + "." + hasMinor + ", and EventTrail needs " + name
                + (minor == 0 ? major : major + "." + minor) + " or newer", "Update the database server, or use a newer one."));
    }

    /** Compares all our tables. The first harm ends it. */
    static Findings compareAll(Connection connection, Database database) throws SQLException {
        List<String> notices = new ArrayList<>();
        Optional<Difference> harm = compare(database, VersionMarker.TABLE, VersionMarker.describe(database),
            describe(connection, database, VersionMarker.TABLE), notices);
        for (Table table : BookTables.tables(database)) {
            if (harm.isPresent()) {
                break;
            }
            harm = compare(database, table.name(), BookTables.describe(database, table), describe(connection, database, table.name()), notices);
        }
        return new Findings(harm, notices);
    }

    static Optional<Difference> compare(Database database, String table, Shape needs, Shape has, List<String> notices) {
        if (has.lines().isEmpty()) {
            return Optional.of(Difference.missing("the table " + table + " is missing"));
        }
        for (int i = 0; i < Math.max(needs.lines().size(), has.lines().size()); i++) {
            String need = i < needs.lines().size() ? needs.lines().get(i) : "nothing more";
            String here = i < has.lines().size() ? has.lines().get(i) : "nothing more";
            if (!need.equals(here)) {
                return Optional.of(Difference.changed("the table " + table + " has \"" + Difference.plain(here) + "\", but needs \"" + need + "\""));
            }
        }
        Map<String, IndexShape> others = has.indexes().stream()
            .collect(Collectors.toMap(IndexShape::name, Function.identity(), (one, same) -> one, LinkedHashMap::new));
        for (IndexShape need : needs.indexes()) {
            IndexShape here = others.remove(need.name());
            if (here == null) {
                return Optional.of(Difference.missing("the index " + need.name() + " on the table " + table + " is missing"));
            }
            if (!need.equals(here)) {
                return Optional.of(Difference.changed("the index " + need.name() + " on the table " + table + " is "
                    + Difference.plain(here.words()) + ", but has to be " + need.words()));
            }
        }
        for (IndexShape other : others.values()) {
            String which = "index " + Difference.plain(other.name()) + " on the table " + table + " isn't from EventTrail";
            if (canMakeASaveFail(database, other, needs.indexes())) {
                return Optional.of(Difference.changed("the " + which + " and can make a save fail. Remove it to go on with this log"));
            }
            notices.add("The " + which + ". It makes saving slower. If nobody needs it, remove it.");
        }
        return Optional.empty();
    }

    private static boolean canMakeASaveFail(Database database, IndexShape other, List<IndexShape> ours) {
        // A unique index over the same fields as one of ours refuses nothing that ours wouldn't refuse, too.
        boolean refusesEntries = other.unique()
            && ours.stream().noneMatch(own -> own.unique() && new HashSet<>(own.fields()).equals(new HashSet<>(other.fields())));
        // PostgreSQL takes at most about 2,700 bytes into an index, also for a field that's only carried along. MySQL takes
        // only the beginning of such a text.
        boolean tooLong = database == Database.POSTGRESQL && other.fields().stream()
            .anyMatch(field -> field.startsWith(BookTables.DETAIL_TEXT) || field.startsWith(BookTables.SUBJECT_TEXT));
        // What's worked out from an entry can be too long as well, or fail by itself.
        boolean workedOut = other.fields().stream().anyMatch(field -> field.startsWith("(something worked out)"));
        return refusesEntries || tooLong || workedOut;
    }

    /**
     * On PostgreSQL, refuses if a counter stands at or below a number that's already given. That happens when a table was
     * restored alone, or moved by logical replication. A new entry would then share its number with another server's old one,
     * and deleting the old one would take away the new one's search names.
     *
     * <p>MySQL and SQLite raise their counters above every stored number by themselves.
     */
    static Optional<StartResult> refuseCounters(Connection connection) throws SQLException {
        for (Table table : BookTables.tables(Database.POSTGRESQL)) {
            if (!table.counts()) {
                continue;
            }
            String number = table.fields().get(0).name();
            // The highest number first: a server that's saving right now can only push the counter on.
            long highest = Sql.number(connection, table.name().equals(BookTables.ENTRY)
                ? POSTGRESQL_HIGHEST_ENTRY : "SELECT MAX(" + number + ") FROM " + table.name());
            String counter = Sql.text(connection, "SELECT pg_get_serial_sequence(?, ?)", table.name(), number);
            List<String> seen = Sql.rows(connection, POSTGRESQL_COUNTER, counter).get(0);
            long next;
            if (!"yes".equals(seen.get(0))) {
                return Optional.of(cantSee(counter, "USAGE"));
            } else if (seen.get(2) != null) {
                next = Long.parseLong(seen.get(2)) + 1;
            } else if (highest < 0) {
                continue; // nothing given yet, and nothing there
            } else if ("yes".equals(seen.get(1))) {
                // Set by hand and not used since. Only the counter itself knows where it stands then.
                next = Sql.number(connection, "SELECT CASE WHEN is_called THEN last_value + 1 ELSE last_value END FROM " + counter);
            } else {
                return Optional.of(cantSee(counter, "SELECT"));
            }
            if (next <= highest) {
                return Optional.of(StartResult.differs(Difference.changed("the counter of the table " + table.name() + " would give the number " + next
                    + ", but the numbers up to " + highest + " are taken. That happens when a single table was restored or copied"), Database.POSTGRESQL));
            }
        }
        return Optional.empty();
    }

    private static StartResult cantSee(String counter, String right) {
        String name = Difference.plain(counter);
        return StartResult.unsuitable("the database user isn't allowed to see where the counter " + name
            + " stands, so EventTrail can't be sure that no number is given twice", "Give the user the right " + right + " on " + name + ".");
    }

    /** What the database says about one table. */
    static Shape describe(Connection connection, Database database, String table) throws SQLException {
        boolean mysql = database == Database.MYSQL;
        List<String> lines = new ArrayList<>(firstValues(Sql.rows(connection, mysql ? MYSQL_TABLE : POSTGRESQL_TABLE, table)));
        for (List<String> row : Sql.rows(connection, mysql ? MYSQL_FIELDS : POSTGRESQL_FIELDS, table)) {
            // Older MySQL versions still report a width that means nothing: int(11).
            String type = mysql ? row.get(1).toLowerCase(Locale.ROOT).replaceFirst("int\\(\\d+\\)", "int") : row.get(1);
            lines.add(fieldLine(row.get(0), type, "YES".equals(row.get(2)), row.get(3), row.get(4)));
        }
        lines.addAll(firstValues(Sql.rows(connection, mysql ? MYSQL_RULES : POSTGRESQL_RULES, table)));

        Map<String, List<List<String>>> byName = new LinkedHashMap<>();
        for (List<String> row : Sql.rows(connection, mysql ? MYSQL_INDEXES : POSTGRESQL_INDEXES, table)) {
            byName.computeIfAbsent(row.get(0), name -> new ArrayList<>()).add(row);
        }
        List<IndexShape> indexes = new ArrayList<>();
        byName.forEach((name, fields) -> {
            List<String> first = fields.get(0);
            indexes.add(new IndexShape(name, "yes".equals(first.get(1)), "yes".equals(first.get(2)),
                fields.stream().map(row -> row.get(3)).toList(), first.get(4)));
        });
        return new Shape(lines, indexes);
    }

    static String goodTable(Database database) {
        return database == Database.MYSQL ? "BASE TABLE in InnoDB" : "an ordinary table";
    }

    static String fieldLine(String name, String type, boolean mayBeEmpty, String more, String rule) {
        return "field " + name + ": " + type + (mayBeEmpty ? ", may be empty" : "") + more + (rule == null ? "" : ", compared by " + rule);
    }
}
