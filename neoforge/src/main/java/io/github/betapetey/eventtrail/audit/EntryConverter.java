package io.github.betapetey.eventtrail.audit;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

import java.util.Objects;
import java.util.UUID;

/** The way from an entry to its flat form and back. */
public final class EntryConverter {
    private static final long ROW_FIXED_RETAINED_BYTES = 512L;
    private static final long STRING_FIXED_RETAINED_BYTES = 40L;
    private final AuditPayloadCodec payloadCodec;

    public EntryConverter(AuditPayloadCodec payloadCodec) {
        this.payloadCodec = Objects.requireNonNull(payloadCodec, "payloadCodec");
    }

    public static FlatEntry encode(TrailEntry record) {
        if (record == null) throw new IllegalArgumentException("record must not be null");
        record.validateForPersistence();

        // Nothing is shortened or trimmed here: a changed text would no longer agree with the details.
        AuditAttribution.IndexedParty party = record.who().indexedParty();
        BlockPos block = record.where().position();
        return new FlatEntry(
                new FlatEntry.Who(party.storageId(), party.canonicalName()),
                new FlatEntry.What(
                        record.kind().code(),
                        record.about().technicalIdentity(),
                        record.details().encodedPayload()),
                new FlatEntry.Where(
                        record.where().dimensionId().toString(), block.getX(), block.getY(), block.getZ()),
                record.epochMillis());
    }

    public TrailEntry decode(FlatEntry row) {
        if (row == null) throw new IllegalArgumentException("row must not be null");
        if (row.epochMillis() < 0L) throw new IllegalArgumentException("Stored timestamp is negative");

        ActionKind action = ActionKind.fromCode(row.what().kindCode())
                .orElseThrow(() -> new IllegalArgumentException("Unknown action code"));
        ResourceLocation dimension = storedDimension(row.where().dimension());
        if (row.what().about() == null || row.what().about().isBlank()) {
            throw new IllegalArgumentException("Stored subject identity is missing");
        }

        AuditPayloadCodec.DecodedProjection projection = Objects.requireNonNull(
                payloadCodec.decode(action, row.what().about(), row.what().details()),
                "payload codec returned no projection");
        AuditEvidence evidence = projection.evidence();
        AuditPayloadCodec.AttributionTraits traits = projection.attribution();
        if (evidence instanceof AuditEvidence.Unavailable
                && AuditAttribution.NO_PLAYER_ID.equals(row.who().id())) {
            traits = new AuditPayloadCodec.AttributionTraits(
                    AuditAttribution.IdentityKind.NO_PLAYER_DID_IT,
                    AuditAttribution.CauseKind.NO_PLAYER_DID_IT,
                    AuditAttribution.Causality.UNATTRIBUTED,
                    null);
        }
        AuditAttribution attribution = decodeAttribution(action, row, traits);
        validateIndexedPartyBinding(attribution, traits.indexedPartyBinding());
        AuditLocation location = new AuditLocation(
                dimension, new BlockPos(row.where().x(), row.where().y(), row.where().z()));
        if (projection.exactLocation() != null
                && !projection.exactLocation().equals(location)) {
            AuditLocation exact = projection.exactLocation();

            if (StoredListText.isShortened(row.where().dimension())
                    && exact.position().equals(location.position())
                    && StoredListText.fitCharacters(exact.dimensionId().toString(), StoredListText.WORLD_CHARS)
                    .equals(row.where().dimension())) {
                location = exact;
            } else {
                throw new IllegalArgumentException(
                        "Stored location conflicts with its typed evidence payload");
            }
        }
        if (projection.occurrenceConstraint() != null
                && !projection.occurrenceConstraint().permits(row.epochMillis())) {
            throw new IllegalArgumentException(
                    "Stored timestamp conflicts with its typed evidence payload");
        }

        AuditSubject subject = new AuditSubject(
                projection.subjectKind(), row.what().about(), projection.subjectPresentationIdentity());
        return TrailEntry.fromStorage(attribution, action, subject, evidence, location, row.epochMillis());
    }

    static ResourceLocation storedDimension(String stored) {
        ResourceLocation dimension = ResourceLocation.tryParse(stored);
        if (dimension != null && dimension.toString().equals(stored)) return dimension;
        if (StoredListText.isShortened(stored) && stored.indexOf(':') < 0) {
            ResourceLocation marked = ResourceLocation.tryBuild("eventtrail", stored);
            if (marked != null) return marked;
        }
        throw new IllegalArgumentException("Stored dimension identity is invalid or noncanonical");
    }

    public static long retainedBytes(FlatEntry row) {
        if (row == null) return 0L;
        long retained = ROW_FIXED_RETAINED_BYTES;
        retained = add(retained, stringBytes(row.what().kindCode()));
        retained = add(retained, stringBytes(row.who().id()));
        retained = add(retained, stringBytes(row.who().name()));
        retained = add(retained, stringBytes(row.where().dimension()));
        retained = add(retained, stringBytes(row.what().about()));
        return add(retained, stringBytes(row.what().details()));
    }

    private static AuditAttribution decodeAttribution(
            ActionKind action,
            FlatEntry row,
            AuditPayloadCodec.AttributionTraits traits) {
        AuditAttribution.IdentityKind identityKind = traits.indexedIdentityKind();
        UUID playerId = null;
        if (identityKind == AuditAttribution.IdentityKind.NO_PLAYER_DID_IT) {
            if (!AuditAttribution.NO_PLAYER_ID.equals(row.who().id())) {
                throw new IllegalArgumentException(
                        "Stored indexed identity conflicts with payload actor kind");
            }
            if (action.namedRole() != AuditAttribution.IndexedRole.ACTOR) {
                throw new IllegalArgumentException("An environment identity cannot be an indexed victim");
            }
        } else {
            if (AuditAttribution.NO_PLAYER_ID.equals(row.who().id())) {
                throw new IllegalArgumentException(
                        "Stored indexed identity conflicts with payload actor kind");
            }
            try {
                playerId = UUID.fromString(row.who().id());
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Stored indexed player UUID is invalid", invalid);
            }
        }

        return new AuditAttribution(
                new AuditAttribution.IndexedParty(
                        action.namedRole(), identityKind, playerId, row.who().name()),
                traits.causeKind(),
                traits.causality(),
                traits.causeDetail());
    }

    private static void validateIndexedPartyBinding(
            AuditAttribution attribution,
            AuditPayloadCodec.IndexedPartyBinding binding) {
        if (binding == null) return;
        AuditAttribution.IndexedParty party = attribution.indexedParty();
        if (!binding.playerId().equals(party.playerId())
                || !AuditAttribution.sameIndexedName(party.canonicalName(), binding.canonicalName())) {
            throw new IllegalArgumentException(
                    "Stored indexed player conflicts with its typed evidence payload");
        }
    }

    private static long stringBytes(String value) {
        return value == null
                ? 0L
                : add(STRING_FIXED_RETAINED_BYTES, (long) value.length() * Character.BYTES);
    }

    private static long add(long left, long right) {
        return right > Long.MAX_VALUE - left ? Long.MAX_VALUE : left + right;
    }
}
