package io.github.betapetey.eventtrail.audit;

import io.github.betapetey.eventtrail.events.block.TrackingLimitText;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * One line of the log. It never changes once it's made, so any thread may read it without a lock.
 *
 * <p>Recorders use {@link #now} and {@link #at}, which refuse an entry whose details say something else than its
 * fields. {@link #fromStorage} is only for entries that are read back.
 */
public final class TrailEntry {
    private final AuditAttribution who;
    private final ActionKind kind;
    private final AuditSubject about;
    private final AuditEvidence details;
    private final AuditLocation where;
    // Milliseconds, not an Instant: storage keeps no more, and an entry read back has to equal the one written.
    private final long epochMillis;

    private TrailEntry(
            AuditAttribution who,
            ActionKind kind,
            AuditSubject about,
            AuditEvidence details,
            AuditLocation where,
            long epochMillis) {
        this.who = Objects.requireNonNull(who, "who");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.about = Objects.requireNonNull(about, "about");
        this.details = Objects.requireNonNull(details, "details");
        this.where = Objects.requireNonNull(where, "where");
        if (epochMillis < 0L) throw new IllegalArgumentException("An entry can't be older than 1970");
        this.epochMillis = epochMillis;
        validateCompatibility(kind, who, about, details);
    }

    /** An entry for something that happens right now. */
    public static TrailEntry now(
            AuditAttribution who,
            ActionKind kind,
            AuditSubject about,
            AuditEvidence details,
            AuditLocation where,
            Clock clock) {
        return at(who, kind, about, details, where, clock.millis());
    }

    /** An entry that shares its time with others, such as the parts of one explosion. */
    public static TrailEntry at(
            AuditAttribution who,
            ActionKind kind,
            AuditSubject about,
            AuditEvidence details,
            AuditLocation where,
            long epochMillis) {
        TrailEntry entry = new TrailEntry(who, kind, about, details, where, epochMillis);
        entry.validateForPersistence();
        return entry;
    }

    /** An entry as it was stored, even if its details can't be read any more. Never for something new. */
    public static TrailEntry fromStorage(
            AuditAttribution who,
            ActionKind kind,
            AuditSubject about,
            AuditEvidence details,
            AuditLocation where,
            long epochMillis) {
        return new TrailEntry(who, kind, about, details, where, epochMillis);
    }

    public AuditAttribution who() {
        return who;
    }

    public ActionKind kind() {
        return kind;
    }

    public AuditSubject about() {
        return about;
    }

    public AuditEvidence details() {
        return details;
    }

    public AuditLocation where() {
        return where;
    }

    public long epochMillis() {
        return epochMillis;
    }

    public Instant happenedAt() {
        return Instant.ofEpochMilli(epochMillis);
    }

    void validateForPersistence() {
        validatePersistableProjection();
    }

    private void validatePersistableProjection() {
        if (details instanceof AuditEvidence.Unavailable) {
            throw new IllegalArgumentException(
                    "Unavailable stored evidence cannot be captured as a new audit fact");
        }
        if (who.indexedParty().kind()
                == AuditAttribution.IdentityKind.UNCLASSIFIED_PLAYER) {
            throw new IllegalArgumentException(
                    "An unclassified restored actor cannot be captured as a new audit fact");
        }

        AuditPayloadCodec.DecodedProjection projection =
                ProductionAuditPayloadCodec.instance().decode(
                        kind, about.technicalIdentity(), details.encodedPayload());
        if (projection.evidence() instanceof AuditEvidence.Unavailable
                || !details.equals(projection.evidence())
                || about.kind() != projection.subjectKind()
                || !about.presentationIdentity().equals(
                        projection.subjectPresentationIdentity())) {
            throw new IllegalArgumentException(
                    "Audit evidence does not match its typed action and subject projection");
        }

        AuditPayloadCodec.AttributionTraits traits = projection.attribution();
        if (who.indexedParty().kind() != traits.indexedIdentityKind()
                || who.causeKind() != traits.causeKind()
                || who.causality() != traits.causality()
                || !Objects.equals(who.causeDetail(), traits.causeDetail())) {
            throw new IllegalArgumentException(
                    "Audit evidence does not match its typed attribution projection");
        }
        AuditPayloadCodec.IndexedPartyBinding binding = traits.indexedPartyBinding();
        if (binding != null
                && (!binding.playerId().equals(who.indexedParty().playerId())
                || !AuditAttribution.sameIndexedName(
                        who.indexedParty().canonicalName(), binding.canonicalName()))) {
            throw new IllegalArgumentException(
                    "Audit evidence does not match its indexed player identity");
        }
        if (projection.exactLocation() != null
                && !projection.exactLocation().equals(where)) {
            throw new IllegalArgumentException(
                    "Audit evidence does not match its exact event location");
        }
        if (projection.occurrenceConstraint() != null
                && !projection.occurrenceConstraint().permits(epochMillis())) {
            throw new IllegalArgumentException(
                    "Audit evidence does not match its occurrence time");
        }
    }

    private static void validateCompatibility(
            ActionKind kind,
            AuditAttribution who,
            AuditSubject about,
            AuditEvidence details) {
        if (kind.detailsFamily() != details.kind()) {
            throw new IllegalArgumentException("Action and evidence kind do not match");
        }
        if (kind.namedRole() != who.indexedParty().role()) {
            throw new IllegalArgumentException("Action and indexed-party role do not match");
        }

        boolean subjectMatches = switch (details.kind()) {
            case BLOCK -> about.kind() == AuditSubject.Kind.BLOCK
                    || kind == ActionKind.BLEW_UP && about.kind() == AuditSubject.Kind.OPERATION
                    || isTrackingLimitSummary(kind, about);
            case ITEM -> about.kind() == AuditSubject.Kind.ITEM;
            case ENTITY -> about.kind() == AuditSubject.Kind.ENTITY;
            case CONTAINER_ACCESS, CONTAINER_TRANSFER -> about.kind() == AuditSubject.Kind.CONTAINER;
        };
        if (!subjectMatches) throw new IllegalArgumentException("Subject and evidence kind do not match");

        if (details instanceof AuditEvidence.ContainerTransfer transfer
                && transfer.direction() != kind.moveDirection()) {
            throw new IllegalArgumentException("Container transfer direction does not match its action");
        }

        if (details instanceof AuditEvidence.Item item) {
            if (item.outcome() != kind.itemWay()) {
                throw new IllegalArgumentException("Item outcome does not match its action");
            }
        }
        if (details instanceof AuditEvidence.Entity entity) {
            AuditEvidence.EntityOutcome required = kind == ActionKind.KILLED
                    ? AuditEvidence.EntityOutcome.KILL
                    : AuditEvidence.EntityOutcome.DEATH;
            if (entity.outcome() != required) {
                throw new IllegalArgumentException("Entity outcome does not match its action");
            }
        }
    }

    private static boolean isTrackingLimitSummary(ActionKind kind, AuditSubject about) {
        return (kind == ActionKind.PLACED || kind == ActionKind.BROKE)
                && about.kind() == AuditSubject.Kind.OPERATION
                && TrackingLimitText.TECHNICAL_IDENTITY.equals(about.technicalIdentity())
                && TrackingLimitText.isPresentation(about.presentationIdentity());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TrailEntry that
                && who.equals(that.who)
                && kind == that.kind
                && about.equals(that.about)
                && details.equals(that.details)
                && where.equals(that.where)
                && epochMillis == that.epochMillis;
    }

    @Override
    public int hashCode() {
        return Objects.hash(who, kind, about, details, where, epochMillis);
    }

    /** For a failed test. It holds players' texts, so it must not go into the server log. */
    @Override
    public String toString() {
        return "TrailEntry[" + who + ", " + kind + ", " + about + ", " + details + ", " + where + ", " + happenedAt() + "]";
    }
}
