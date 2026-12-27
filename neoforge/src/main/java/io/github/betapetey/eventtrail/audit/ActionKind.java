package io.github.betapetey.eventtrail.audit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What a player can do that ends up in the log. Every entry has exactly one of these.
 *
 * <p>The text in quotes is stored in databases and in the waiting room on disk. Once released, it never changes and is
 * never given to another kind, whatever the constant is called later.
 */
public enum ActionKind {
    // The world's blocks
    BROKE("broke", AuditEvidence.Kind.BLOCK),
    PLACED("placed", AuditEvidence.Kind.BLOCK),
    BLEW_UP("blew-up", AuditEvidence.Kind.BLOCK),

    // Containers
    OPENED_OR_CLOSED("opened-or-closed", AuditEvidence.Kind.CONTAINER_ACCESS),
    PUT_IN("put-in", AuditEvidence.TransferDirection.DEPOSIT),
    TOOK_OUT("took-out", AuditEvidence.TransferDirection.WITHDRAWAL),

    // A player's own items
    DROPPED("dropped", AuditEvidence.ItemOutcome.DROP),
    PICKED_UP("picked-up", AuditEvidence.ItemOutcome.PICKUP),
    USED_AMMO("used-ammo", AuditEvidence.ItemOutcome.USE),

    // Life and death. A kill names the killer, a death names the player who died.
    KILLED("killed", AuditEvidence.Kind.ENTITY),
    DIED("died", AuditEvidence.Kind.ENTITY, AuditAttribution.IndexedRole.VICTIM);

    private static final List<ActionKind> ALL = List.of(values());
    private static final Map<String, ActionKind> BY_CODE = indexByCode(ALL, ActionKind::code);

    private final String code;
    private final AuditEvidence.Kind detailsFamily;
    private final AuditAttribution.IndexedRole namedRole;
    private final AuditEvidence.TransferDirection moveDirection;
    private final AuditEvidence.ItemOutcome itemWay;

    ActionKind(String code, AuditEvidence.Kind detailsFamily) {
        this(code, detailsFamily, AuditAttribution.IndexedRole.ACTOR);
    }

    ActionKind(String code, AuditEvidence.Kind detailsFamily, AuditAttribution.IndexedRole namedRole) {
        this(code, detailsFamily, namedRole, null, null);
    }

    ActionKind(String code, AuditEvidence.TransferDirection moveDirection) {
        this(code, AuditEvidence.Kind.CONTAINER_TRANSFER, AuditAttribution.IndexedRole.ACTOR, moveDirection, null);
    }

    ActionKind(String code, AuditEvidence.ItemOutcome itemWay) {
        this(code, AuditEvidence.Kind.ITEM, AuditAttribution.IndexedRole.ACTOR, null, itemWay);
    }

    ActionKind(
            String code,
            AuditEvidence.Kind detailsFamily,
            AuditAttribution.IndexedRole namedRole,
            AuditEvidence.TransferDirection moveDirection,
            AuditEvidence.ItemOutcome itemWay) {
        this.code = code;
        this.detailsFamily = detailsFamily;
        this.namedRole = namedRole;
        this.moveDirection = moveDirection;
        this.itemWay = itemWay;
    }

    /** Every kind, always in the same order. */
    public static List<ActionKind> all() {
        return ALL;
    }

    /** Empty for a code that this version doesn't know. The caller decides what that means; it's never "no match". */
    public static Optional<ActionKind> fromCode(String code) {
        return Optional.ofNullable(BY_CODE.get(code));
    }

    public String code() {
        return code;
    }

    public AuditEvidence.Kind detailsFamily() {
        return detailsFamily;
    }

    /** Whether the player named in the entry did it, or is the one it happened to. */
    public AuditAttribution.IndexedRole namedRole() {
        return namedRole;
    }

    public AuditEvidence.TransferDirection moveDirection() {
        if (moveDirection == null) throw new IllegalStateException(this + " doesn't move items in or out");
        return moveDirection;
    }

    public AuditEvidence.ItemOutcome itemWay() {
        if (itemWay == null) throw new IllegalStateException(this + " isn't about a player's own item");
        return itemWay;
    }

    /** What happened, for texts about details that can't be read: the word behind {@code action:} where there's one. */
    public String actionWord() {
        return switch (this) {
            case BROKE -> "break";
            case PLACED -> "place";
            case BLEW_UP -> "explosion";
            case OPENED_OR_CLOSED -> "container_access";
            case PUT_IN -> "container_deposit";
            case TOOK_OUT -> "container_withdrawal";
            case DROPPED -> "drop";
            case PICKED_UP -> "pickup";
            case USED_AMMO -> "use";
            case KILLED -> "kill";
            case DIED -> "death";
        };
    }

    /** Fails on a missing, unusable or repeated code, so that such a mistake stops the start and not an entry. */
    static <K> Map<String, K> indexByCode(List<K> kinds, Function<K, String> codeOf) {
        Map<String, K> index = new HashMap<>();
        for (K kind : kinds) {
            String code = codeOf.apply(kind);
            if (!isUsableCode(code)) throw new IllegalStateException(kind + " has no usable code");
            K other = index.put(code, kind);
            if (other != null) throw new IllegalStateException(kind + " and " + other + " have the same code");
        }
        // Not Map.copyOf: that map throws when it's asked for null, and a damaged row can hold one.
        return index;
    }

    private static boolean isUsableCode(String code) {
        return code != null
                && !code.isEmpty()
                && code.length() <= StoredListText.ACTION_CHARS
                && code.chars().allMatch(letter -> letter > ' ' && letter < 127);
    }
}
