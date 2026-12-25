package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditPayloadCodec;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The {@code block:}, {@code item:}, {@code entity:} and {@code mod:} filters of one lookup (Owner 11-22 5:12 AM,
 * items 4-13). Values of one filter are ORed; filters are ANDed with each other and with every other lookup option.
 *
 * <p>Which parts of a row each filter reads (the row's {@link ThingKeys}):</p>
 * <ul>
 *   <li>{@code block:} the block of break, place and explosion rows ({@code block_state} up to '[', and the block's
 *   logged name); what was opened on container access rows, by its ID ({@code block_state}); and, for a quoted name
 *   only, the container of container access and transfer rows by its logged name (G17 (a) name half, lead D-380).</li>
 *   <li>{@code item:} the item of drop, pickup and use rows ({@code block_state} and the item's logged name), of
 *   container deposit and withdrawal rows (the item ID that opens the transfer payload), and the weapon of kill and
 *   death rows (the weapon's stored item ID) (G19 (a)); and, by ID, the block of break, place and explosion rows and
 *   what was opened on container access rows, when the ID matches a value or is one of the search's
 *   {@link AdvancedQuery#itemBlocks()}.</li>
 *   <li>{@code entity:} the victim, the killer and the "via" entity of kill and death rows: the victim by
 *   {@code block_state} and its logged names, the others by the stored direct and causing entities' IDs and logged
 *   names (G19 (a)).</li>
 *   <li>{@code mod:} the namespace of every block, item and entity ID the row names (R36): the block, the item,
 *   the victim, the killer, the "via" entity, the killer's owner, the weapon and what was opened.</li>
 * </ul>
 *
 * <p>What was opened, and a block found by {@code item:}, are read by {@link LookupThings}, not by the stored keys
 * (Owner 8:53 PM 12-24, points 7 and 8): the keys are written with each row and stay as they are. Still HELD (G17,
 * Q254): {@code block:} IDs and {@code mod:} on container transfer rows, whose container's ID is not stored.</p>
 *
 * <p>A quoted name on a container transfer row's item and on a kill's weapon matches by the item's normal-name IDs
 * only: the item's custom name there is inside the stack metadata, which only the game's stack decoder reads.</p>
 *
 * <p>Immutable and safe on any thread.</p>
 */
public record ThingFilters(
        List<ThingFilter> blocks, List<ThingFilter> items, List<ThingFilter> entities, List<String> mods) {
    /** No thing filter. */
    public static final ThingFilters NONE = new ThingFilters(List.of(), List.of(), List.of(), List.of());

    /** A literal mod ID: the namespace of a registry ID, lowercase, no {@code *}. */
    public static final Pattern MOD_ID_PATTERN = Pattern.compile("[a-z0-9_.-]+");

    static final List<AuditAction> BLOCK_ACTIONS =
            List.of(AuditAction.BLOCK_BREAK, AuditAction.BLOCK_PLACE, AuditAction.EXPLOSION);
    static final List<AuditAction> ITEM_ACTIONS =
            List.of(AuditAction.ITEM_DROP, AuditAction.ITEM_PICKUP, AuditAction.ITEM_USE);
    static final List<AuditAction> TRANSFER_ACTIONS =
            List.of(AuditAction.CONTAINER_DEPOSIT, AuditAction.CONTAINER_WITHDRAWAL);
    static final List<AuditAction> ENTITY_ACTIONS = List.of(AuditAction.ENTITY_KILL, AuditAction.ENTITY_DEATH);
    /** Container access and transfer rows, which a quoted {@code block:} name reads by the container (G17). */
    static final List<AuditAction> CONTAINER_ACTIONS = List.of(
            AuditAction.CONTAINER_ACCESS, AuditAction.CONTAINER_DEPOSIT, AuditAction.CONTAINER_WITHDRAWAL);
    /** The stored columns {@link #matchesRow} reads, in this order. */
    static final List<String> COLUMNS = List.of("action_type", "block_state", "extra_data");

    public ThingFilters {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        items = items == null ? List.of() : List.copyOf(items);
        entities = entities == null ? List.of() : List.copyOf(entities);
        mods = mods == null ? List.of() : List.copyOf(mods);
        for (String mod : mods) {
            if (!MOD_ID_PATTERN.matcher(mod).matches()) throw new IllegalArgumentException("Not a mod ID: " + mod);
        }
    }

    public boolean isEmpty() {
        return blocks.isEmpty() && items.isEmpty() && entities.isEmpty() && mods.isEmpty();
    }

    /**
     * True when the stored row passes every given filter: the row's {@link ThingKeys} (the keys written with the
     * row) against each filter's values, with the same glob, or what {@link LookupThings} reads from the row itself.
     * A row the read path would refuse to read, where a
     * filter needs the unreadable part, fails the lookup with the data-read failure {@code mapRow} raises (as
     * {@link LoggedNameFilter#matches} does), so a corrupt row never reads as "no match".
     *
     * <p>Each filter is true, false, or undecided on the row (dbm-2243): undecided when the family's registry ID
     * part cannot be read, or when no readable key matches and a quoted name needs the family's unreadable name
     * part. The filters are ANDed: any false filter makes the row false (no failure); otherwise an undecided filter
     * fails the lookup. The keyed SQL path decides the same way from the stored marker keys
     * ({@link ThingKeys.Family#idMarkerKey}, {@link ThingKeys.Family#nameMarkerKey}), so an ID-only search never
     * fails on a row whose names alone cannot be read.</p>
     */
    boolean matchesRow(AuditPayloadCodec codec, String actionCode, String subject, String payload) {
        return matchesRow(codec, actionCode, subject, payload, List.of());
    }

    /** As above, with the search's {@link AdvancedQuery#itemBlocks()}, which {@code item:} also finds. */
    boolean matchesRow(AuditPayloadCodec codec, String actionCode, String subject, String payload,
                       List<String> itemBlocks) {
        AuditAction action = actionCode == null ? null : AuditAction.fromStorageCode(actionCode).orElse(null);
        if (action == null) {
            throw EventTrailQueryException.dataReadFailure(
                    new IllegalArgumentException("Unknown schema-v1 action code"));
        }
        ThingKeys keys = ThingKeys.of(codec, action, subject, payload);
        EventTrailQueryException undecided = null;
        try {
            if (!blocks.isEmpty() && !LookupThings.blockMatches(action, subject, this)
                    && !matchesFamily(keys, ThingKeys.Family.BLOCK, blocks)) return false;
        } catch (EventTrailQueryException unreadable) {
            undecided = unreadable;
        }
        try {
            if (!items.isEmpty() && !LookupThings.itemMatches(action, subject, this, itemBlocks)
                    && !matchesFamily(keys, ThingKeys.Family.ITEM, items)) return false;
        } catch (EventTrailQueryException unreadable) {
            if (undecided == null) undecided = unreadable;
        }
        try {
            if (!entities.isEmpty() && !matchesFamily(keys, ThingKeys.Family.ENTITY, entities)) return false;
        } catch (EventTrailQueryException unreadable) {
            if (undecided == null) undecided = unreadable;
        }
        try {
            if (!mods.isEmpty() && !LookupThings.modMatches(action, subject, this) && !matchesMods(keys)) return false;
        } catch (EventTrailQueryException unreadable) {
            if (undecided == null) undecided = unreadable;
        }
        if (undecided != null) throw undecided;
        return true;
    }

    /** True when any value of the filter is a quoted name (it needs the family's name part). */
    static boolean hasName(List<ThingFilter> values) {
        for (ThingFilter value : values) {
            if (value.form() == ThingFilter.Form.NAME) return true;
        }
        return false;
    }

    /**
     * One filter on one row: true when a value matches one of the family's ID keys (an ID value by its rule, a
     * quoted name by its normal-name IDs) or, for a quoted name, one of the family's name keys. Throws the
     * data-read failure (undecided) when the family's ID part cannot be read, or when no ID key matches, a value is
     * a quoted name and the family's name part cannot be read. The name part is read only then.
     *
     * <p>G17 (a), name half (lead D-380): on a container access or transfer row the block family has the
     * container's name keys only, so a quoted {@code block:} name matches the container's logged name (whole name,
     * ignoring case; a renamed container also by its real and its custom name). The ID half on an access row is
     * {@link LookupThings#blockMatches}; on a transfer row it is HELD (G17, Q254): the row does not store its
     * container's ID. G19 (a): the item family of a kill or death row
     * is the weapon's stored item ID only; the entity family is the victim, the killer and the "via" entity.</p>
     */
    private static boolean matchesFamily(ThingKeys keys, ThingKeys.Family family, List<ThingFilter> values) {
        if (!keys.reads(family)) return false;
        for (String key : keys.idKeys(family)) {
            for (ThingFilter value : values) {
                if (value.matchesIdKey(key)) return true;
            }
        }
        if (!hasName(values)) return false;
        for (String key : keys.nameKeys(family)) {
            for (ThingFilter value : values) {
                if (value.matchesNameKey(key)) return true;
            }
        }
        return false;
    }

    /** R36: the namespace of any block, item or entity ID the row names (the stored IDs, not the keys). */
    private boolean matchesMods(ThingKeys keys) {
        for (String id : keys.registryIds()) {
            int colon = id.indexOf(':');
            if (colon > 0 && mods.contains(id.substring(0, colon))) return true;
        }
        return false;
    }

    /** A block row's block ID: the stored block state up to its property list (see {@link ThingKeys}). */
    static String blockId(String blockState) {
        return ThingKeys.blockId(blockState);
    }

    /** The names a logged name shows (see {@link ThingKeys}). */
    static List<String> shownNames(String shown) {
        return ThingKeys.shownNames(shown);
    }
}
