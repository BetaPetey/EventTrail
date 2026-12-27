package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.util.Optional;

/**
 * What the storage writes into the server log, one line each. No line holds a password, an address, a database's own
 * message or anything a player wrote.
 */
final class StorageLogText {
    private static final int LONGEST_SERVER_ID = 64;
    /** For entries that wait on the disk. The next start doesn't write them without the disk spool, or if it refuses the file. */
    static final String WRITTEN_LATER = "The next start writes them if the disk spool is on and its file can be used.";

    /** The end of the three lines below: what never got in. */
    private static final String NEVER_ACCEPTED = "Never accepted: {} because too many were waiting, {} because they needed too much memory,"
        + " {} because the entry itself was too big or failed EventTrail's check.";

    /** INFO. A script reads this line. Values: database, stored, the three numbers. */
    static final String CLOSED_ALL_STORED = "{}: the log is closed, and everything accepted is in it (entries: {}). " + NEVER_ACCEPTED;

    /** INFO. Values: database, stored, accepted, waiting on disk, the three numbers. */
    static final String CLOSED_SOME_ON_DISK = "{}: the log is closed. {} of {} accepted entries are in it, and {} wait on disk. "
        + WRITTEN_LATER + " " + NEVER_ACCEPTED;

    /**
     * ERROR. Values: database, not settled, their bytes, thrown away at the stop, given up for good, the part "N in doubt (...), "
     * or an empty text, refused, the three numbers.
     */
    static final String CLOSED_NOT_ALL_STORED = "{}: the log is closed, but NOT everything is in it. When the time for closing was over,"
        + " {} accepted entries (about {} bytes) weren't known to be stored; the writer may still store or report them."
        + " Also: {} thrown away at the stop and {} given up for good, both without the database's answer,"
        + " {}{} refused because the writer had stopped or the storage was closing. " + NEVER_ACCEPTED
        + " The database can still hold entries of a save whose outcome is unclear.";

    private StorageLogText() {
    }

    /** Entries refused since the start, by the limit that refused them. */
    record Refused(long tooManyWaiting, long tooMuchWaiting, long tooBigOrInvalid) {
        private String text() {
            if (tooManyWaiting == 0L && tooMuchWaiting == 0L && tooBigOrInvalid == 0L) {
                return "None were refused for their number or size.";
            }
            return "Not logged since the start: " + tooManyWaiting + " because too many were waiting, " + tooMuchWaiting
                    + " because the waiting ones took too much memory, " + tooBigOrInvalid
                    + " because the entry itself was too big or not valid.";
        }
    }

    static String opening(String backend, String serverId) {
        return "EventTrail is opening its " + database(backend) + " for the server ID \""
                + EventTrailDiagnostics.sanitizeLogValue(serverId, LONGEST_SERVER_ID) + "\".";
    }

    static String questionFailed(String backend, EventTrailQueryException.Category category, Throwable cause) {
        String reason = switch (category) {
            case STORAGE_UNAVAILABLE -> "the database can't be reached";
            case TIMEOUT -> "it took too long and was stopped";
            case DATA_READ_FAILURE -> "a stored entry can't be read";
            case QUERY_FAILURE -> "the database reported an error";
        };
        return "A search in EventTrail's " + database(backend) + " failed: " + reason + " (" + safe(cause) + ").";
    }

    static String deletingFailed(String backend, Throwable cause) {
        return "EventTrail couldn't delete old entries from its " + database(backend) + " (" + safe(cause) + ").";
    }

    /** For the end of a whole round of deleting, however it ended. Empty if nothing was deleted. */
    static Optional<String> deletedOld(String backend, long entries) {
        if (entries <= 0L) return Optional.empty();
        return Optional.of("EventTrail deleted " + entries + " old " + (entries == 1L ? "entry" : "entries")
                + " from its " + database(backend) + ".");
    }

    static String closing(String backend, long waiting, long mostSeconds) {
        return "EventTrail is closing its " + database(backend) + ". Entries still to be written: " + waiting
                + ". Writing them stops after " + mostSeconds + " seconds at most; closing the rest can take a little longer.";
    }

    static String closedAllWritten(String backend, long written, Refused refused) {
        return "EventTrail closed its " + database(backend) + ". Entries written: " + written + ", none left over. "
                + refused.text();
    }

    static String closedSomeWaiting(String backend, long written, long accepted, long onDisk, Refused refused) {
        return "EventTrail closed its " + database(backend) + ". Entries written: " + written + " of " + accepted
                + ". Kept on disk: " + onDisk + ". " + (onDisk > 0L ? WRITTEN_LATER + " " : "") + refused.text();
    }

    private static String database(String backend) {
        String label = EventTrailDiagnostics.stableStorageBackendLabel(backend);
        return "Storage".equals(label) ? "database" : label + " database";
    }

    private static String safe(Throwable cause) {
        return EventTrailDiagnostics.safeFailureSummary(cause);
    }
}
