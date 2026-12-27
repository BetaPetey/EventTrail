package io.github.betapetey.eventtrail.commands.presentation;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPayloadCodec;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransferPayloadCodec;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Plain-language action vocabulary shared by inspect and structured lookup. */
public final class AuditActionPresentationCatalog {
    /** Own-slot screens "opened" line: appended to the open and close label of a row marked "items not tracked". */
    public static final String ITEMS_NOT_TRACKED_SUFFIX = " (items not tracked)";
    public static final String STORE_NOT_VERIFIED_SUFFIX = " (store not verified)";
    /**
     * GF-TRASHTARGET (Question 15): ordinary trash rows say "put into trash" or "taken from trash".
     * An explicit loss deposit into a trash target says "destroyed". Neither reads as a block's container.
     */
    public static final String PUT_INTO_TRASH = "Put Into Trash";
    public static final String TAKEN_FROM_TRASH = "Taken From Trash";
    public static final String OPEN_TRASH = "Open Trash";
    public static final String CLOSE_TRASH = "Close Trash";
    public static final String DESTROYED_ITEM = "Destroyed Item";
    public static final String LOSS_SUFFIX = ".loss";
    public static final String INVENTORY_FULL_PROVIDER = "eventtrail.directstore.loss";

    private final Map<ActionKind, String> labels;
    private final Map<ActionKind, AuditRowView.Verb> verbs;

    public AuditActionPresentationCatalog() {
        EnumMap<ActionKind, String> configured = new EnumMap<>(ActionKind.class);
        configured.put(ActionKind.BROKE, "Break Block");
        configured.put(ActionKind.PLACED, "Place Block");
        configured.put(ActionKind.BLEW_UP, "Explosion");
        configured.put(ActionKind.OPENED_OR_CLOSED, "Access Container");
        configured.put(ActionKind.PUT_IN, "Added Item");
        configured.put(ActionKind.TOOK_OUT, "Removed Item");
        configured.put(ActionKind.DROPPED, "Drop Item");
        configured.put(ActionKind.PICKED_UP, "Pick Up Item");
        configured.put(ActionKind.USED_AMMO, "Use Item");
        configured.put(ActionKind.KILLED, "Kill Entity");
        configured.put(ActionKind.DIED, "Entity Death");
        if (configured.size() != ActionKind.all().size()) {
            throw new IllegalStateException("Every EventTrail action requires a presentation label");
        }
        labels = Map.copyOf(configured);

        EnumMap<ActionKind, AuditRowView.Verb> rowVerbs = new EnumMap<>(ActionKind.class);
        rowVerbs.put(ActionKind.BROKE, new AuditRowView.Verb("broke"));
        rowVerbs.put(ActionKind.PLACED, new AuditRowView.Verb("placed"));
        rowVerbs.put(ActionKind.BLEW_UP, new AuditRowView.Verb("blew up"));
        rowVerbs.put(ActionKind.OPENED_OR_CLOSED, new AuditRowView.Verb("accessed"));
        rowVerbs.put(ActionKind.PUT_IN, new AuditRowView.Verb("added"));
        rowVerbs.put(ActionKind.TOOK_OUT, new AuditRowView.Verb("took"));
        rowVerbs.put(ActionKind.DROPPED, new AuditRowView.Verb("dropped"));
        rowVerbs.put(ActionKind.PICKED_UP, new AuditRowView.Verb("picked up"));
        rowVerbs.put(ActionKind.USED_AMMO, new AuditRowView.Verb("used"));
        rowVerbs.put(ActionKind.KILLED, new AuditRowView.Verb("killed"));
        rowVerbs.put(ActionKind.DIED, new AuditRowView.Verb("died"));
        if (rowVerbs.size() != ActionKind.all().size()) {
            throw new IllegalStateException("Every EventTrail action requires a row verb");
        }
        verbs = Map.copyOf(rowVerbs);
    }

    public String label(TrailEntry record) {
        Objects.requireNonNull(record, "record");
        if (record.details() instanceof AuditEvidence.ContainerAccess access) {
            boolean open = access.phase() == AuditEvidence.AccessPhase.OPEN;
            // GF-TRASHTARGET: a trash target's open and close rows name a trash, not a container.
            if (ContainerAccessPayloadCodec.trashTarget(access.encodedPayload())) {
                return open ? OPEN_TRASH : CLOSE_TRASH;
            }
            String label = open ? "Open Container" : "Close Container";
            // Own-slot screens "opened" line (Owner decision A, 11-14): the row's screen records no item moves.
            return ContainerAccessPayloadCodec.itemsNotTracked(access.encodedPayload())
                    ? label + ITEMS_NOT_TRACKED_SUFFIX
                    : label;
        }
        if (lossRow(record)) return DESTROYED_ITEM;
        if (record.details() instanceof AuditEvidence.ContainerTransfer transfer
                && trashTransfer(record.kind(), transfer)) {
            return record.kind() == ActionKind.PUT_IN ? PUT_INTO_TRASH : TAKEN_FROM_TRASH;
        }
        return label(record.kind());
    }

    public String label(ActionKind action) {
        String label = labels.get(Objects.requireNonNull(action, "action"));
        if (label == null) throw new IllegalArgumentException("Unsupported EventTrail action");
        return label;
    }

    /**
     * The row's lower-case action word (Design B, design03.py VERB). The words the Owner's pictures did not show are
     * lead calls (plan G4): closed, accessed, died, blew up, and "put" for an ordinary trash deposit. A loss deposit
     * says "destroyed". Every action word is drawn GRAY (Owner Q443 B); the renderer
     * sets the colour, so no word carries one here.
     */
    public AuditRowView.Verb verb(TrailEntry record) {
        Objects.requireNonNull(record, "record");
        if (record.details() instanceof AuditEvidence.ContainerAccess access) {
            return new AuditRowView.Verb(access.phase() == AuditEvidence.AccessPhase.OPEN ? "opened" : "closed");
        }
        if (lossRow(record)) return new AuditRowView.Verb("destroyed");
        if (record.details() instanceof AuditEvidence.ContainerTransfer transfer
                && record.kind() == ActionKind.PUT_IN
                && trashTransfer(record.kind(), transfer)) {
            return new AuditRowView.Verb("put");
        }
        return verb(record.kind());
    }

    public AuditRowView.Verb verb(ActionKind action) {
        AuditRowView.Verb verb = verbs.get(Objects.requireNonNull(action, "action"));
        if (verb == null) throw new IllegalArgumentException("Unsupported EventTrail action");
        return verb;
    }

    /** GF-TRASHTARGET: whether the row is a trash target's row (its text gets the " (trash)" note). */
    public boolean trashRow(TrailEntry record) {
        Objects.requireNonNull(record, "record");
        if (record.details() instanceof AuditEvidence.ContainerAccess access) {
            return ContainerAccessPayloadCodec.trashTarget(access.encodedPayload());
        }
        return record.details() instanceof AuditEvidence.ContainerTransfer transfer
                && !lossRow(record) && trashTransfer(record.kind(), transfer);
    }

    /** An explicit loss deposit into a trash target, proven by the stored transfer payload. */
    public boolean lossRow(TrailEntry record) {
        return lossProvider(record) != null;
    }

    /** A direct-store loss whose detail includes the inventory-full note. */
    public boolean inventoryFullLoss(TrailEntry record) {
        return INVENTORY_FULL_PROVIDER.equals(lossProvider(record));
    }

    private static String lossProvider(TrailEntry record) {
        if (record == null || record.kind() != ActionKind.PUT_IN
                || !(record.details() instanceof AuditEvidence.ContainerTransfer transfer)) return null;
        try {
            ContainerTransferPayloadCodec.DecodeResult decoded =
                    ContainerTransferPayloadCodec.decode(transfer.encodedPayload());
            if (!decoded.successful() || decoded.payload().backingContextKind() != BackingContextKind.TRASH
                    || decoded.payload().direction() != TransactionDirection.DEPOSIT) return null;
            String provider = decoded.payload().providerId();
            return provider != null && provider.endsWith(LOSS_SUFFIX) ? provider : null;
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
    }

    /** Own-slot screens: whether an access row's screen records no item moves. */
    public boolean itemsNotTracked(TrailEntry record) {
        Objects.requireNonNull(record, "record");
        return record.details() instanceof AuditEvidence.ContainerAccess access
                && !ContainerAccessPayloadCodec.trashTarget(access.encodedPayload())
                && ContainerAccessPayloadCodec.itemsNotTracked(access.encodedPayload());
    }

    /**
     * GF-TRASHTARGET: whether an item row's stored payload decodes, names a {@link BackingContextKind#TRASH} target,
     * and agrees with the row's action. Anything else keeps the ordinary label; never throws.
     */
    private static boolean trashTransfer(ActionKind action, AuditEvidence.ContainerTransfer transfer) {
        try {
            ContainerTransferPayloadCodec.DecodeResult decoded =
                    ContainerTransferPayloadCodec.decode(transfer.encodedPayload());
            if (!decoded.successful() || decoded.payload().backingContextKind() != BackingContextKind.TRASH) {
                return false;
            }
            TransactionDirection direction = decoded.payload().direction();
            return action == ActionKind.PUT_IN
                    ? direction == TransactionDirection.DEPOSIT
                    : action == ActionKind.TOOK_OUT && direction == TransactionDirection.WITHDRAWAL;
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }
}
