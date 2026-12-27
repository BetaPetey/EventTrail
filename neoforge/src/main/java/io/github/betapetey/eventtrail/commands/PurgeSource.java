package io.github.betapetey.eventtrail.commands;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.rcon.RconConsoleSource;

/**
 * Who may run {@code /eventtrail purge}, {@code /eventtrail purge shrink} and their confirm steps: only the dedicated
 * server's own console and RCON. No player can, whatever their operator level or permission-mod grants.
 *
 * <p>The decision reads the command source object the stack was made from, never a permission level, a permission
 * node or a name. In Minecraft 1.21.1 the dedicated server's console stack is made by
 * {@code MinecraftServer.createCommandSourceStack()} with the server itself as its source, and every RCON command by
 * {@code RconConsoleSource.createCommandSourceStack()} with the server's one RCON source. Everything else is refused:
 * a player's own commands and {@code /execute as} chains started by a player (the player stays the source), a fake
 * player (a player source), a command block or command-block minecart (a command-block source), a sign's click
 * command (no source object), and datapack functions, which run silenced: the tick, load and scheduled functions use
 * the server's source with output suppressed, and {@code /function} suppresses the caller's output. A console or RCON
 * command run as an entity ({@code /execute as}) is refused too, as is the server's own source on a server that is
 * not a dedicated server.</p>
 *
 * <p>The purge commands are not in the server's command tree ({@link PurgeConsoleRoute}), so a datapack function
 * cannot load them and no {@code /execute ... run} chain can reach them. This check decides which typed console or
 * RCON input is routed to them, and each step checks it again when it runs.</p>
 */
final class PurgeSource {
    /** The source kinds that may purge; a pending confirm belongs to one of them. */
    enum Kind { CONSOLE, RCON }

    private PurgeSource() {}

    /** The kind of {@code stack} when it may run the purge commands, otherwise null. */
    static Kind of(CommandSourceStack stack) {
        if (stack == null || stack.isSilent() || stack.getEntity() != null) return null;
        Object origin = stack.source;
        if (origin instanceof RconConsoleSource) return Kind.RCON;
        if (origin instanceof MinecraftServer server && server.isDedicatedServer()) return Kind.CONSOLE;
        return null;
    }

    /** Whether {@code stack} may run the purge commands: the tree's requirement and each step's own check. */
    static boolean allowed(CommandSourceStack stack) {
        return of(stack) != null;
    }
}
