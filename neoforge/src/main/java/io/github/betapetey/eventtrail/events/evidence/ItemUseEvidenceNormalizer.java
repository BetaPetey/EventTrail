package io.github.betapetey.eventtrail.events.evidence;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.audit.AuditSubject;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayload;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayloadCodec;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EventTrailNbtUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;

/** Maps one proven item use into an immutable committed item fact, a count of zero included. */
public final class ItemUseEvidenceNormalizer {
    private ItemUseEvidenceNormalizer() {
    }

    public static AuditRecord toAuditRecord(CommittedItemUseEvidence evidence, boolean captureFullMetadata) {
        Objects.requireNonNull(evidence, "evidence");
        ActorProvenance actor = evidence.actor();
        ItemStack details = evidence.kind().copyWithCount(ItemAuditPayload.metadataCount(evidence.taken()));
        ResourceLocation itemId = BuiltInRegistries.ITEM.getResourceKey(details.getItem())
                .map(key -> key.location())
                .orElseThrow(() -> new IllegalArgumentException("Used item is not registered"));
        String displayName = DisplayNameResolver.stackDisplayName(details);
        if (displayName == null || displayName.isBlank()) {
            displayName = DisplayNameResolver.unresolvedItemDisplay(itemId.toString());
        }
        String presentation = evidence.taken() + "x " + displayName;
        ItemAuditPayload payload = ItemAuditPayload.captured(
                ItemAuditPayload.Outcome.USE,
                itemId,
                evidence.taken(),
                presentation,
                actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER,
                EventTrailNbtUtil.stackToAuditString(details, captureFullMetadata));
        return AuditRecord.captureAt(
                evidence.timestamp(),
                AuditAction.ITEM_USE,
                ActorAttributionAdapter.indexedActor(actor),
                new AuditLocation(evidence.dimensionId(), evidence.position()),
                new AuditSubject(AuditSubject.Kind.ITEM, itemId.toString(), presentation),
                new AuditEvidence.Item(
                        ItemAuditPayloadCodec.CURRENT_VERSION,
                        AuditEvidence.ItemOutcome.USE,
                        ItemAuditPayloadCodec.encode(payload)));
    }
}
