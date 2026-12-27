package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.storage.BookTables.Database;
import io.github.betapetey.eventtrail.util.EventTrailFailure;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * How the start ended, with the words for the admin: the server log has them as one message, and /eventtrail status has the
 * same two parts. They never hold a driver's own words: those can carry the connection's address, a user name or a part of an
 * entry.
 *
 * @param what what was found, and that nothing is recorded
 * @param advice what the admin can do; empty if the log can be used
 * @param notices things that don't stop EventTrail but that the admin should know, one line of the server log each
 * @param connectionSetting only on PostgreSQL and only if ready: a statement that has to be the first one on every connection
 *     to the log, so that our names always mean the tables that this start has looked at
 */
public record StartResult(Outcome outcome, Reason reason, String what, String advice, List<String> notices, Optional<String> connectionSetting) {
    public enum Outcome {
        /** A new, empty log was made. */
        MADE_NEW,
        /** The log was there and is as it should be. */
        ALREADY_OURS,
        /** This database isn't used, and trying again changes nothing. */
        REFUSED,
        /** Something went wrong, and nothing was made. It may be tried again. */
        FAILED
    }

    public enum Reason { NONE, OLDER, NEWER, NOT_OURS, INCOMPLETE, CHANGED, UNSUITABLE, SAFETY, BUSY, ERROR }

    private static final String UNTOUCHED = " EventTrail wrote nothing into it, and it doesn't convert or repair logs.";
    private static final String NOT_RECORDING = " EventTrail isn't recording now. The Minecraft server goes on running.";
    private static final String NEW_SQLITE = "If you still want the old entries, keep this log. For a new, empty one, stop the server and move"
        + " the folder \"eventtrail\" out of the world folder.";
    private static final String NEW_SHARED = "If you still want the old entries, keep this database. For a new log, give EventTrail"
        + " a new, empty database in its settings.";

    public StartResult {
        notices = List.copyOf(notices);
    }

    private StartResult(Outcome outcome, Reason reason, String what, String advice) {
        this(outcome, reason, what, advice, List.of(), Optional.empty());
    }

    /** The whole text for the server log. */
    public String message() {
        return advice.isEmpty() ? what : what + " " + advice;
    }

    /** The same words for /eventtrail status. */
    EventTrailFailure failure(String backend) {
        return new EventTrailFailure(
            outcome == Outcome.REFUSED ? EventTrailFailure.Code.STORAGE_LOG_REFUSED : EventTrailFailure.Code.STORAGE_SCHEMA_INIT_FAILED,
            EventTrailFailure.Phase.SCHEMA_INITIALIZATION, EventTrailFailure.Backend.fromLabel(backend), EventTrailFailure.FileRole.UNKNOWN,
            null, new EventTrailFailure.Words(what, advice));
    }

    StartResult forConnections(String setting) {
        return new StartResult(outcome, reason, what, advice, notices, Optional.of(setting));
    }

    public boolean ready() {
        return outcome == Outcome.MADE_NEW || outcome == Outcome.ALREADY_OURS;
    }

    static StartResult madeNew() {
        return new StartResult(Outcome.MADE_NEW, Reason.NONE, "EventTrail made a new, empty log.", "");
    }

    static StartResult alreadyOurs(List<String> notices) {
        return new StartResult(Outcome.ALREADY_OURS, Reason.NONE, "EventTrail goes on with its log.", "", notices, Optional.empty());
    }

    static StartResult older(Database database) {
        if (database != Database.SQLITE) {
            return refused(Reason.OLDER, "This log is from an older EventTrail.", database);
        }
        // A tool that writes a log out as statements and builds it up again leaves out the numbers at the beginning of the file.
        return refused(Reason.OLDER, "This log is from an older EventTrail, or it was rebuilt by a tool.", database)
            .and("If a tool rebuilt it, put the file from your backup back instead.");
    }

    static StartResult newer(Database database) {
        return refused(Reason.NEWER, "This log is from a newer EventTrail. Update EventTrail to go on with it.", database);
    }

    static StartResult notOurs() {
        return refused(Reason.NOT_OURS, "The file eventtrail.db isn't a log of this EventTrail. It's damaged, from another program"
            + " or from an older EventTrail.", Database.SQLITE)
            .and("If this was the very first start, for example before a power cut, the file never held an entry: you can move the folder away.");
    }

    private StartResult and(String sentence) {
        return new StartResult(outcome, reason, what, advice + " " + sentence, notices, connectionSetting);
    }

    /**
     * On PostgreSQL: there are logs in other schemas, but a new one would be made in {@code first}, or nowhere if it's null.
     *
     * @param logs every other schema with a log, and whether that one is from an older EventTrail
     */
    static StartResult inAnotherSchema(Map<String, Boolean> logs, String first) {
        boolean several = logs.size() > 1;
        if (!logs.containsValue(false)) {
            String names = logs.keySet().stream().map(StartResult::quoted).collect(Collectors.joining(", "));
            return refused(Reason.OLDER, several ? "The schemas " + names + " hold logs from an older EventTrail."
                : "The schema " + names + " holds a log from an older EventTrail.", Database.POSTGRESQL);
        }
        String names = logs.entrySet().stream().map(log -> quoted(log.getKey()) + (log.getValue() ? " (from an older EventTrail)" : ""))
            .collect(Collectors.joining(", "));
        String here = first == null ? "has no schema to work in" : "works in the schema " + quoted(first) + " first";
        return new StartResult(Outcome.REFUSED, Reason.UNSUITABLE, "This database already holds "
            + (several ? "logs of EventTrail in the schemas " : "a log of EventTrail in the schema ") + names + ", but the database user " + here
            + ". A new log would be empty and hide " + (several ? "them" : "the other one") + ", so EventTrail made and changed nothing." + NOT_RECORDING,
            (several ? "Find out which of them is the right one. To go on with it, let the database user use its schema"
                : "To go on with that log, let the database user use the schema " + names)
            + " and put it first in the user's search path. For a new log, give EventTrail a database of its own.");
    }

    private static String quoted(String schema) {
        return "\"" + Difference.plain(schema) + "\"";
    }

    static StartResult differs(Difference difference, Database database) {
        if (!difference.incomplete()) {
            return refused(Reason.CHANGED, "This log was changed from outside: " + difference.words() + ".", database);
        }
        return refused(Reason.INCOMPLETE, "This log is incomplete: " + difference.words() + "."
            + (database == Database.MYSQL ? leftOver() : ""), database);
    }

    /** MySQL can't take back a table, so a start that breaks off leaves some. */
    static StartResult halfMade(String cause) {
        return new StartResult(Outcome.REFUSED, Reason.INCOMPLETE, "EventTrail couldn't finish making its tables on MySQL (" + cause + ")."
            + leftOver() + " The next start will refuse this database, because EventTrail doesn't repair logs." + NOT_RECORDING,
            "Give EventTrail a new, empty database in its settings, or remove these tables yourself.");
    }

    private static String leftOver() {
        return " A start may have been interrupted while it made the tables. The table " + VersionMarker.TABLE
            + " and tables whose names begin with eventtrail_book_ may be left over.";
    }

    /** @param advice what the admin can do, a whole sentence */
    static StartResult unsuitable(String words, String advice) {
        return new StartResult(Outcome.REFUSED, Reason.UNSUITABLE, "EventTrail can't keep its log here: " + words
            + ". It made and changed nothing." + NOT_RECORDING, advice);
    }

    /** {@code words} are the other check's own. */
    static StartResult unsafe(String words) {
        return new StartResult(Outcome.REFUSED, Reason.SAFETY, words + NOT_RECORDING, "Put that right, then start the server again.");
    }

    /** The same for the journal beside a SQLite file. */
    static StartResult unsafeJournal(String words) {
        return unsafeJournal(words, EventTrailFailure.Code.SQLITE_UNEXPECTED_JOURNAL.action());
    }

    static StartResult unsafeJournal(String words, String advice) {
        return new StartResult(Outcome.REFUSED, Reason.SAFETY, words + NOT_RECORDING, advice);
    }

    static StartResult busy() {
        return new StartResult(Outcome.FAILED, Reason.BUSY, "Another program or another server is using EventTrail's log right now."
            + NOT_RECORDING, "Wait until the other one is done, or stop it. If EventTrail doesn't go on by itself after that, start this server again.");
    }

    static StartResult unreadableFile() {
        return new StartResult(Outcome.FAILED, Reason.ERROR, "EventTrail can't read its log." + NOT_RECORDING,
            "Make sure that the server may read and write the folder \"eventtrail\" in the world folder.");
    }

    static StartResult error(Exception error) {
        return new StartResult(Outcome.FAILED, Reason.ERROR, "EventTrail couldn't open or make its log (" + cause(error) + ")." + NOT_RECORDING,
            "Start the server again. If it happens again, report it with this message.");
    }

    /** Which error it was, without the driver's text. */
    static String cause(Exception error) {
        if (error instanceof SQLException sql) {
            String state = sql.getSQLState();
            return "database error " + sql.getErrorCode() + (state != null && state.matches("[0-9A-Z]{5}") ? ", state " + state : "");
        }
        return "internal error " + error.getClass().getSimpleName();
    }

    private static StartResult refused(Reason reason, String what, Database database) {
        return new StartResult(Outcome.REFUSED, reason, what + UNTOUCHED + NOT_RECORDING,
            database == Database.SQLITE ? NEW_SQLITE : NEW_SHARED);
    }
}
