package io.github.betapetey.eventtrail.events.platform;

import java.util.concurrent.atomic.AtomicLong;

/**
 * FU-058b: how many times the server's command runner ({@code Commands.executeCommandInContext}) has been entered since
 * this class loaded, on any thread. It is bumped by {@code CommandEntryCountMixin}, a second wrap on the same method as
 * the command credit guard's, before the command runs.
 *
 * <p>A window that reads {@link #count()} when it opens and again when it ends knows whether any command ran in
 * between, even one that started and returned entirely inside it, which {@link CommandPresence#inCommand()} no longer
 * sees once it has returned. Typed commands, command blocks, functions (advancement rewards included), /schedule and
 * scripts that run a command all reach that method. {@code DamageCommandScopeMixin} counts {@code /damage} itself, which
 * a mod may run straight through the dispatcher.</p>
 *
 * <p>Presence only, like {@link CommandPresence}: a number, no source, command text, entity, target or time. One count
 * for the whole process, on purpose: a command on another thread also changes it, which only ever makes a reader
 * stricter. Any reader may use it (the parts bridge and the Integrated Dynamics placement driver today).</p>
 */
public final class CommandEntryCount {

    private static final AtomicLong ENTRIES = new AtomicLong();
    /** Apart from {@link #ENTRIES}: no reader of {@link #count()} sees it. */
    private static final AtomicLong MOD_COMMANDS = new AtomicLong();

    private CommandEntryCount() {
    }

    /** The number of entries so far; compare a later read with an earlier one. */
    public static long count() {
        return ENTRIES.get();
    }

    /** How often {@link CommandPresence#enterModCommand()} marked a mod's own command method, one already over too. */
    static long modCommands() {
        return MOD_COMMANDS.get();
    }

    static void modCommandEntered() {
        MOD_COMMANDS.incrementAndGet();
    }

    /** One entry of the command runner; called by the counting hook before the command runs. Never throws. */
    public static void entered() {
        try {
            ENTRIES.incrementAndGet();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            // The command still runs unchanged.
        }
    }
}
