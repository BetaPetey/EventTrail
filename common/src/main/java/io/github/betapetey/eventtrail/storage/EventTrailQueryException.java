package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

/**
 * Explicit failure from an EventTrail investigation read. This prevents database
 * errors from being indistinguishable from successful zero-row searches.
 */
public final class EventTrailQueryException extends RuntimeException {
    public enum Category {
        STORAGE_UNAVAILABLE,
        TIMEOUT,
        DATA_READ_FAILURE,
        QUERY_FAILURE
    }

    private final Category category;
    /** TIMEOUT only: the configured database.queryTimeoutSeconds when the failure was classified; 0 when unknown. */
    private final int timeLimitSeconds;

    private EventTrailQueryException(Category category, String message, Throwable cause) {
        this(category, message, cause, 0);
    }

    private EventTrailQueryException(Category category, String message, Throwable cause, int timeLimitSeconds) {
        super(message, cause);
        this.category = category;
        this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
    }

    public Category getCategory() {
        return category;
    }

    /** The search the safe text is for: only the TIMEOUT advice differs (lookup filters vs. an inspect retry). */
    public enum Search {
        LOOKUP,
        INSPECT
    }

    /** The safe text for a lookup. */
    public String getSafeUserMessage() {
        return getSafeUserMessage(Search.LOOKUP);
    }

    public String getSafeUserMessage(Search search) {
        return switch (category) {
            case STORAGE_UNAVAILABLE ->
                    "EventTrail could not complete the lookup because the database is unavailable. " +
                            "Try again shortly or check /eventtrail status.";
            // Owner 9:11 PM 12-02: a timed-out search must say plainly that it did not finish, never read as
            // "no results" ("nobody did it"). The first sentence is the same for every search; only the advice
            // differs, as an inspect has no time range or filters to narrow.
            case TIMEOUT -> "EventTrail search did not finish"
                    + (timeLimitSeconds > 0 ? " (" + timeLimitSeconds + " s time limit)" : "")
                    + ", so no results are shown. This does NOT mean nothing happened. "
                    + (search == Search.INSPECT
                    ? "Try again, or use /eventtrail lookup with a shorter time range."
                    : "Try a shorter time range or fewer filters.");
            case DATA_READ_FAILURE ->
                    "EventTrail could not read the requested log data. Check the server logs.";
            case QUERY_FAILURE -> "EventTrail could not complete the lookup. Check the server logs.";
        };
    }

    static EventTrailQueryException storageUnavailable(Throwable cause) {
        return new EventTrailQueryException(
                Category.STORAGE_UNAVAILABLE, "EventTrail storage is unavailable for queries", cause);
    }

    static EventTrailQueryException dataReadFailure(Throwable cause) {
        return new EventTrailQueryException(
                Category.DATA_READ_FAILURE, "EventTrail could not decode a stored log row", cause);
    }

    /** Classifies with the configured database.queryTimeoutSeconds, which every lookup read uses as its time limit. */
    static EventTrailQueryException classify(Throwable error, boolean storageReady) {
        return classify(error, storageReady, EventTrailConfig.DATABASE_QUERY_TIMEOUT_SECONDS.get());
    }

    /** {@code timeLimitSeconds} is the read's time limit, shown in the TIMEOUT text; 0 or less leaves it out. */
    static EventTrailQueryException classify(Throwable error, boolean storageReady, int timeLimitSeconds) {
        EventTrailQueryException existing = find(error);
        if (existing != null) return existing;

        Throwable cause = unwrapAsync(error);
        if (EventTrailDiagnostics.isReadTimeout(cause)) {
            return new EventTrailQueryException(
                    Category.TIMEOUT, "EventTrail database query timed out", cause, timeLimitSeconds);
        }
        if (EventTrailDiagnostics.isConnectionOutage(cause) ||
                cause instanceof RejectedExecutionException || !storageReady) {
            return storageUnavailable(cause);
        }
        return new EventTrailQueryException(Category.QUERY_FAILURE, "EventTrail database query failed", cause);
    }

    public static EventTrailQueryException find(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 30) {
            if (current instanceof EventTrailQueryException queryException) return queryException;
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
        }
        return null;
    }

    public static String safeUserMessage(Throwable error) {
        EventTrailQueryException queryException = find(error);
        return queryException == null
                ? "EventTrail could not complete the lookup. Check the server logs."
                : queryException.getSafeUserMessage();
    }

    private static Throwable unwrapAsync(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while ((current instanceof ExecutionException || current instanceof CompletionException) &&
                current.getCause() != null && current.getCause() != current && depth++ < 30) {
            current = current.getCause();
        }
        return current;
    }

}
