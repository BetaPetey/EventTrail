package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPhase;
import net.minecraft.core.BlockPos;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable query specification for structured EventTrail lookups.
 *
 * <p>{@code things} holds the lookup command's {@code block:}, {@code item:}, {@code entity:} and {@code mod:}
 * filters (exact IDs or quoted names; lookup-01 filter track). The older components {@code block},
 * {@code blockNeedles}, {@code item}, {@code itemNeedles}, {@code entity} and {@code exactName} keep their
 * contains-match and exact-name meaning for the callers that still build them (the audit gate scenarios and their
 * tests); the lookup command no longer sets them.</p>
 *
 * <p>{@code itemBlocks}: the IDs of the blocks the game ties to an item the {@code item:} values name, where the block's
 * own ID differs ({@code minecraft:redstone_wire} for {@code item:redstone}); {@code item:} finds them too (Owner 8:53 PM
 * 12-24, point 8). The lookup command fills it from the game; empty without {@code item:} values.</p>
 */
public record AdvancedQuery(
        long earliestTime,
        long latestTime,
        long highWaterId,
        String world,
        BlockPos center,
        int radius,
        String playerName,
        ActionSelection actionSelection,
        String block,
        List<String> blockNeedles,
        String item,
        List<String> itemNeedles,
        String entity,
        ContainerAccessPhase accessPhase,
        int perPage,
        int page,
        String exactName,
        ThingFilters things,
        List<String> itemBlocks
) {
    /** A query without blocks tied to an item: {@code item:} finds a block by the same ID only. */
    public AdvancedQuery(
            long earliestTime,
            long latestTime,
            long highWaterId,
            String world,
            BlockPos center,
            int radius,
            String playerName,
            ActionSelection actionSelection,
            String block,
            List<String> blockNeedles,
            String item,
            List<String> itemNeedles,
            String entity,
            ContainerAccessPhase accessPhase,
            int perPage,
            int page,
            String exactName,
            ThingFilters things) {
        this(earliestTime, latestTime, highWaterId, world, center, radius, playerName, actionSelection,
                block, blockNeedles, item, itemNeedles, entity, accessPhase, perPage, page, exactName,
                things, List.of());
    }

    /** A query without thing filters (every caller before the exact block:, item:, entity: and mod: filters). */
    public AdvancedQuery(
            long earliestTime,
            long latestTime,
            long highWaterId,
            String world,
            BlockPos center,
            int radius,
            String playerName,
            ActionSelection actionSelection,
            String block,
            List<String> blockNeedles,
            String item,
            List<String> itemNeedles,
            String entity,
            ContainerAccessPhase accessPhase,
            int perPage,
            int page,
            String exactName) {
        this(earliestTime, latestTime, highWaterId, world, center, radius, playerName, actionSelection,
                block, blockNeedles, item, itemNeedles, entity, accessPhase, perPage, page, exactName,
                ThingFilters.NONE);
    }

    /** A query without an exact-name filter (every caller before the {@code name:} filter). */
    public AdvancedQuery(
            long earliestTime,
            long latestTime,
            long highWaterId,
            String world,
            BlockPos center,
            int radius,
            String playerName,
            ActionSelection actionSelection,
            String block,
            List<String> blockNeedles,
            String item,
            List<String> itemNeedles,
            String entity,
            ContainerAccessPhase accessPhase,
            int perPage,
            int page) {
        this(earliestTime, latestTime, highWaterId, world, center, radius, playerName, actionSelection,
                block, blockNeedles, item, itemNeedles, entity, accessPhase, perPage, page, null,
                ThingFilters.NONE);
    }

    public AdvancedQuery {
        highWaterId = Math.max(0L, highWaterId);
        actionSelection = Objects.requireNonNull(actionSelection, "actionSelection");
        if (accessPhase != null
                && !actionSelection.isOnly(ActionKind.OPENED_OR_CLOSED)) {
            throw new IllegalArgumentException(
                    "Container access phase requires a container-access-only action selection");
        }
        // Retain the internal family-only query API, not the removed public
        // access: syntax. It cannot contradict a phase-aware public selection.
        if (accessPhase != null && !actionSelection.containerAccessPhases().isEmpty()
                && !actionSelection.containerAccessPhases().contains(accessPhase)) {
            throw new IllegalArgumentException("Conflicting container access phases");
        }
        blockNeedles = blockNeedles == null ? List.of() : List.copyOf(blockNeedles);
        itemNeedles = itemNeedles == null ? List.of() : List.copyOf(itemNeedles);
        // name: compares the logged name exactly, so the text is kept as given (no trim, no case change).
        if (exactName != null && exactName.isBlank()) {
            throw new IllegalArgumentException("An exact-name filter needs a name");
        }
        things = things == null ? ThingFilters.NONE : things;
        itemBlocks = itemBlocks == null || things.items().isEmpty() ? List.of() : List.copyOf(itemBlocks);
    }

    public AdvancedQuery withHighWaterId(long capturedHighWaterId) {
        return new AdvancedQuery(
                earliestTime, latestTime, capturedHighWaterId, world, center, radius,
                playerName, actionSelection, block, blockNeedles, item, itemNeedles,
                entity, accessPhase, perPage, page, exactName, things, itemBlocks);
    }

    /** This query over another time, both ends included; everything else unchanged. */
    AdvancedQuery withTimeWindow(long from, long through) {
        return new AdvancedQuery(
                from, through, highWaterId, world, center, radius,
                playerName, actionSelection, block, blockNeedles, item, itemNeedles,
                entity, accessPhase, perPage, page, exactName, things, itemBlocks);
    }

    public AdvancedQuery withPage(int requestedPage) {
        return withPaging(perPage, requestedPage);
    }

    /**
     * This query with another page size and page; every other component unchanged (lane xn r2, review-01
     * NIT-4: copy through here, never through the 16-argument constructor, which drops {@code exactName}).
     */
    public AdvancedQuery withPaging(int requestedPerPage, int requestedPage) {
        return new AdvancedQuery(
                earliestTime, latestTime, highWaterId, world, center, radius,
                playerName, actionSelection, block, blockNeedles, item, itemNeedles,
                entity, accessPhase, requestedPerPage, requestedPage, exactName, things, itemBlocks);
    }

    /**
     * The actions whose rows carry the logged block or container name that {@code name:} matches (block break,
     * place and explosion; container open/close, deposit and withdrawal). A lookup restricted to other actions
     * only can never match a name.
     */
    public static final Set<ActionKind> EXACT_NAME_ACTIONS = Set.copyOf(EnumSet.of(
            ActionKind.BROKE, ActionKind.PLACED, ActionKind.BLEW_UP,
            ActionKind.OPENED_OR_CLOSED, ActionKind.PUT_IN, ActionKind.TOOK_OUT));

    /** False when the action selection is restricted to actions none of which {@code name:} can match. */
    public static boolean exactNameCanMatch(ActionSelection selection) {
        return !selection.restricted() || selection.actions().stream().anyMatch(EXACT_NAME_ACTIONS::contains);
    }
}
