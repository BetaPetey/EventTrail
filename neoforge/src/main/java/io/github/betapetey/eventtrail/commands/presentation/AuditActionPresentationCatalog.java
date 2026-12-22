package io.github.betapetey.eventtrail.commands.presentation;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.AuditRecord;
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

    private final Map<AuditAction, String> labels;
    private final Map<AuditAction, AuditRowView.Verb> verbs;

    public AuditActionPresentationCatalog() {
        EnumMap<AuditAction, String> configured = new EnumMap<>(AuditAction.class);
        configured.put(AuditAction.BLOCK_BREAK, "Break Block");
        configured.put(AuditAction.BLOCK_PLACE, "Place Block");
        configured.put(AuditAction.CONTAINER_ACCESS, "Access Container");
        configured.put(AuditAction.CONTAINER_DEPOSIT, "Added Item");
        configured.put(AuditAction.CONTAINER_WITHDRAWAL, "Removed Item");
        configured.put(AuditAction.ENTITY_KILL, "Kill Entity");
        configured.put(AuditAction.ENTITY_DEATH, "Entity Death");
        configured.put(AuditAction.ITEM_DROP, "Drop Item");
        configured.put(AuditAction.ITEM_PICKUP, "Pick Up Item");
        configured.put(AuditAction.ITEM_USE, "Use Item");
        configured.put(AuditAction.EXPLOSION, "Explosion");
        if (configured.size() != AuditAction.catalog().size()) {
            throw new IllegalStateException("Every EventTrail action requires a presentation label");
        }
        labels = Map.copyOf(configured);

        EnumMap<AuditAction, AuditRowView.Verb> rowVerbs = new EnumMap<>(AuditAction.class);
        rowVerbs.put(AuditAction.BLOCK_BREAK, new AuditRowView.Verb("broke"));
        rowVerbs.put(AuditAction.BLOCK_PLACE, new AuditRowView.Verb("placed"));
        rowVerbs.put(AuditAction.CONTAINER_ACCESS, new AuditRowView.Verb("accessed"));
        rowVerbs.put(AuditAction.CONTAINER_DEPOSIT, new AuditRowView.Verb("added"));
        rowVerbs.put(AuditAction.CONTAINER_WITHDRAWAL, new AuditRowView.Verb("took"));
        rowVerbs.put(AuditAction.ENTITY_KILL, new AuditRowView.Verb("killed"));
        rowVerbs.put(AuditAction.ENTITY_DEATH, new AuditRowView.Verb("died"));
        rowVerbs.put(AuditAction.ITEM_DROP, new AuditRowView.Verb("dropped"));
        rowVerbs.put(AuditAction.ITEM_PICKUP, new AuditRowView.Verb("picked up"));
        rowVerbs.put(AuditAction.ITEM_USE, new AuditRowView.Verb("used"));
        rowVerbs.put(AuditAction.EXPLOSION, new AuditRowView.Verb("blew up"));
        if (rowVerbs.size() != AuditAction.catalog().size()) {
            throw new IllegalStateException("Every EventTrail action requires a row verb");
        }
        verbs = Map.copyOf(rowVerbs);
    }

    public String label(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        if (record.evidence() instanceof AuditEvidence.ContainerAccess access) {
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
        if (record.evidence() instanceof AuditEvidence.ContainerTransfer transfer
                && trashTransfer(record.action(), transfer)) {
            return record.action() == AuditAction.CONTAINER_DEPOSIT ? PUT_INTO_TRASH : TAKEN_FROM_TRASH;
        }
        return label(record.action());
    }

    public String label(AuditAction action) {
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
    public AuditRowView.Verb verb(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        if (record.evidence() instanceof AuditEvidence.ContainerAccess access) {
            return new AuditRowView.Verb(access.phase() == AuditEvidence.AccessPhase.OPEN ? "opened" : "closed");
        }
        if (lossRow(record)) return new AuditRowView.Verb("destroyed");
        if (record.evidence() instanceof AuditEvidence.ContainerTransfer transfer
                && record.action() == AuditAction.CONTAINER_DEPOSIT
                && trashTransfer(record.action(), transfer)) {
            return new AuditRowView.Verb("put");
        }
        return verb(record.action());
    }

    public AuditRowView.Verb verb(AuditAction action) {
        AuditRowView.Verb verb = verbs.get(Objects.requireNonNull(action, "action"));
        if (verb == null) throw new IllegalArgumentException("Unsupported EventTrail action");
        return verb;
    }

    /** GF-TRASHTARGET: whether the row is a trash target's row (its text gets the " (trash)" note). */
    public boolean trashRow(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        if (record.evidence() instanceof AuditEvidence.ContainerAccess access) {
            return ContainerAccessPayloadCodec.trashTarget(access.encodedPayload());
        }
        return record.evidence() instanceof AuditEvidence.ContainerTransfer transfer
                && !lossRow(record) && trashTransfer(record.action(), transfer);
    }

    /** An explicit loss deposit into a trash target, proven by the stored transfer payload. */
    public boolean lossRow(AuditRecord record) {
        return lossProvider(record) != null;
    }

    /** A direct-store loss whose detail includes the inventory-full note. */
    public boolean inventoryFullLoss(AuditRecord record) {
        return INVENTORY_FULL_PROVIDER.equals(lossProvider(record));
    }

    private static String lossProvider(AuditRecord record) {
        if (record == null || record.action() != AuditAction.CONTAINER_DEPOSIT
                || !(record.evidence() instanceof AuditEvidence.ContainerTransfer transfer)) return null;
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
    public boolean itemsNotTracked(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        return record.evidence() instanceof AuditEvidence.ContainerAccess access
                && !ContainerAccessPayloadCodec.trashTarget(access.encodedPayload())
                && ContainerAccessPayloadCodec.itemsNotTracked(access.encodedPayload());
    }

    /**
     * GF-TRASHTARGET: whether an item row's stored payload decodes, names a {@link BackingContextKind#TRASH} target,
     * and agrees with the row's action. Anything else keeps the ordinary label; never throws.
     */
    private static boolean trashTransfer(AuditAction action, AuditEvidence.ContainerTransfer transfer) {
        try {
            ContainerTransferPayloadCodec.DecodeResult decoded =
                    ContainerTransferPayloadCodec.decode(transfer.encodedPayload());
            if (!decoded.successful() || decoded.payload().backingContextKind() != BackingContextKind.TRASH) {
                return false;
            }
            TransactionDirection direction = decoded.payload().direction();
            return action == AuditAction.CONTAINER_DEPOSIT
                    ? direction == TransactionDirection.DEPOSIT
                    : action == AuditAction.CONTAINER_WITHDRAWAL && direction == TransactionDirection.WITHDRAWAL;
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }
}
