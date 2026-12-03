package io.github.betapetey.eventtrail.permissions;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

/**
 * EventTrail's NeoForge permission nodes. The names are exactly the strings
 * EventTrail has always checked, so existing LuckPerms grants keep working:
 * each node is built as {@code ("command", "eventtrail...")}, which NeoForge
 * joins to {@code command.eventtrail...}.
 *
 * <p>The default resolver is what a permission handler answers for a node it
 * has no value for. It returns the operator check's answer (the player's own
 * operator level, and the level of the command source EventTrail is checking,
 * against the level that node needs) only when the selected source lets unset
 * nodes fall back to the operator check; under LuckPerms it returns false, so
 * an unset node stays "no". Before a source is selected, or if anything fails,
 * it returns false.</p>
 */
final class EventTrailPermissionNodes {
    static final String NAMESPACE = "command";
    static final String ROOT_PERMISSION = "command.eventtrail";

    /**
     * Every node EventTrail checks, with today's names. There is no purge node: purge runs only from the server
     * console or RCON, so a grant of {@code command.eventtrail.purge} does nothing.
     */
    static final List<String> NAMES = List.of(
            ROOT_PERMISSION,
            "command.eventtrail.inspect",
            "command.eventtrail.lookup",
            "command.eventtrail.lookup.extended",
            "command.eventtrail.lookup.global",
            "command.eventtrail.lookup.world",
            "command.eventtrail.page",
            "command.eventtrail.status",
            "command.eventtrail.teleport");

    private static final Map<String, PermissionNode<Boolean>> NODES = createNodes();

    private EventTrailPermissionNodes() {}

    /** The registered node for {@code name}, or null for a name EventTrail does not register. */
    static PermissionNode<Boolean> node(String name) {
        return name == null ? null : NODES.get(name);
    }

    /** All nodes, in a stable order, for {@code PermissionGatherEvent.Nodes}. */
    static List<PermissionNode<?>> all() {
        return List.copyOf(NODES.values());
    }

    /**
     * The default resolver's decision.
     *
     * @param selection      the current server run's selection, or null before one is made
     * @param playerPresent  an online player was passed (offline queries are denied)
     * @param realOperator   the operator check's answer for that player and node
     */
    static boolean defaultAnswer(
            EventTrailPermissionSelection.Selection selection, boolean playerPresent, BooleanSupplier realOperator) {
        try {
            if (selection == null || !selection.unsetFallsBackToOperator() || !playerPresent) return false;
            return realOperator != null && realOperator.getAsBoolean();
        } catch (Throwable failure) {
            return false;
        }
    }

    /**
     * The default resolver's decision for node {@code name}: the operator check at the level {@code levels}
     * gives that node. A missing level test or levels is "no".
     *
     * @param playerHasLevel the operator check at the given level (the player's own operator level, and the
     *                       command source's while EventTrail asks for one)
     */
    static boolean defaultAnswer(EventTrailPermissionSelection.Selection selection, String name,
                                 boolean playerPresent, IntPredicate playerHasLevel,
                                 EventTrailOpFallback.Levels levels) {
        return defaultAnswer(selection, playerPresent, () -> playerHasLevel.test(levels.requiredFor(name)));
    }

    private static Boolean resolveDefault(String name, ServerPlayer player) {
        return defaultAnswer(EventTrailPermissions.currentSelection(), name, player != null,
                level -> EventTrailOpFallback.resolverHasLevel(player, level),
                EventTrailOpFallback.Levels.configured());
    }

    private static Map<String, PermissionNode<Boolean>> createNodes() {
        Map<String, PermissionNode<Boolean>> nodes = new LinkedHashMap<>();
        String prefix = NAMESPACE + ".";
        for (String name : NAMES) {
            if (!name.startsWith(prefix)) throw new IllegalStateException("Unexpected EventTrail node " + name);
            nodes.put(name, new PermissionNode<>(NAMESPACE, name.substring(prefix.length()),
                    PermissionTypes.BOOLEAN, (player, playerId, context) -> resolveDefault(name, player)));
        }
        return Collections.unmodifiableMap(nodes);
    }
}
