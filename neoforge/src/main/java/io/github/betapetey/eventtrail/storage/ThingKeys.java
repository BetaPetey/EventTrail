package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.AuditPayloadCodec;
import io.github.betapetey.eventtrail.audit.AuditSubject;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransferPayloadCodec;
import io.github.betapetey.eventtrail.util.EntityEventPayloadCodec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The searchable keys of one stored row: the one extraction of what the {@code block:}, {@code item:} and
 * {@code entity:} filters compare (name-column design, option S), used to write the keys with the row and, through
 * {@link ThingFilters#matchesRow}, to match a row in Java. Write time and the Java check read the same keys, so they
 * cannot drift.
 *
 * <p>A key is a 3-character tag and a value:</p>
 * <ul>
 *   <li>{@code bn|}, {@code in|}, {@code en|}: a shown name of the row's block, item or entity, in the key name form
 *   ({@link ThingFilter#keyName}: folded, U+0000 and lone surrogates as U+FFFD, cut at
 *   {@value ThingFilter#MAX_NAME_CODE_POINTS} code points, no trailing space);</li>
 *   <li>{@code bd|}, {@code id|}, {@code ed|}: a registry ID of the same families, as stored, when it is a well-formed
 *   ID ({@link #isKeyableId}: lowercase {@code namespace:path}, at most {@value ThingFilter#MAX_NAME_CODE_POINTS}
 *   characters);</li>
 *   <li>{@code bd!}, {@code id!}, {@code ed!} and {@code bn!}, {@code in!}, {@code en!}: markers with no value, for
 *   a family whose registry ID part or name part cannot be read (a row the read path refuses to read), so a keyed
 *   search that needs that part fails the lookup rather than reading the row as "no match". A marker is never
 *   inside an ID or name key range ('!' sorts before '|').</li>
 * </ul>
 *
 * <p>Which parts of a row each family reads (as {@link ThingFilters} documents):</p>
 * <ul>
 *   <li>block: on break, place and explosion rows, the block ID (the stored block state up to '[') and the shown
 *   names; on container access, deposit and withdrawal rows, the container's shown names only (HELD (G17, Q254):
 *   the container's ID, once the Q254 column stores it).</li>
 *   <li>item: on drop and pickup rows, the item ID and the shown names without the "&lt;count&gt;x " prefix; on
 *   deposit and withdrawal rows, the transferred item's ID only; on kill and death rows, the weapon's ID only.</li>
 *   <li>entity: on kill and death rows, the victim's ID and logged names, and the stored direct and causing
 *   entities' IDs and logged names.</li>
 * </ul>
 *
 * <p>Shown names: the whole logged name, and for {@code Real (renamed "Custom")} also the real and the custom name
 * on their own. A row whose evidence the codec reports unavailable has no logged name: ID keys only. Duplicates
 * within a row are removed.</p>
 *
 * <p>The row is decoded lazily, only as far as a caller asks: {@link #idKeys} and {@link #nameKeys} throw the
 * data-read failure for a part that cannot be read, and {@link ThingFilters#matchesRow} reads the name part only
 * when a quoted name needs it. {@link #keys} reads every part and turns a failing part into its marker key. Not
 * thread-safe (one row, one caller).</p>
 */
public final class ThingKeys {
    /** The thing families a key is tagged with. */
    public enum Family {
        BLOCK('b'), ITEM('i'), ENTITY('e');

        private final String nameTag;
        private final String idTag;
        private final String nameMarkerKey;
        private final String idMarkerKey;

        Family(char letter) {
            this.nameTag = letter + "n|";
            this.idTag = letter + "d|";
            this.nameMarkerKey = letter + "n!";
            this.idMarkerKey = letter + "d!";
        }

        /** The tag of this family's name keys, for example {@code bn|}. */
        public String nameTag() {
            return nameTag;
        }

        /** The tag of this family's registry ID keys, for example {@code bd|}. */
        public String idTag() {
            return idTag;
        }

        /** The key that marks this family's name part as unreadable, for example {@code bn!}. */
        public String nameMarkerKey() {
            return nameMarkerKey;
        }

        /** The key that marks this family's registry ID part as unreadable, for example {@code bd!}. */
        public String idMarkerKey() {
            return idMarkerKey;
        }
    }

    /** Characters (all ASCII) of a key's tag. */
    public static final int TAG_LENGTH = 3;

    /** The longest key in code points: a tag and a name or ID of at most 512 code points. */
    public static final int MAX_KEY_CODE_POINTS = TAG_LENGTH + ThingFilter.MAX_NAME_CODE_POINTS;

    /** A registry ID as the game writes it: a lowercase namespace and path (no ':' in the path). */
    private static final Pattern KEYABLE_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final String RENAMED = " (renamed ";
    private static final Pattern ITEM_COUNT_PREFIX = Pattern.compile("[0-9]+x ");

    private final AuditPayloadCodec codec;
    private final AuditAction action;
    private final String subject;
    private final String payload;
    private boolean projectionRead;
    private AuditPayloadCodec.DecodedProjection projection;
    private RuntimeException projectionFailure;
    private boolean entityTagRead;
    private CompoundTag entityTag;

    private ThingKeys(AuditPayloadCodec codec, AuditAction action, String subject, String payload) {
        this.codec = codec;
        this.action = Objects.requireNonNull(action, "action");
        this.subject = subject;
        this.payload = payload;
    }

    /**
     * The keys of one stored row: its action, its stored subject identity ({@code block_state}) and its stored
     * evidence payload ({@code extra_data}), decoded with the read path's codec. Nothing is decoded here.
     */
    public static ThingKeys of(AuditPayloadCodec codec, AuditAction action, String subject, String payload) {
        return new ThingKeys(codec, action, subject, payload);
    }

    /**
     * Every key of the row, without duplicates, in a fixed order (block, item, entity; IDs before names). A family
     * part (its registry IDs, or its names) that cannot be read gives that part's marker key ({@code ?d!} or
     * {@code ?n!}) in place of its keys. Never throws for a stored row (only for a programming error).
     */
    public List<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        for (Family family : Family.values()) {
            if (!reads(family)) continue;
            try {
                keys.addAll(idKeys(family));
            } catch (EventTrailQueryException unreadable) {
                keys.add(family.idMarkerKey());
            }
            try {
                keys.addAll(nameKeys(family));
            } catch (EventTrailQueryException unreadable) {
                keys.add(family.nameMarkerKey());
            }
        }
        return List.copyOf(keys);
    }

    /**
     * The keys the writer stores with one row, from its stored action code, subject identity and evidence payload.
     * An action code this build does not know gives every family's two markers, so a keyed search with any thing
     * filter fails on the row exactly as {@link ThingFilters#matchesRow} does (it refuses such a row for every
     * family). An unexpected failure while reading the keys (a programming error, never a stored row) gives the
     * markers of the families the action reads, so the row can never look like "no match".
     */
    static List<String> storedRowKeys(AuditPayloadCodec codec, String actionCode, String subject, String payload) {
        AuditAction action = actionCode == null ? null : AuditAction.fromStorageCode(actionCode).orElse(null);
        if (action == null) return allMarkers(Family.values());
        ThingKeys keys = of(codec, action, subject, payload);
        try {
            return keys.keys();
        } catch (RuntimeException unexpected) {
            List<Family> read = new ArrayList<>();
            for (Family family : Family.values()) {
                if (keys.reads(family)) read.add(family);
            }
            return allMarkers(read.toArray(Family[]::new));
        }
    }

    private static List<String> allMarkers(Family... families) {
        List<String> markers = new ArrayList<>();
        for (Family family : families) {
            markers.add(family.idMarkerKey());
            markers.add(family.nameMarkerKey());
        }
        return List.copyOf(markers);
    }

    /** True when the row's action has parts of this family (the family's filter can match the row at all). */
    boolean reads(Family family) {
        return switch (family) {
            case BLOCK -> ThingFilters.BLOCK_ACTIONS.contains(action)
                    || ThingFilters.CONTAINER_ACTIONS.contains(action);
            case ITEM -> ThingFilters.ITEM_ACTIONS.contains(action)
                    || ThingFilters.TRANSFER_ACTIONS.contains(action)
                    || ThingFilters.ENTITY_ACTIONS.contains(action);
            case ENTITY -> ThingFilters.ENTITY_ACTIONS.contains(action);
        };
    }

    /**
     * This family's registry ID keys. Throws the data-read failure when the row's stored subject identity is
     * missing and this family reads it (a block, item or entity row's own thing).
     */
    List<String> idKeys(Family family) {
        Set<String> keys = new LinkedHashSet<>();
        switch (family) {
            case BLOCK -> {
                if (ThingFilters.BLOCK_ACTIONS.contains(action)) addIdKey(keys, family, blockId(subject()));
                // HELD (G17, Q254): a container row's container ID joins here once the Q254 column stores it.
            }
            case ITEM -> {
                if (ThingFilters.ITEM_ACTIONS.contains(action)) {
                    addIdKey(keys, family, subject());
                } else if (ThingFilters.TRANSFER_ACTIONS.contains(action)) {
                    addIdKey(keys, family, transferItemId(payload));
                } else if (ThingFilters.ENTITY_ACTIONS.contains(action)) {
                    addIdKey(keys, family, weaponId());
                }
            }
            case ENTITY -> {
                if (ThingFilters.ENTITY_ACTIONS.contains(action)) {
                    addIdKey(keys, family, subject());
                    for (CompoundTag part : damageEntities()) addIdKey(keys, family, identityId(part));
                }
            }
        }
        return List.copyOf(keys);
    }

    /**
     * This family's name keys. Throws the data-read failure when the names need the row decoded and the read path
     * would refuse the row (a payload the codec cannot decode, or a missing subject identity).
     */
    List<String> nameKeys(Family family) {
        List<String> names = switch (family) {
            case BLOCK -> ThingFilters.BLOCK_ACTIONS.contains(action) ? shownNames()
                    : ThingFilters.CONTAINER_ACTIONS.contains(action) ? containerNames() : List.of();
            case ITEM -> ThingFilters.ITEM_ACTIONS.contains(action) ? shownNames() : List.of();
            case ENTITY -> {
                if (!ThingFilters.ENTITY_ACTIONS.contains(action)) yield List.of();
                List<String> all = new ArrayList<>(victimNames());
                for (CompoundTag part : damageEntities()) all.addAll(identityNames(part));
                yield all;
            }
        };
        Set<String> keys = new LinkedHashSet<>();
        for (String name : names) {
            String value = ThingFilter.keyName(name);
            if (!value.isEmpty()) keys.add(family.nameTag() + value);
        }
        return List.copyOf(keys);
    }

    /**
     * Every block, item and entity ID the row names, as stored (R36; the {@code mod:} filter, which stays a Java
     * check): the block, the item, the victim, the direct and causing entities, the weapon and the killer's
     * related entity. Throws the data-read failure for a block, item or entity row without a subject identity.
     */
    List<String> registryIds() {
        if (ThingFilters.BLOCK_ACTIONS.contains(action)) return List.of(blockId(subject()));
        if (ThingFilters.ITEM_ACTIONS.contains(action)) return List.of(subject());
        if (ThingFilters.TRANSFER_ACTIONS.contains(action)) {
            // HELD (G17, Q254): the container's own ID joins here once the Q254 column stores it.
            String item = transferItemId(payload);
            return item == null ? List.of() : List.of(item);
        }
        if (ThingFilters.ENTITY_ACTIONS.contains(action)) {
            List<String> ids = new ArrayList<>(6);
            ids.add(subject());
            CompoundTag root = entityTag();
            if (root != null) {
                CompoundTag damage = root.getCompound("damage");
                addRawId(ids, damage.getCompound("direct"));
                addRawId(ids, damage.getCompound("causing"));
                addRawId(ids, damage.getCompound("weapon"));
                addRawId(ids, root.getCompound("attribution").getCompound("related"));
            }
            return ids;
        }
        // HELD (G17, Q254): container access rows name only the container.
        return List.of();
    }

    /** True when a key is a registry ID key ({@code ?d|}) of any family. */
    public static boolean isIdKey(String key) {
        return key != null && key.length() >= TAG_LENGTH && key.charAt(1) == 'd' && key.charAt(2) == '|';
    }

    /** True when a key is a marker key ({@code ?d!} or {@code ?n!}) of any family. */
    public static boolean isMarkerKey(String key) {
        return key != null && key.length() == TAG_LENGTH && key.charAt(2) == '!';
    }

    /** True when a key is a name key ({@code ?n|}) of any family. */
    public static boolean isNameKey(String key) {
        return key != null && key.length() >= TAG_LENGTH && key.charAt(1) == 'n' && key.charAt(2) == '|';
    }

    /**
     * True when a stored registry ID gets an ID key: a well-formed ID (lowercase {@code namespace:path}, one ':',
     * at most {@value ThingFilter#MAX_NAME_CODE_POINTS} characters). Such an ID has no upper-case letter, no
     * space and no second ':', so a SQL LIKE or {@code =} on the key decides an ID value exactly as
     * {@link ThingFilter#matchesId} does.
     */
    public static boolean isKeyableId(String id) {
        return id != null && id.length() <= ThingFilter.MAX_NAME_CODE_POINTS && KEYABLE_ID.matcher(id).matches();
    }

    private static void addIdKey(Set<String> keys, Family family, String id) {
        if (isKeyableId(id)) keys.add(family.idTag() + id);
    }

    private static void addRawId(List<String> ids, CompoundTag part) {
        if (part.contains("id", Tag.TAG_STRING)) {
            String id = part.getString("id");
            if (!id.isBlank()) ids.add(id);
        }
    }

    /** The stored subject identity; a row without one cannot be read at all. */
    private String subject() {
        if (subject == null || subject.isBlank()) {
            throw EventTrailQueryException.dataReadFailure(
                    new IllegalArgumentException("Stored subject identity is missing"));
        }
        return subject;
    }

    /** The subject's logged name as the read path decodes it, split by {@link #shownNames(String)}. */
    private List<String> shownNames() {
        AuditPayloadCodec.DecodedProjection decoded = projection();
        if (decoded == null) return List.of();
        String shown = decoded.subjectPresentationIdentity();
        if (ThingFilters.ITEM_ACTIONS.contains(action) && shown != null) {
            // Drop, pickup and use rows log "<count>x <name>" (the item evidence normalizers): key the name.
            Matcher count = ITEM_COUNT_PREFIX.matcher(shown);
            if (count.lookingAt()) shown = shown.substring(count.end());
        }
        return shownNames(shown);
    }

    /**
     * The container's logged name on a container access or transfer row, split by {@link #shownNames(String)}: the
     * subject the read path decodes, when it is a block or container (as the removed name: filter read it).
     */
    private List<String> containerNames() {
        AuditPayloadCodec.DecodedProjection decoded = projection();
        if (decoded == null) return List.of();
        AuditSubject.Kind kind = decoded.subjectKind();
        if (kind != AuditSubject.Kind.BLOCK && kind != AuditSubject.Kind.CONTAINER) return List.of();
        return shownNames(decoded.subjectPresentationIdentity());
    }

    /**
     * The row as the read path decodes it, or null when the codec reports its evidence unavailable (an older or
     * unreadable payload format, which has no logged name). A row the read path would refuse fails with the
     * data-read failure (the same failure on every later call).
     */
    private AuditPayloadCodec.DecodedProjection projection() {
        if (!projectionRead) {
            projectionRead = true;
            try {
                AuditPayloadCodec.DecodedProjection decoded = Objects.requireNonNull(
                        codec.decode(action, subject(), payload), "payload codec returned no projection");
                projection = decoded.evidence() instanceof AuditEvidence.Unavailable ? null : decoded;
            } catch (EventTrailQueryException failure) {
                projectionFailure = failure;
            } catch (RuntimeException undecodable) {
                projectionFailure = EventTrailQueryException.dataReadFailure(undecodable);
            }
        }
        if (projectionFailure != null) throw projectionFailure;
        return projection;
    }

    /** The victim's logged names (see {@link #identityNames}). */
    private List<String> victimNames() {
        CompoundTag root = entityTag();
        return root == null ? List.of() : identityNames(root.getCompound("victim"));
    }

    /**
     * The entities the damage names: the direct and the causing entity, each when stored. Between them they are
     * the killer and the "via" entity (EntityKillAttribution.killingEntity picks which one is the killer), or
     * one entity that is both direct and causing.
     */
    private List<CompoundTag> damageEntities() {
        CompoundTag root = entityTag();
        if (root == null) return List.of();
        CompoundTag damage = root.getCompound("damage");
        List<CompoundTag> parts = new ArrayList<>(2);
        for (String key : List.of("direct", "causing")) {
            if (damage.contains(key, Tag.TAG_COMPOUND) && !damage.getCompound(key).isEmpty()) {
                parts.add(damage.getCompound(key));
            }
        }
        return parts;
    }

    /** The weapon's stored item ID on a kill or death row (as the row's weapon label reads it), or null. */
    private String weaponId() {
        CompoundTag root = entityTag();
        if (root == null) return null;
        CompoundTag damage = root.getCompound("damage");
        if (!damage.contains("weapon", Tag.TAG_COMPOUND)) return null;
        String id = damage.getCompound("weapon").getString("id").replace("\"", "");
        return id.isBlank() ? null : id;
    }

    /** The entity payload's tag, or null when the payload is not a readable entity payload. */
    private CompoundTag entityTag() {
        if (!entityTagRead) {
            entityTagRead = true;
            EntityEventPayloadCodec.DecodedPayload decoded = EntityEventPayloadCodec.decode(payload);
            entityTag = decoded.successful() ? decoded.tag() : null;
        }
        return entityTag;
    }

    /** A stored entity identity's type ID, or null. */
    static String identityId(CompoundTag identity) {
        if (!identity.contains("id", Tag.TAG_STRING)) return null;
        String id = identity.getString("id");
        return id.isBlank() ? null : id;
    }

    /** A stored entity identity's logged names: its custom name, display name, type name and canonical name. */
    static List<String> identityNames(CompoundTag identity) {
        List<String> names = new ArrayList<>(4);
        for (String key : List.of("custom_name", "display_name", "type_name", "canonical_name")) {
            String name = identity.getString(key);
            if (!name.isBlank()) names.add(name);
        }
        return names;
    }

    /** A block row's block ID: the stored block state up to its property list. */
    static String blockId(String blockState) {
        int properties = blockState.indexOf('[');
        return properties < 0 ? blockState : blockState.substring(0, properties);
    }

    /** The item ID that opens a container transfer payload ({@code PREFIX + itemId + '|' ...}), or null. */
    static String transferItemId(String payload) {
        String prefix = ContainerTransferPayloadCodec.PREFIX;
        if (payload == null || !payload.startsWith(prefix)) return null;
        int end = payload.indexOf('|', prefix.length());
        return end < 0 ? null : payload.substring(prefix.length(), end);
    }

    /**
     * The names a logged name shows: the whole text, and for {@code Real (renamed "Custom")} (and
     * {@code Real (renamed, name unreadable)}) also the real and the custom name on their own.
     */
    static List<String> shownNames(String shown) {
        if (shown == null || shown.isBlank()) return List.of();
        List<String> names = new ArrayList<>(3);
        names.add(shown);
        int renamed = shown.indexOf(RENAMED);
        if (renamed > 0) {
            names.add(shown.substring(0, renamed));
            String rest = shown.substring(renamed + RENAMED.length());
            if (rest.length() >= 3 && rest.startsWith("\"") && rest.endsWith("\")")) {
                names.add(unquote(rest.substring(1, rest.length() - 2)));
            }
        }
        return names;
    }

    /** Undoes DisplayNameResolver.quoted: {@code \\} and {@code \"} back to one character. */
    private static String unquote(String quoted) {
        StringBuilder text = new StringBuilder(quoted.length());
        for (int index = 0; index < quoted.length(); index++) {
            char character = quoted.charAt(index);
            if (character == '\\' && index + 1 < quoted.length()) character = quoted.charAt(++index);
            text.append(character);
        }
        return text.toString();
    }
}
