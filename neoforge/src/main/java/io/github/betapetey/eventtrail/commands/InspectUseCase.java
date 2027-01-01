package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.commands.investigation.PlayerInvestigationRegistry;
import io.github.betapetey.eventtrail.commands.investigation.PlayerInvestigationRegistry.RequestTransition;
import io.github.betapetey.eventtrail.commands.presentation.AuditEntryPresenter;
import io.github.betapetey.eventtrail.commands.presentation.ExplosionVerdicts;
import io.github.betapetey.eventtrail.commands.presentation.InspectResultsView;
import io.github.betapetey.eventtrail.commands.presentation.SelfTurnedRows;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-thread inspect workflow. Minecraft events and chat messages remain in
 * the adapter; this service owns state transitions, query facts, and paging.
 */
final class InspectUseCase {
    /**
     * The most rows one inspect shows (the newest ones); the query reads one more to tell whether older rows exist.
     * With the usual five rows a page that's twenty pages, more than anybody turns by hand, and a click on a busy block
     * stays quick. Whoever needs older rows asks with a lookup, which can narrow them down.
     */
    static final int ROW_CAP = 100;
    /**
     * How far back an inspect reads when entries that aren't shown ({@link SelfTurnedRows}) take up the newest ones. A melon
     * stem gets one with every harvest, and whoever planted it should still be found.
     */
    static final int READ_CAP = 6_400;

    private final PlayerInvestigationRegistry<InspectSnapshot, ?> sessions;
    private final AuditEntryPresenter presenter;

    InspectUseCase(
            PlayerInvestigationRegistry<InspectSnapshot, ?> sessions,
            AuditEntryPresenter presenter) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    ToggleResult toggle(UUID playerId, boolean ready) {
        if (!ready) return ToggleResult.NOT_READY;
        return sessions.flipInspecting(playerId).inspecting()
                ? ToggleResult.ENABLED
                : ToggleResult.DISABLED;
    }

    StartResult plan(
            UUID playerId,
            ResourceLocation dimensionId,
            BlockPos position,
            boolean permitted,
            boolean ready) {
        Objects.requireNonNull(playerId, "playerId");
        if (!permitted) {
            sessions.revokeInspect(playerId);
            return StartResult.failure(StartStatus.PERMISSION_DENIED);
        }
        if (!ready) return StartResult.failure(StartStatus.NOT_READY);
        Optional<RequestTransition> transition = sessions.planInspect(playerId);
        if (transition.isEmpty()) return StartResult.failure(StartStatus.NOT_INSPECTING);
        return StartResult.ready(new QueryRequest(
                transition.orElseThrow(),
                Objects.requireNonNull(dimensionId, "dimensionId"),
                Objects.requireNonNull(position, "position").immutable()));
    }

    boolean admit(QueryRequest request) {
        return sessions.admit(requireRequest(request).transition());
    }

    /**
     * The block's newest rows, up to {@link #ROW_CAP} + 1: the one extra row only tells whether older rows exist
     * (pg-timeout-text-01 item 4); it is never shown.
     */
    List<TrailEntry> execute(QueryRequest request, PositionHistoryQuery query) {
        QueryRequest current = requireRequest(request);
        return List.copyOf(Objects.requireNonNull(query, "query").query(
                current.position(), current.dimensionId(), ROW_CAP + 1));
    }

    /** "Showing the newest 100 entries; ...": the line after the entries when the block has more than the cap. */
    static String olderEntriesNote() {
        return olderEntriesNote(ROW_CAP);
    }

    /** Fewer than the cap only if {@link #READ_CAP} was reached among entries that aren't shown. */
    private static String olderEntriesNote(int shown) {
        return (shown == 0 ? "The newest entries aren't shown" : "Showing the newest " + shown + " entries")
                + "; older entries exist. "
                + "Use /eventtrail lookup for the full history.";
    }

    /**
     * Explosion split (design-02 3.2; Advisor M-6 d, e): the inspect query plus the verdicts of the explosions
     * stored in parts among its rows, read here on the query thread, so later pages render the stored snapshot on
     * the server thread with no storage read. The id mark is taken before the rows, so a verdict counts only part
     * rows that existed when the inspect began (it can only err towards INCOMPLETE). A failed mark or verdict read
     * leaves those rows "completeness not checked"; it never fails the inspect.
     *
     * @param reader null when the storage cannot read part rows
     */
    InspectRows executeWithVerdicts(
            QueryRequest request,
            PositionHistoryQuery query,
            ExplosionVerdicts.PartReader reader,
            IdMark mark) {
        // "Query: N ms" (Owner 8:15 PM 11-22): the id mark, the rows and the verdicts, as lookup times its query.
        long started = System.nanoTime();
        Long idMark = null;
        if (reader != null && mark != null) {
            try {
                idMark = mark.capture();
            } catch (Exception | LinkageError failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                idMark = null;
            }
        }
        int limit = ROW_CAP + 1;
        List<TrailEntry> read = execute(request, query);
        List<TrailEntry> shown = SelfTurnedRows.shown(read);
        while (shown.size() <= ROW_CAP && read.size() >= limit && limit < READ_CAP) {
            limit = Math.min(READ_CAP, limit * 4);
            read = query.query(request.position(), request.dimensionId(), limit);
            shown = SelfTurnedRows.shown(read);
        }
        boolean olderEntriesExist = shown.size() > ROW_CAP || read.size() >= limit;
        List<TrailEntry> records = shown.size() > ROW_CAP ? shown.subList(0, ROW_CAP) : shown;
        ExplosionVerdicts verdicts = idMark == null
                ? ExplosionVerdicts.none()
                : ExplosionVerdicts.read(records, reader, idMark);
        long queryMillis = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return new InspectRows(records, verdicts, queryMillis, olderEntriesExist);
    }

    Completion complete(
            QueryRequest request,
            InspectRows rows,
            boolean permitted,
            int perPage) {
        Objects.requireNonNull(rows, "rows");
        return complete(request, rows.records(), rows.verdicts(), rows.queryMillis(), rows.olderEntriesExist(),
                permitted, perPage);
    }

    /** Rows as {@link #execute} reads them: more than {@link #ROW_CAP} means older rows exist. */
    Completion complete(
            QueryRequest request,
            List<TrailEntry> records,
            boolean permitted,
            int perPage) {
        return complete(request, records, ExplosionVerdicts.none(), 0L, false, permitted, perPage);
    }

    private Completion complete(
            QueryRequest request,
            List<TrailEntry> records,
            ExplosionVerdicts verdicts,
            long queryMillis,
            boolean olderEntriesExist,
            boolean permitted,
            int perPage) {
        QueryRequest current = requireRequest(request);
        if (!sessions.isPending(current.transition())) return Completion.stale();
        if (!permitted) {
            sessions.revokeInspect(current.transition().playerId());
            return Completion.failure(CompletionStatus.PERMISSION_DENIED);
        }
        boolean older = olderEntriesExist || records.size() > ROW_CAP;
        List<TrailEntry> snapshotRows = List.copyOf(records.size() > ROW_CAP ? records.subList(0, ROW_CAP) : records);
        // With older entries unread, nobody can say that there's nothing about this block.
        if (snapshotRows.isEmpty() && !older) {
            if (!sessions.fail(current.transition())) return Completion.stale();
            return Completion.failure(CompletionStatus.EMPTY);
        }
        InspectSnapshot snapshot = new InspectSnapshot(
                current.dimensionId(), current.position(), snapshotRows, verdicts, queryMillis, older);
        if (!sessions.publishInspect(current.transition(), snapshot)) return Completion.stale();
        return Completion.page(view(snapshot, 1, perPage));
    }

    /** One page of the snapshot, with the older-entries line when the block has more rows than the cap. */
    private InspectResultsView view(InspectSnapshot snapshot, int requestedPage, int perPage) {
        InspectResultsView view = presenter.inspect(
                snapshot.dimensionId(), snapshot.position(), snapshot.records(), requestedPage, perPage,
                snapshot.verdicts(), snapshot.queryMillis());
        return snapshot.olderEntriesExist()
                ? view.withOlderEntriesNote(Optional.of(olderEntriesNote(snapshot.records().size())))
                : view;
    }

    Completion page(UUID playerId, int requestedPage, boolean permitted, int perPage) {
        Objects.requireNonNull(playerId, "playerId");
        if (!permitted) {
            sessions.revokeInspect(playerId);
            return Completion.failure(CompletionStatus.PERMISSION_DENIED);
        }
        InspectSnapshot snapshot = sessions.inspectSnapshot(playerId).orElse(null);
        if (snapshot == null || snapshot.records().isEmpty() && !snapshot.olderEntriesExist()) {
            return Completion.failure(CompletionStatus.EMPTY);
        }
        try {
            return Completion.page(view(snapshot, requestedPage, perPage));
        } catch (IllegalArgumentException invalidPage) {
            return Completion.failure(CompletionStatus.INVALID_PAGE);
        }
    }

    /** The inspect query failed (it did not finish): the page reply then says so (pg-timeout-text-01). */
    boolean fail(QueryRequest request) {
        return sessions.failSearch(requireRequest(request).transition());
    }

    boolean revalidate(UUID playerId, boolean permitted) {
        if (permitted) return sessions.isInspecting(playerId);
        sessions.revokeInspect(playerId);
        return false;
    }

    private static QueryRequest requireRequest(QueryRequest request) {
        return Objects.requireNonNull(request, "request");
    }

    @FunctionalInterface
    interface PositionHistoryQuery {
        List<TrailEntry> query(BlockPos position, ResourceLocation dimensionId, int limit);
    }

    /** The storage's id high-water mark (AdvancedLogStorage.captureHighWaterMark). */
    @FunctionalInterface
    interface IdMark {
        long capture() throws Exception;
    }

    /**
     * The inspect rows (at most {@link #ROW_CAP}), the verdicts read with them, the query's time in ms, and whether
     * the block has older rows than those.
     */
    record InspectRows(List<TrailEntry> records, ExplosionVerdicts verdicts, long queryMillis,
            boolean olderEntriesExist) {
        InspectRows {
            records = List.copyOf(records);
            verdicts = Objects.requireNonNull(verdicts, "verdicts");
            if (queryMillis < 0L) throw new IllegalArgumentException("queryMillis cannot be negative");
        }

        InspectRows(List<TrailEntry> records, ExplosionVerdicts verdicts, long queryMillis) {
            this(records, verdicts, queryMillis, false);
        }

        InspectRows(List<TrailEntry> records, ExplosionVerdicts verdicts) {
            this(records, verdicts, 0L);
        }
    }

    record QueryRequest(
            RequestTransition transition,
            ResourceLocation dimensionId,
            BlockPos position) {
        QueryRequest {
            transition = Objects.requireNonNull(transition, "transition");
            dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
            position = Objects.requireNonNull(position, "position").immutable();
        }
    }

    /**
     * The published inspect history; {@code queryMillis} is the first query's time, shown on every page;
     * {@code olderEntriesExist}: the block has older rows than these, so every page says so.
     */
    record InspectSnapshot(
            ResourceLocation dimensionId,
            BlockPos position,
            List<TrailEntry> records,
            ExplosionVerdicts verdicts,
            long queryMillis,
            boolean olderEntriesExist) {
        InspectSnapshot {
            dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
            position = Objects.requireNonNull(position, "position").immutable();
            records = List.copyOf(records);
            verdicts = Objects.requireNonNull(verdicts, "verdicts");
            if (queryMillis < 0L) throw new IllegalArgumentException("queryMillis cannot be negative");
        }

        InspectSnapshot(
                ResourceLocation dimensionId,
                BlockPos position,
                List<TrailEntry> records,
                ExplosionVerdicts verdicts,
                long queryMillis) {
            this(dimensionId, position, records, verdicts, queryMillis, false);
        }

        InspectSnapshot(
                ResourceLocation dimensionId,
                BlockPos position,
                List<TrailEntry> records,
                ExplosionVerdicts verdicts) {
            this(dimensionId, position, records, verdicts, 0L);
        }

        /** A snapshot without verdicts: every row of an explosion stored in parts reads "not checked". */
        InspectSnapshot(ResourceLocation dimensionId, BlockPos position, List<TrailEntry> records) {
            this(dimensionId, position, records, ExplosionVerdicts.none());
        }
    }

    record StartResult(StartStatus status, QueryRequest request) {
        static StartResult ready(QueryRequest request) {
            return new StartResult(StartStatus.READY, Objects.requireNonNull(request));
        }

        static StartResult failure(StartStatus status) {
            if (status == StartStatus.READY) throw new IllegalArgumentException("READY needs a request");
            return new StartResult(Objects.requireNonNull(status), null);
        }

        boolean ready() {
            return status == StartStatus.READY && request != null;
        }
    }

    record Completion(CompletionStatus status, InspectResultsView view) {
        static Completion page(InspectResultsView view) {
            return new Completion(CompletionStatus.PAGE, Objects.requireNonNull(view));
        }

        static Completion stale() {
            return failure(CompletionStatus.STALE);
        }

        static Completion failure(CompletionStatus status) {
            if (status == CompletionStatus.PAGE) throw new IllegalArgumentException("PAGE needs a view");
            return new Completion(Objects.requireNonNull(status), null);
        }

        boolean hasPage() {
            return status == CompletionStatus.PAGE && view != null;
        }
    }

    enum ToggleResult { ENABLED, DISABLED, NOT_READY }

    enum StartStatus { READY, NOT_INSPECTING, PERMISSION_DENIED, NOT_READY }

    enum CompletionStatus { PAGE, EMPTY, INVALID_PAGE, PERMISSION_DENIED, STALE }
}
