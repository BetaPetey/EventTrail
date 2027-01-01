package io.github.betapetey.eventtrail.commands.presentation;

import java.util.List;
import java.util.Objects;

/**
 * Complete immutable structured-lookup presentation. {@code hidden}: how many entries of this page aren't among the rows
 * ({@link SelfTurnedRows}).
 */
public record LookupResultsView(
        LookupSummaryView summary,
        List<AuditRowView> rows,
        PagePosition navigation,
        int hidden) {
    public LookupResultsView {
        summary = Objects.requireNonNull(summary, "summary");
        rows = List.copyOf(rows);
        navigation = Objects.requireNonNull(navigation, "navigation");
        if (hidden < 0) throw new IllegalArgumentException("hidden cannot be negative");
    }

    /** Every entry of the page is among the rows. */
    public LookupResultsView(LookupSummaryView summary, List<AuditRowView> rows, PagePosition navigation) {
        this(summary, rows, navigation, 0);
    }
}
