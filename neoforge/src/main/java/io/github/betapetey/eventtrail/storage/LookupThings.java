package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.ActionKind;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a lookup's {@code block:}, {@code item:} and {@code mod:} filters read beyond the keys stored with a row (Owner
 * 8:53 PM 12-24, points 7 and 8). Reading only: {@link ThingKeys}, which gives the keys a row is stored with, knows
 * nothing of this, so no stored row or key changes and rows written before are found the same way.
 *
 * <ul>
 *   <li>Opened and closed rows, by the ID of what was opened (what the entry is about): {@code block:} and
 *   {@code item:} by an ID or a quoted name's normal-name IDs, {@code mod:} by its namespace. A quoted name's logged
 *   half stays with the stored name keys.</li>
 *   <li>Break, place and explosion rows for {@code item:}: the block's ID (the {@code bd|} key they already have)
 *   matches a value, or is one of {@link AdvancedQuery#itemBlocks()}, the blocks the game ties to the item.</li>
 * </ul>
 *
 * <p>The same rule twice: {@link #blockMatches}, {@link #itemMatches} and {@link #modMatches} decide one row in Java;
 * {@link #addItemBlockKeys} and {@link OpenedIds} are the same test as SQL. Stateless.</p>
 */
public final class LookupThings {
    private static final String BLOCK_ID_TAG = ThingKeys.Family.BLOCK.idTag();
    /** The numbers of what entries are about, for a list inside a search. The conditions come after it. */
    static final String SUBJECT_NUMBERS = "SELECT one." + BookTables.SUBJECT_NO + " FROM " + BookTables.SUBJECT + " one WHERE ";
    static final String SUBJECT_SERVER = "one." + BookTables.SERVER_NO;
    private static final String ONE_TEXT = "one." + BookTables.SUBJECT_TEXT;
    /** SQLite refuses a condition nested deeper than 1,000, and each OR is one level. */
    static final int MAX_TERMS = 400;

    private LookupThings() {
    }

    /** True when a registry ID is one a value names: an ID value by its rule, a quoted name by its normal-name IDs. */
    public static boolean matchesId(ThingFilter value, String id) {
        return ThingKeys.isKeyableId(id) && value.matchesId(id);
    }

    // ---- one row, in Java

    /** {@code block:} on an opened or closed row, by the ID of what was opened. A row without one matches nothing. */
    static boolean blockMatches(ActionKind action, String subject, ThingFilters filters) {
        return isOpened(action) && matchesAny(filters.blocks(), List.of(), subject);
    }

    /**
     * {@code item:} on an opened or closed row (as {@link #blockMatches}) and on a break, place or explosion row, by
     * the block's ID. Fails like {@link ThingKeys} for a block row whose stored block is missing.
     */
    static boolean itemMatches(ActionKind action, String subject, ThingFilters filters, List<String> itemBlocks) {
        if (isOpened(action)) return matchesAny(filters.items(), itemBlocks, subject);
        if (!ThingFilters.BLOCK_ACTIONS.contains(action)) return false;
        if (subject == null || subject.isBlank()) {
            throw EventTrailQueryException.dataReadFailure(
                    new IllegalArgumentException("Stored subject identity is missing"));
        }
        return matchesAny(filters.items(), itemBlocks, ThingKeys.blockId(subject));
    }

    /** {@code mod:} on an opened or closed row: the namespace of what was opened. */
    static boolean modMatches(ActionKind action, String subject, ThingFilters filters) {
        if (!isOpened(action) || subject == null) return false;
        int colon = subject.indexOf(':');
        return colon > 0 && filters.mods().contains(subject.substring(0, colon));
    }

    private static boolean isOpened(ActionKind action) {
        return action == ActionKind.OPENED_OR_CLOSED;
    }

    private static boolean matchesAny(List<ThingFilter> values, List<String> linked, String id) {
        if (!ThingKeys.isKeyableId(id)) return false;
        if (linked.contains(id)) return true;
        for (ThingFilter value : values) {
            if (value.matchesId(id)) return true;
        }
        return false;
    }

    // ---- the same as SQL: the stored keys of block rows

    /**
     * Adds to {@code item:}'s key terms the block ID keys ({@code bd|}) of the blocks it also finds. Only break, place
     * and explosion rows have such keys.
     */
    static void addItemBlockKeys(ThingFilters filters, List<String> itemBlocks, Set<String> equalKeys,
                                 List<ThingFilter.KeyRange> ranges) {
        for (ThingFilter value : filters.items()) {
            ThingFilter.KeyTerms terms = value.keyTerms(ThingKeys.Family.BLOCK);
            for (String key : terms.equalKeys()) {
                if (ThingKeys.isIdKey(key)) equalKeys.add(key);
            }
            for (ThingFilter.KeyRange range : terms.ranges()) {
                if (isIdRange(range)) ranges.add(range);
            }
        }
        for (String id : itemBlocks) {
            if (ThingKeys.isKeyableId(id)) equalKeys.add(BLOCK_ID_TAG + id);
        }
    }

    /** True for a range on ID keys; a quoted name's own range is on name keys. */
    private static boolean isIdRange(ThingFilter.KeyRange range) {
        return range.lower().startsWith(BLOCK_ID_TAG);
    }

    // ---- the same as SQL: opened and closed rows, by their entry in the block list

    /**
     * The IDs an opened or closed row may have: exact IDs, and LIKE patterns (escape '!') for values with a {@code *}
     * or without a namespace.
     */
    record OpenedIds(List<String> ids, List<String> likes) {
        static final OpenedIds NONE = new OpenedIds(List.of(), List.of());

        OpenedIds {
            ids = List.copyOf(ids);
            likes = List.copyOf(likes);
        }

        boolean isEmpty() {
            return ids.isEmpty() && likes.isEmpty();
        }

        /** The IDs of one family's values; {@code entity:} never reads opened rows. */
        static OpenedIds of(ThingKeys.Family family, ThingFilters filters, List<String> itemBlocks) {
            if (family == ThingKeys.Family.BLOCK) return of(filters.blocks(), List.of());
            if (family == ThingKeys.Family.ITEM) return of(filters.items(), itemBlocks);
            return NONE;
        }

        private static OpenedIds of(List<ThingFilter> values, List<String> linked) {
            Set<String> ids = new LinkedHashSet<>();
            Set<String> likes = new LinkedHashSet<>();
            for (ThingFilter value : values) {
                ThingFilter.KeyTerms terms = value.keyTerms(ThingKeys.Family.BLOCK);
                for (String key : terms.equalKeys()) {
                    if (ThingKeys.isIdKey(key)) ids.add(key.substring(ThingKeys.TAG_LENGTH));
                }
                for (ThingFilter.KeyRange range : terms.ranges()) {
                    // The tag holds no character LIKE escapes, so it is the pattern's first characters too.
                    if (isIdRange(range)) likes.add(range.like().substring(ThingKeys.TAG_LENGTH));
                }
            }
            for (String id : linked) {
                if (ThingKeys.isKeyableId(id)) ids.add(id);
            }
            return new OpenedIds(List.copyOf(ids), List.copyOf(likes));
        }

        /**
         * {@code (<the entry's text is one of the IDs> OR (<it has no block properties> AND <it is LIKE a pattern>))}
         * on the list of what entries are about. {@code byHash} compares the exact IDs by the list's unique hash (its index);
         * its parameters are bytes, for {@link ListRead} only. An opened row's text is a plain ID, never a block state
         * with properties, so leaving those entries out only shortens the list.
         */
        void appendTo(StringBuilder sql, List<Object> params, AbstractJdbcStorage storage, boolean byHash) {
            sql.append('(');
            if (!ids.isEmpty()) {
                String parameter = byHash ? "?" : storage.listTextParameterSql();
                sql.append(byHash ? "one." + BookTables.SUBJECT_SHA256 : ONE_TEXT).append(" IN (");
                for (int index = 0; index < ids.size(); index++) {
                    sql.append(index == 0 ? parameter : ", " + parameter);
                    params.add(byHash ? AbstractJdbcStorage.blockHash(ids.get(index)) : ids.get(index));
                }
                sql.append(')');
            }
            if (!likes.isEmpty()) {
                sql.append(ids.isEmpty() ? "(" : " OR (").append(ONE_TEXT + " NOT LIKE '%[%' AND (");
                for (int index = 0; index < likes.size(); index++) {
                    if (index > 0) sql.append(" OR ");
                    sql.append(storage.exactNameLikeSql(ONE_TEXT));
                    params.add(likes.get(index));
                }
                sql.append("))");
            }
            sql.append(')');
        }
    }

    /** One read of list ids: binds the parameters (a hash as bytes) and reads the first column. */
    record ListRead(PreparedStatement statement, List<Object> params) {
        List<Long> ids() throws SQLException {
            int index = 1;
            for (Object value : params) {
                if (value instanceof byte[] hash) statement.setBytes(index++, hash);
                else if (value instanceof Long number) statement.setLong(index++, number);
                else statement.setString(index++, String.valueOf(value));
            }
            List<Long> ids = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) ids.add(result.getLong(1));
            }
            return ids;
        }
    }

    // ---- the same as SQL: the necessary condition of the Java-checked search

    /**
     * {@code (column, LIKE pattern)} terms of the IDs the values name, for a stored text that is the ID followed by one
     * of {@code suffixes}. Unlike a quoted name's logged half, its normal-name IDs can narrow, so the terms are always
     * complete: a row of this kind that matches none of them cannot match, and no terms at all means no row can. Null
     * for more than {@value #MAX_TERMS} terms: too long a condition for SQLite, so the rows are not narrowed.
     */
    static List<String[]> idTerms(List<ThingFilter> values, List<String> linked, List<String> suffixes) {
        List<String[]> terms = new ArrayList<>();
        for (ThingFilter value : values) {
            for (String pattern : value.idLikePatterns("", suffixes)) terms.add(term(pattern));
            for (String id : value.normalIds()) addExact(terms, id, suffixes);
        }
        for (String id : linked) addExact(terms, id, suffixes);
        return terms.size() > MAX_TERMS ? null : terms;
    }

    private static void addExact(List<String[]> terms, String id, List<String> suffixes) {
        for (String suffix : suffixes) terms.add(term(ThingFilter.likeLiteral(id) + suffix));
    }

    private static String[] term(String pattern) {
        return new String[]{EntrySql.ABOUT, pattern};
    }
}
