package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.ActorTexts;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Tells the server's log what went wrong at an explosion. One broken mod can fail at every explosion, so each kind of
 * trouble writes at most one line a minute. Each kind counts for itself, or a frequent one would hide a rare one.
 * Server thread only.
 */
final class ExplosionFailureLog {
    static final long PAUSE_NANOS = TimeUnit.MINUTES.toNanos(1);

    enum Trouble {
        MACHINE_OR_NOT("EventTrail couldn't tell whether a machine set off an explosion. "
                + "It writes no entries for this explosion."),
        WHO("EventTrail couldn't tell who set off an explosion. Its entries name nobody."),
        NAME_OF_THING("EventTrail couldn't read the name of a thing that exploded. Its entries say \""
                + ActorTexts.UNKNOWN_THING + "\".");

        private final String line;

        Trouble(String line) {
            this.line = line;
        }
    }

    private static final class Written {
        private long atNanos;
        private long leftOutSince;
    }

    private final Consumer<String> log;
    private final LongSupplier nanoClock;
    private final Map<Trouble, Written> lastLines = new EnumMap<>(Trouble.class);

    ExplosionFailureLog(Consumer<String> log, LongSupplier nanoClock) {
        this.log = log;
        this.nanoClock = nanoClock;
    }

    long now() {
        return nanoClock.getAsLong();
    }

    void note(Trouble trouble, Throwable failure) {
        try {
            long now = now();
            Written last = lastLines.get(trouble);
            if (last != null && now - last.atNanos < PAUSE_NANOS) {
                last.leftOutSince++;
                return;
            }
            String line = trouble.line + " (" + EventTrailDiagnostics.safeFailureSummary(failure) + ")"
                    + (last == null || last.leftOutSince == 0L ? ""
                    : " More of the same since the last line: " + last.leftOutSince + ".");
            Written written = new Written();
            written.atNanos = now;
            lastLines.put(trouble, written);
            log.accept(line);
        } catch (Exception | LinkageError unwritable) {
            // The explosion has to go on, also when the log can't be written.
        }
    }
}
