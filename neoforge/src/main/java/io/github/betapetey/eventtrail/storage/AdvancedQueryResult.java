package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.TrailEntry;

import java.util.List;

/**
 * One lookup page. {@code searchedBackTo} is null for a complete result. A search that ran out of time after checking
 * some rows (search-partial-f1-01, Owner 9:47 PM 12-02) gives a partial result instead: {@code total},
 * {@code totalPages} and the page cover only the rows found so far, and every entry newer than {@code searchedBackTo}
 * (epoch milliseconds) was checked. Of the entries at that very millisecond, some may not have been; older rows were NOT
 * searched.
 */
public record AdvancedQueryResult(
        long total,
        List<TrailEntry> entries,
        int page,
        int totalPages,
        Long searchedBackTo
) {
    /** A complete result. */
    public AdvancedQueryResult(long total, List<TrailEntry> entries, int page, int totalPages) {
        this(total, entries, page, totalPages, null);
    }

    /** True when the search checked every row in range. */
    public boolean complete() {
        return searchedBackTo == null;
    }
}
