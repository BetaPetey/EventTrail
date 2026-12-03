package io.github.betapetey.eventtrail.permissions;

import io.github.betapetey.eventtrail.EventTrailConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.rcon.RconConsoleSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BaseCommandBlock;
import net.neoforged.neoforge.common.util.FakePlayer;

import java.util.function.IntPredicate;
import java.util.function.Supplier;

/** Classifies command sources and applies EventTrail's operator check (used when no permission mod decides). */
public final class EventTrailOpFallback {
    private EventTrailOpFallback() {}

    static SourceKind classify(CommandSourceStack source) {
        if (source == null) return SourceKind.UNKNOWN;

        Object origin = source.source;
        Entity entity = source.getEntity();
        return classify(new SourceFacts(
                true,
                origin instanceof BaseCommandBlock,
                origin instanceof Entity && !(origin instanceof ServerPlayer),
                origin instanceof FakePlayer || entity instanceof FakePlayer,
                entity instanceof ServerPlayer,
                entity != null && !(entity instanceof ServerPlayer),
                source.isSilent(),
                origin instanceof RconConsoleSource,
                origin instanceof MinecraftServer));
    }

    static SourceKind classify(SourceFacts facts) {
        if (facts == null || !facts.stackPresent()) return SourceKind.UNKNOWN;

        // Preserve the originating trust boundary. A command block or other
        // entity must not become trusted merely by changing the execution entity.
        if (facts.commandBlockSource()) return SourceKind.COMMAND_BLOCK;
        if (facts.nonPlayerEntitySource()) return SourceKind.OTHER_ENTITY;

        // NeoForge FakePlayer extends ServerPlayer, so this must precede the
        // generic player branch. Synthetic actors never gain player command trust.
        if (facts.fakePlayerEntity()) return SourceKind.FAKE_PLAYER;

        // A server/RCON function may deliberately execute as a real player. In
        // that case the final player identity uses the normal player policy.
        if (facts.playerEntity()) return SourceKind.PLAYER;
        if (facts.nonPlayerEntity()) return SourceKind.OTHER_ENTITY;

        // In 1.21.1, both directly invoked and scheduled functions suppress
        // output before their commands execute. Check this before console/RCON.
        if (facts.silent()) return SourceKind.FUNCTION;
        if (facts.rconSource()) return SourceKind.RCON;
        if (facts.serverSource()) return SourceKind.SERVER_CONSOLE;
        return SourceKind.UNKNOWN;
    }

    /**
     * The command source of the EventTrail permission query a NeoForge permission handler is answering on this
     * thread (its own permission-level test), or null outside such a query. EventTrail's default resolver reads
     * it, so the operator check it applies for a node the handler has no value for needs the source's level
     * too, exactly as {@link #hasOperatorLevel(CommandSourceStack, int)} does.
     */
    private static final ThreadLocal<IntPredicate> ASKING_SOURCE = new ThreadLocal<>();

    /**
     * The operator check at {@code level}: the server console and RCON always pass; a real player passes
     * when both the command source's own permission level and the player's own operator level are at least
     * {@code level}; every other source fails. A command typed by the player carries the player's own level,
     * so only commands run as the player by someone or something else ({@code /execute as}, a sign's click
     * command) can fail on the source's level.
     */
    static boolean hasOperatorLevel(CommandSourceStack source, int level) {
        if (source == null) return false;
        return hasOperatorLevel(classify(source), source::hasPermission,
                needed -> realPlayerHasLevel(source.getPlayer(), needed), level);
    }

    /** As {@link #hasOperatorLevel(CommandSourceStack, int)} for a classified source and its two level tests. */
    static boolean hasOperatorLevel(SourceKind kind, IntPredicate sourceHasLevel, IntPredicate playerHasLevel,
                                    int level) {
        if (kind == SourceKind.SERVER_CONSOLE || kind == SourceKind.RCON) return true;
        if (kind != SourceKind.PLAYER) return false;
        return bothReach(sourceHasLevel, playerHasLevel, level);
    }

    /** Whether both the command source's level and the player's own operator level are at least {@code level}. */
    static boolean bothReach(IntPredicate sourceHasLevel, IntPredicate playerHasLevel, int level) {
        return sourceHasLevel != null && playerHasLevel != null
                && sourceHasLevel.test(level) && playerHasLevel.test(level);
    }

    /**
     * Runs {@code query}, a NeoForge permission API call EventTrail makes for {@code sourceHasLevel}'s command
     * source, so that EventTrail's default resolver, if the handler consults it, also needs that source's level.
     */
    static <T> T whileAsking(IntPredicate sourceHasLevel, Supplier<T> query) {
        IntPredicate previous = ASKING_SOURCE.get();
        ASKING_SOURCE.set(sourceHasLevel == null ? needed -> false : sourceHasLevel);
        try {
            return query.get();
        } finally {
            if (previous == null) {
                ASKING_SOURCE.remove();
            } else {
                ASKING_SOURCE.set(previous);
            }
        }
    }

    /**
     * The default resolver's operator check for {@code player} at {@code level}: the player's own operator
     * level, and, while EventTrail asks the handler for a command source ({@link #whileAsking}), that source's
     * level too. Asked outside EventTrail's own check (by another mod), only the player's own level counts.
     */
    static boolean resolverHasLevel(ServerPlayer player, int level) {
        return askingSourceAnd(needed -> realPlayerHasLevel(player, needed), level);
    }

    /**
     * As {@link #resolverHasLevel(ServerPlayer, int)} for the player's own level test {@code playerHasLevel}:
     * that test, and the level of the command source EventTrail is asking for on this thread, if any.
     */
    static boolean askingSourceAnd(IntPredicate playerHasLevel, int level) {
        IntPredicate asking = ASKING_SOURCE.get();
        return bothReach(asking == null ? needed -> true : asking, playerHasLevel, level);
    }

    /**
     * Whether an online player who is not a fake player has at least {@code level} as their own operator
     * level: Minecraft's level for them in the server's operator list, 0 when they are not an operator.
     * The operator check asks it together with the command source's own level; false on any doubt.
     */
    static boolean realPlayerHasLevel(ServerPlayer player, int level) {
        if (player == null || player instanceof FakePlayer) return false;
        MinecraftServer server = player.getServer();
        return server != null && server.getProfilePermissions(player.getGameProfile()) >= level;
    }

    static boolean allowsOperatorFallback(SourceKind kind, boolean playerOperator) {
        return switch (kind) {
            case PLAYER -> playerOperator;
            case SERVER_CONSOLE, RCON -> true;
            case FAKE_PLAYER, COMMAND_BLOCK, FUNCTION, OTHER_ENTITY, UNKNOWN -> false;
        };
    }

    /**
     * The operator levels the operator check needs: {@code purge} for the purge permission and
     * {@code general} for every other EventTrail permission, the root included. Each is 1 to 4: a level below 1
     * would let every player through, so it is refused here as well as in the settings.
     */
    record Levels(int general, int purge) {
        Levels {
            requireOperatorLevel("general", general);
            requireOperatorLevel("purge", purge);
        }

        private static void requireOperatorLevel(String which, int level) {
            if (level < EventTrailConfig.MIN_OPERATOR_LEVEL || level > EventTrailConfig.MAX_OPERATOR_LEVEL) {
                throw new IllegalArgumentException("the " + which + " operator level must be from "
                        + EventTrailConfig.MIN_OPERATOR_LEVEL + " to " + EventTrailConfig.MAX_OPERATOR_LEVEL
                        + ", not " + level);
            }
        }

        /** The defaults: level 3 for every permission, level 4 for purge. */
        static final Levels DEFAULTS = new Levels(
                EventTrailConfig.DEFAULT_OPERATOR_LEVEL, EventTrailConfig.DEFAULT_PURGE_OPERATOR_LEVEL);

        /** The levels the server's settings give, as read at start-up. */
        static Levels configured() {
            return new Levels(EventTrailConfig.OPERATOR_LEVEL.get(), EventTrailConfig.PURGE_OPERATOR_LEVEL.get());
        }

        /** The level the operator check needs for {@code node}. */
        int requiredFor(String node) {
            return EventTrailPermissions.PURGE_PERMISSION.equals(node) ? purge : general;
        }
    }

    enum SourceKind {
        PLAYER,
        FAKE_PLAYER,
        SERVER_CONSOLE,
        RCON,
        COMMAND_BLOCK,
        FUNCTION,
        OTHER_ENTITY,
        UNKNOWN
    }

    record SourceFacts(
            boolean stackPresent,
            boolean commandBlockSource,
            boolean nonPlayerEntitySource,
            boolean fakePlayerEntity,
            boolean playerEntity,
            boolean nonPlayerEntity,
            boolean silent,
            boolean rconSource,
            boolean serverSource) {
    }
}
