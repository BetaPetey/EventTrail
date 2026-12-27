package io.github.betapetey.eventtrail.events.evidence;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.audit.AuditSubject;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayload;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayloadCodec;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.ItemAndBlockData;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;

/** Maps one proven item use into an immutable committed item fact, a count of zero included. */
public final class ItemUseEvidenceNormalizer {
    private ItemUseEvidenceNormalizer() {
    }

    public static TrailEntry toAuditRecord(CommittedItemUseEvidence evidence, boolean captureFullMetadata) {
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
        ItemAuditPayload payload = ItemAuditPayload.captured(
                ItemAuditPayload.Outcome.USE,
                itemId,
                evidence.taken(),
                displayName,
                actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER,
                ItemAndBlockData.stackToAuditString(details, captureFullMetadata));
        return TrailEntry.at(
                ActorAttributionAdapter.indexedActor(actor),
                ActionKind.USED_AMMO,
                new AuditSubject(AuditSubject.Kind.ITEM, itemId.toString(), displayName),
                new AuditEvidence.Item(
                        ItemAuditPayloadCodec.CURRENT_VERSION,
                        AuditEvidence.ItemOutcome.USE,
                        ItemAuditPayloadCodec.encode(payload)),
                new AuditLocation(evidence.dimensionId(), evidence.position()),
                evidence.timestamp());
    }
}
