package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BaseCommandBlock;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.CommandEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * Keeps {@code /eventtrail purge} and {@code /eventtrail purge shrink} out of the server's command tree, so no player
 * ever sees them: not in the command list, tab completion or {@code /help}, whatever a permission mod grants (Owner,
 * 7:26 PM 12-02). Every surface a player sees is built from the server's command tree, and a permission mod can only
 * change which of its nodes a player may use; it cannot add a node that is not there.
 *
 * <p>The purge commands live in EventTrail's own command dispatcher, rebuilt with each command-tree rebuild and handed
 * to nothing else. The dedicated server's console and RCON post NeoForge's {@link CommandEvent} for every command
 * before it runs. When the input is a purge command and the source may purge ({@link PurgeSource}), this listener
 * parses the same input with EventTrail's dispatcher and hands that parse back to the event. Minecraft then checks and
 * runs it exactly as it runs any command. For any other source the event is left alone, Minecraft rejects the input as
 * it rejects any subcommand that does not exist, and the refusal goes to the server log: at most one line a minute
 * for each source, naming it, with a shared line a minute for the tries past {@link #MAX_TRACKED_SOURCES} sources.
 * {@code /execute ... run} and datapack functions never reach this listener with purge input: they fail when Minecraft
 * reads the command, and are not noted.</p>
 *
 * <p>Anything that goes wrong here leaves the event unchanged, so the purge command fails as unknown: it fails closed
 * and never breaks the server tick.</p>
 */
public final class PurgeConsoleRoute {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    /** At most one refusal line for each source, one line of each failure kind, a minute. */
    static final long LINE_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1L);
    /**
     * The sources the refusal log remembers, and the named refusal lines it writes in any one minute; past either, the
     * tries are counted in one shared line a minute.
     */
    static final int MAX_TRACKED_SOURCES = 64;
    private static final String PURGE = "purge";
    private static final int MAX_INPUT_LENGTH = 120;
    private static final int MAX_NAME_LENGTH = 64;

    /** The purge dispatcher and whether {@code /et} is EventTrail's; null until the first command-tree build. */
    private static volatile Route route;
    static volatile RefusalLog refusals = new RefusalLog(System::nanoTime, line -> LOGGER.info(line));
    /** "Could not route": something threw while routing. */
    static volatile RateLimitedLog failures = new RateLimitedLog(System::nanoTime, line -> LOGGER.warn(line));
    /** "Not ready": an allowed source typed purge before EventTrail's commands were registered. */
    static volatile RateLimitedLog notReady = new RateLimitedLog(System::nanoTime, line -> LOGGER.warn(line));

    private PurgeConsoleRoute() {}

    private record Route(CommandDispatcher<CommandSourceStack> dispatcher, boolean alias) {}

    /**
     * Builds a fresh purge dispatcher for one command-tree rebuild. It holds {@code eventtrail purge ...}, and
     * {@code et purge ...} only when EventTrail registered {@code /et} in the server's tree.
     */
    static void rebuild(boolean aliasRegistered) {
        CommandDispatcher<CommandSourceStack> own = new CommandDispatcher<>();
        own.register(purgeRoot(EventTrailCommands.CANONICAL_ROOT));
        if (aliasRegistered) own.register(purgeRoot(EventTrailCommands.ALIAS_ROOT));
        route = new Route(own, aliasRegistered);
    }

    /** Forgets the purge dispatcher, so no purge command runs until the next successful build. */
    static void clear() {
        route = null;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> purgeRoot(String name) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(name);
        PurgeCommand.attach(root);
        return root;
    }

    /** The purge dispatcher of the last build, or null; for tests in this package only. */
    static CommandDispatcher<CommandSourceStack> dispatcherForTest() {
        Route current = route;
        return current == null ? null : current.dispatcher();
    }

    /** NeoForge's {@link CommandEvent} listener, registered at the highest priority. */
    public static void onCommand(CommandEvent event) {
        try {
            routeOrRefuse(event);
        } catch (RuntimeException | LinkageError failure) {
            // Leave the event as it was: the purge command then fails as unknown.
            String summary = EventTrailDiagnostics.safeFailureSummary(failure);
            failures.write(count -> "EventTrail could not route a purge command (" + summary + "); nothing ran ("
                    + count + (count == 1 ? " failure" : " failures")
                    + " since the last line of this kind; at most one such line a minute).");
        }
    }

    private static void routeOrRefuse(CommandEvent event) {
        ParseResults<CommandSourceStack> parse = event.getParseResults();
        if (parse == null) return;
        String input = parse.getReader().getString();
        Route current = route;
        boolean alias = current != null && current.alias();
        if (!isPurgeInput(input, EventTrailCommands.CANONICAL_ROOT)
                && !(alias && isPurgeInput(input, EventTrailCommands.ALIAS_ROOT))) {
            return;
        }
        CommandSourceStack source = parse.getContext().getSource();
        if (!PurgeSource.allowed(source)) {
            refused(input, source);
            return;
        }
        if (current == null) {
            notReady.write(count -> "EventTrail purge commands are not ready (EventTrail's commands were not "
                    + "registered); nothing ran (" + count + (count == 1 ? " attempt" : " attempts")
                    + " since the last line of this kind; at most one such line a minute).");
            return;
        }
        event.setParseResults(current.dispatcher().parse(input, source));
    }

    /** Whether {@code input} is {@code <root> purge} or starts with {@code <root> purge }. */
    static boolean isPurgeInput(String input, String root) {
        if (input == null) return false;
        String command = root + " " + PURGE;
        return input.equals(command) || input.startsWith(command + " ");
    }

    private static void refused(String input, CommandSourceStack source) {
        String command = EventTrailDiagnostics.sanitizeLogValue(input, MAX_INPUT_LENGTH);
        String name = EventTrailDiagnostics.sanitizeLogValue(source.getTextName(), MAX_NAME_LENGTH);
        String kind = kind(source);
        refusals.write(name + " (" + kind + ")",
                count -> "EventTrail refused \"/" + command + "\" from " + name + " (" + kind + "): purge and shrink "
                        + "run only from the server console or RCON (" + count
                        + (count == 1 ? " refusal" : " refusals")
                        + " from this source since its last line; at most one line a minute for each source).",
                count -> "EventTrail refused " + count
                        + (count == 1 ? " purge or shrink try" : " purge or shrink tries")
                        + " from sources it did not name (more than " + MAX_TRACKED_SOURCES + " sources): purge and "
                        + "shrink run only from the server console or RCON (at most one such line a minute).");
    }

    /** What ran the refused command, in the log line's words. */
    static String kind(CommandSourceStack source) {
        Object origin = source.source;
        if (origin instanceof BaseCommandBlock) return "command block";
        if (origin instanceof FakePlayer) return "fake player";
        if (origin instanceof Player) return "player";
        if (origin == CommandSource.NULL && source.getEntity() instanceof Player) return "sign";
        return "other";
    }

    /**
     * Writes the first line at once, then at most one line a {@link #LINE_INTERVAL_NANOS}, carrying the count since
     * the last line written (the pattern of the FTB Ranks bridge's failed-query warning). The clock and the sink are
     * the test seams; a failing sink never reaches the command.
     */
    static final class RateLimitedLog {
        private final LongSupplier clock;
        private final Consumer<String> sink;
        private final Object lock = new Object();
        private boolean written;
        private long last;
        private long since;

        RateLimitedLog(LongSupplier clock, Consumer<String> sink) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.sink = Objects.requireNonNull(sink, "sink");
        }

        void write(LongFunction<String> line) {
            String message = null;
            synchronized (lock) {
                since++;
                long now = clock.getAsLong();
                if (!written || now - last >= LINE_INTERVAL_NANOS) {
                    message = line.apply(since);
                    written = true;
                    last = now;
                    since = 0L;
                }
            }
            if (message == null) return;
            try {
                sink.accept(message);
            } catch (RuntimeException ignored) {
                // A log sink must never break a command.
            }
        }
    }

    /**
     * The refusal log: one line a {@link #LINE_INTERVAL_NANOS} for each source, naming it, with the count of its tries
     * since its last line. It remembers the {@link #MAX_TRACKED_SOURCES} sources tried most recently and writes at most
     * that many named lines a minute. A try past either bound (a source whose line is due when the minute's named
     * lines are spent, or the unwritten count of a source it forgets) goes to one shared count, written at most once a
     * minute. Every try is counted once, in its source's line or in the shared line. Thread-safe; a failing sink never
     * reaches the command.
     */
    static final class RefusalLog {
        private final LongSupplier clock;
        private final Consumer<String> sink;
        private final Object lock = new Object();
        /** Access order: the first entry is the source tried least recently. */
        private final LinkedHashMap<String, Pending> sources = new LinkedHashMap<>(16, 0.75f, true);
        private final Pending others = new Pending();
        private boolean windowOpen;
        private long windowStart;
        private int windowLines;

        RefusalLog(LongSupplier clock, Consumer<String> sink) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.sink = Objects.requireNonNull(sink, "sink");
        }

        void write(String source, LongFunction<String> sourceLine, LongFunction<String> othersLine) {
            String message = null;
            synchronized (lock) {
                long now = clock.getAsLong();
                Pending entry = sources.get(source);
                if (entry == null) {
                    entry = new Pending();
                    sources.put(source, entry);
                    if (sources.size() > MAX_TRACKED_SOURCES) {
                        Iterator<Pending> eldest = sources.values().iterator();
                        others.count += eldest.next().count;
                        eldest.remove();
                    }
                }
                entry.count++;
                if (entry.due(now)) {
                    if (!windowOpen || now - windowStart >= LINE_INTERVAL_NANOS) {
                        windowOpen = true;
                        windowStart = now;
                        windowLines = 0;
                    }
                    if (windowLines < MAX_TRACKED_SOURCES) {
                        windowLines++;
                        message = sourceLine.apply(entry.take(now));
                    } else {
                        entry.count--;
                        others.count++;
                    }
                }
                if (message == null && others.count > 0 && others.due(now)) {
                    message = othersLine.apply(others.take(now));
                }
            }
            if (message == null) return;
            try {
                sink.accept(message);
            } catch (RuntimeException ignored) {
                // A log sink must never break a command.
            }
        }

        /** The sources remembered now; for tests in this package only. */
        int trackedSources() {
            synchronized (lock) {
                return sources.size();
            }
        }
    }

    /** Tries not yet written, and when the last line was. Guarded by its log's lock. */
    private static final class Pending {
        private boolean written;
        private long last;
        private long count;

        boolean due(long now) {
            return !written || now - last >= LINE_INTERVAL_NANOS;
        }

        long take(long now) {
            long taken = count;
            count = 0L;
            written = true;
            last = now;
            return taken;
        }
    }
}
