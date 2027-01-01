package io.github.betapetey.eventtrail.commands.presentation;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.audit.AuditAttribution;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.audit.AuditSubject;
import io.github.betapetey.eventtrail.commands.investigation.PageWindow;
import io.github.betapetey.eventtrail.events.block.BlockEntityEvidence;
import io.github.betapetey.eventtrail.events.block.ExplosionPartTag;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayload;
import io.github.betapetey.eventtrail.events.item.ItemAuditPayloadCodec;
import io.github.betapetey.eventtrail.events.platform.UnverifiedMoves;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPayloadCodec;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransferPayload;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransferPayloadCodec;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.ActorTexts;
import io.github.betapetey.eventtrail.util.AuditSnbtParser;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EntityEventPayloadCodec;
import io.github.betapetey.eventtrail.util.ItemAndBlockData;
import io.github.betapetey.eventtrail.util.EventTrailTextBounds;
import io.github.betapetey.eventtrail.util.ItemDetails;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Converts audit facts into product-facing views without creating chat components. */
public final class AuditEntryPresenter {
    /** The note a trash target's rows carry (GF-TRASHTARGET): the row names a trash, never a destroyed item. */
    public static final String TRASH_NOTE = " (trash)";
    public static final String INVENTORY_FULL_NOTE = " (inventory full)";
    /** The note of a use that took no item (creative, Infinity). */
    public static final String NONE_TAKEN_NOTE = " (none taken)";
    private static final String RENAMED_MARKER = " (renamed \"";
    private static final RowPart SPACE = new RowPart.Joiner(" ");
    /** How DisplayNameResolver marks an item it has no name for: "Unresolved item (gonemod:thing)". */
    private static final String UNRESOLVED_ITEM = "Unresolved item (";
    /** A name that is only a translation key without text ("item.somemod.thing"). */
    private static final Pattern RAW_NAME_KEY = Pattern.compile("(?:item|block)\\.[a-z0-9_.-]+\\.[a-z0-9_./-]+");
    /** The kill row's stored keys that say what was kept of its weapon, as EntityEventPayloadCodec writes them. */
    private static final String DAMAGE = "damage";
    private static final String WEAPON = "weapon";
    private static final String WEAPON_NAME = "weapon_name";
    private static final String WEAPON_DETAILS_UNAVAILABLE = "weapon_metadata_unavailable";

    private final EntryAge ages;
    private final AuditActionPresentationCatalog actions;
    private final Function<CompoundTag, ItemAndBlockData.StackDecodeResult> stackDecoder;
    private final GraveWording graves;

    public AuditEntryPresenter(
            EntryAge ages,
            AuditActionPresentationCatalog actions) {
        this(ages, actions, ItemAndBlockData::readStack);
    }

    AuditEntryPresenter(
            EntryAge ages,
            AuditActionPresentationCatalog actions,
            Function<CompoundTag, ItemAndBlockData.StackDecodeResult> stackDecoder) {
        this(ages, actions, stackDecoder, GraveWording.production());
    }

    /** Test seam: as the three-argument form, with the grave wording's mod-name lookup given. */
    AuditEntryPresenter(
            EntryAge ages,
            AuditActionPresentationCatalog actions,
            Function<CompoundTag, ItemAndBlockData.StackDecodeResult> stackDecoder,
            GraveWording graves) {
        this.ages = Objects.requireNonNull(ages, "ages");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.stackDecoder = Objects.requireNonNull(stackDecoder, "stackDecoder");
        this.graves = Objects.requireNonNull(graves, "graves");
    }

    public LookupResultsView lookup(
            LookupSummaryView summary,
            PageWindow<TrailEntry> page,
            boolean showDimensions,
            NavigationTargetFactory navigationTargets) {
        return lookup(summary, page, showDimensions, navigationTargets, ExplosionVerdicts.none());
    }

    /** As {@link #lookup(LookupSummaryView, PageWindow, boolean, NavigationTargetFactory)}, with the page's verdicts. */
    public LookupResultsView lookup(
            LookupSummaryView summary,
            PageWindow<TrailEntry> page,
            boolean showDimensions,
            NavigationTargetFactory navigationTargets,
            ExplosionVerdicts verdicts) {
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(page, "page");
        Objects.requireNonNull(navigationTargets, "navigationTargets");
        Objects.requireNonNull(verdicts, "verdicts");
        List<AuditRowView> rows = new ArrayList<>(page.items().size());
        for (int index = 0; index < page.items().size(); index++) {
            TrailEntry record = page.items().get(index);
            if (SelfTurnedRows.hides(record)) continue;
            Optional<String> target = navigationTargets.commandFor(record);
            rows.add(row(page.ordinal(index), record, showDimensions, target, verdicts));
        }
        return new LookupResultsView(summary, rows, navigation(page), page.items().size() - rows.size());
    }

    public InspectResultsView inspect(
            ResourceLocation dimensionId,
            BlockPos position,
            List<TrailEntry> snapshot,
            int requestedPage,
            int perPage) {
        return inspect(dimensionId, position, snapshot, requestedPage, perPage, ExplosionVerdicts.none());
    }

    /** As {@link #inspect(ResourceLocation, BlockPos, List, int, int)}, with the snapshot's verdicts. */
    public InspectResultsView inspect(
            ResourceLocation dimensionId,
            BlockPos position,
            List<TrailEntry> snapshot,
            int requestedPage,
            int perPage,
            ExplosionVerdicts verdicts) {
        return inspect(dimensionId, position, snapshot, requestedPage, perPage, verdicts, 0L);
    }

    /**
     * As above, with the inspect query's time in ms ("N results · Query: N ms"; a later page of the same snapshot shows
     * the first query's ms). The result count is the whole snapshot.
     */
    public InspectResultsView inspect(
            ResourceLocation dimensionId,
            BlockPos position,
            List<TrailEntry> snapshot,
            int requestedPage,
            int perPage,
            ExplosionVerdicts verdicts,
            long queryMillis) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(verdicts, "verdicts");
        PageWindow<TrailEntry> page = PageWindow.slice(snapshot, requestedPage, perPage);
        List<AuditRowView> rows = new ArrayList<>(page.items().size());
        for (int index = 0; index < page.items().size(); index++) {
            rows.add(row(page.ordinal(index), page.items().get(index), false, Optional.empty(), verdicts));
        }
        return new InspectResultsView(
                dimensionId, position, rows, navigation(page), snapshot.size(), Math.max(0L, queryMillis),
                Optional.empty());
    }

    public AuditRowView row(
            long ordinal,
            TrailEntry record,
            boolean showDimension,
            Optional<String> navigationCommand) {
        return row(ordinal, record, showDimension, navigationCommand, ExplosionVerdicts.none());
    }

    /**
     * One row. Explosion split (design-02 3.1-3.2): a block row of an explosion stored in parts gets
     * " [explosion 3f9a1c part 2/5]" and its explosion's verdict; a part row gets the verdict after its stored text.
     */
    public AuditRowView row(
            long ordinal,
            TrailEntry record,
            boolean showDimension,
            Optional<String> navigationCommand,
            ExplosionVerdicts verdicts) {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(verdicts, "verdicts");
        String indexedParty = record.who().indexedParty().canonicalName();
        if (record.who().indexedParty().kind()
                == AuditAttribution.IdentityKind.SYNTHETIC_PLAYER) {
            indexedParty += ActorTexts.MACHINE_MARK;
        }
        // From the stored identity kind, never from the name text: only an environment actor is not a player.
        boolean partyIsPlayer = record.who().indexedParty().kind()
                != AuditAttribution.IdentityKind.NO_PLAYER_DID_IT;
        String suffix = explosionSuffix(record, verdicts);
        return new AuditRowView(
                ordinal,
                ages.of(record.happenedAt()),
                indexedParty,
                new AuditRowView.RowLocation(
                        record.where().dimensionId(),
                        record.where().position(),
                        showDimension,
                        navigationCommand),
                Optional.of(record.happenedAt()),
                actions.verb(record),
                parts(record, suffix),
                partyIsPlayer);
    }

    /** Explosion split: the tag label and verdict of a row of an explosion stored in parts; "" for any other row. */
    static String explosionSuffix(TrailEntry record, ExplosionVerdicts verdicts) {
        Optional<ExplosionPartTag> tag = ExplosionVerdicts.tagOf(record);
        if (tag.isEmpty()) return "";
        String verdict = verdicts.verdictFor(tag.get()).suffix();
        if (tag.get().form() == ExplosionPartTag.Form.PART) return verdict;
        return " [explosion " + tag.get().displayId() + " part " + tag.get().index() + "/" + tag.get().parts() + "]"
                + verdict;
    }

    // ------------------------------------------------------------------------------------------ structured parts

    private List<RowPart> parts(TrailEntry record, String explosionSuffix) {
        List<RowPart> parts = new ArrayList<>();
        if (record.details() instanceof AuditEvidence.ContainerTransfer transfer) {
            transferParts(record, transfer, parts);
        } else if (record.details() instanceof AuditEvidence.ContainerAccess access) {
            accessParts(record, access, parts);
        } else if (record.details() instanceof AuditEvidence.Entity entity) {
            entityParts(record, entity, parts);
        } else if (record.details() instanceof AuditEvidence.Item) {
            itemParts(record, parts);
        } else {
            subjectParts(record, parts);
        }
        if (!explosionSuffix.isEmpty()) parts.add(new RowPart.Note(explosionSuffix));
        return parts;
    }

    /** Blocks, operations and rows whose evidence is unavailable: the subject as stored. */
    private static void subjectParts(TrailEntry record, List<RowPart> parts) {
        AuditSubject subject = record.about();
        parts.add(SPACE);
        switch (subject.kind()) {
            case BLOCK -> parts.add(blockThing(record));
            case OPERATION -> parts.add(new RowPart.Note(subject.presentationIdentity()));
            case CONTAINER -> parts.add(thing(subject.presentationIdentity(), subject.technicalIdentity(),
                    RowPart.Role.CONTAINER));
            default -> parts.add(thing(subject.presentationIdentity(), subject.technicalIdentity(),
                    RowPart.Role.OBJECT));
        }
    }

    /**
     * A block's real name and any custom name (plan G1, display-time fix for old rows too): when the stored block-entity
     * evidence names the block differently from its registry name, that name is the custom name and the registry name
     * the real one; otherwise the stored name, split when it holds both ({@code Chest (renamed "X")}). The evidence
     * comes first and its name is never split, because a player can type that very form as a chest's name in an anvil.
     */
    static RowPart.Thing blockThing(TrailEntry record) {
        String technical = record.about().technicalIdentity();
        String shown = record.about().presentationIdentity();
        String id = blockId(technical);
        Split split = splitRenamed(shown);
        if (record.details() instanceof AuditEvidence.Block block) {
            try {
                String withEvidence = DisplayNameResolver.blockStateDisplayName(technical, block.encodedPayload());
                String registryName = DisplayNameResolver.capturedBlockStateDisplayName(
                        technical, BlockEntityEvidence.absent());
                if (withEvidence != null && registryName != null && !withEvidence.equals(registryName)
                        && !withEvidence.equals(split.custom())) {
                    return new RowPart.Thing(registryName, withEvidence, id, RowPart.Role.OBJECT);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // The stored name below is still shown; a lost custom name is never invented.
            }
        }
        return new RowPart.Thing(split.real(), split.custom(), id, RowPart.Role.OBJECT);
    }

    /** "ns:path" from a serialized block state "ns:path[props]"; null when it is not a registry ID. */
    static String blockId(String serializedState) {
        if (serializedState == null) return null;
        int properties = serializedState.indexOf('[');
        String id = properties < 0 ? serializedState : serializedState.substring(0, properties);
        return RowPart.Thing.validId(id) ? id : null;
    }

    /**
     * Drops, pick-ups and uses: how many, the item and its ID. The entry keeps the two apart, a 3 and the name
     * "Diamond (renamed "X")", and here they come together. The count always shows, a count of one included
     * ("dropped 1× Torch", "dropped 7× Torch"), as it does on every other row with an item count (a standing Owner
     * rule). Only a use can have taken none; it shows no count and says so after the item ("used Arrow (none taken)").
     * An item whose extra details weren't stored says so on its name's hover.
     */
    private static void itemParts(TrailEntry record, List<RowPart> parts) {
        Optional<ItemAuditPayload> stored = itemPayload(record);
        parts.add(SPACE);
        stored.map(ItemAuditPayload::quantity).filter(count -> count >= 1)
                .ifPresent(count -> parts.add(new RowPart.Count(count)));
        RowPart.Thing item = thing(record.about().presentationIdentity(), record.about().technicalIdentity(),
                RowPart.Role.OBJECT);
        boolean notSaved = stored
                .filter(payload -> payload.metadataState() == ItemAuditPayload.MetadataState.UNAVAILABLE)
                .isPresent();
        parts.add(notSaved && nameKnown(item.realName())
                ? item.withDetailsHover(AuditResultsComponentRenderer.DETAILS_NOT_SAVED_HOVER) : item);
        if (usedWithoutLoss(record)) parts.add(new RowPart.Note(NONE_TAKEN_NOTE));
    }

    /** A use whose measured count is zero (creative, Infinity): the item was used and the player lost none of it. */
    private static boolean usedWithoutLoss(TrailEntry record) {
        return record.kind() == ActionKind.USED_AMMO
                && itemPayload(record).filter(payload -> payload.quantity() == 0).isPresent();
    }

    private static Optional<ItemAuditPayload> itemPayload(TrailEntry record) {
        if (!(record.details() instanceof AuditEvidence.Item item)) return Optional.empty();
        return Optional.ofNullable(ItemAuditPayloadCodec.decode(item.encodedPayload()).payload());
    }

    private void accessParts(TrailEntry record, AuditEvidence.ContainerAccess access, List<RowPart> parts) {
        String containerId = record.about().technicalIdentity();
        parts.add(SPACE);
        ContainerAccessPayloadCodec.AuditProjectionResult decoded =
                ContainerAccessPayloadCodec.decodeAuditProjection(access.encodedPayload());
        if (decoded.successful()) {
            parts.add(thing(decoded.projection().subjectPresentationIdentity(), containerId, RowPart.Role.CONTAINER));
        } else {
            parts.add(thing(record.about().presentationIdentity(), containerId, RowPart.Role.CONTAINER));
            parts.add(new RowPart.Note(" (stored access metadata unavailable)"));
        }
        if (actions.trashRow(record)) parts.add(new RowPart.Note(TRASH_NOTE));
        else if (actions.itemsNotTracked(record)) {
            parts.add(new RowPart.Note(AuditActionPresentationCatalog.ITEMS_NOT_TRACKED_SUFFIX));
        }
    }

    private void transferParts(TrailEntry record, AuditEvidence.ContainerTransfer transfer, List<RowPart> parts) {
        String itemId = transfer.itemId().toString();
        boolean trash = actions.trashRow(record);
        parts.add(SPACE);
        parts.add(new RowPart.Count(transfer.quantity()));
        ContainerTransferPayloadCodec.DecodeResult decoded =
                ContainerTransferPayloadCodec.decode(transfer.encodedPayload());
        Optional<String> graveText = Optional.empty();
        boolean unverifiedStore = false;
        if (decoded.successful() && transferMatches(decoded.payload(), transfer)) {
            unverifiedStore = UnverifiedMoves.PROVIDER_ID.equals(decoded.payload().providerId());
            String capturedName = capturedItemName(decoded.payload());
            if (capturedName != null) {
                parts.add(thing(capturedName, itemId, RowPart.Role.OBJECT));
            } else {
                unreadItemParts(decoded.payload(), itemId, parts);
            }
            // Graves design r6, 1.9: a grave row says whose grave it was instead of the container.
            graveText = graves.transfer(decoded.payload().providerId(), decoded.payload().shownCause(),
                    record.who().indexedParty().playerId());
        } else {
            parts.add(new RowPart.Thing(EventTrailTextBounds.literalDisplayText(itemId), null, itemId,
                    RowPart.Role.OBJECT));
            parts.add(new RowPart.Note(" (stored transfer metadata unavailable)"));
        }
        if (graveText.isPresent()) {
            // "took 3× Diamond from Bob's grave (GraveStone)"; the wordings that do not start with "from" ("Bob's
            // items, from a grave") follow a comma.
            String text = graveText.get();
            parts.add(new RowPart.Joiner(text.startsWith("from ") ? " " : ", "));
            parts.add(new RowPart.Note(text));
            return;
        }
        boolean deposit = transfer.direction() == AuditEvidence.TransferDirection.DEPOSIT;
        boolean loss = actions.lossRow(record);
        String joiner = deposit ? (trash ? " into " : " to ") : " from ";
        parts.add(new RowPart.Joiner(loss ? " at " : joiner));
        // Plan G8: the transfer's backing reference gets a hover only when it is a registry ID (never a wrong ID).
        parts.add(thing(EventTrailTextBounds.containerTargetDisplayName(record.about().presentationIdentity()),
                record.about().technicalIdentity(), RowPart.Role.CONTAINER));
        if (unverifiedStore) parts.add(new RowPart.Note(AuditActionPresentationCatalog.STORE_NOT_VERIFIED_SUFFIX));
        if (loss && actions.inventoryFullLoss(record)) parts.add(new RowPart.Note(INVENTORY_FULL_NOTE));
        if (trash) parts.add(new RowPart.Note(TRASH_NOTE));
    }

    /**
     * A moved item whose stored details give no name: the row has none, or they can't be rebuilt here (its mod is gone
     * or changed). It is named by the name stored beside the details (every version 3 row), else by the game's name for
     * its ID. A known name stands alone on the line (Owner 12-24); its hover says that the details weren't saved, and
     * only when they weren't. An old row stored details without a name, and only they could tell whether the item was
     * renamed: its hover says that they can't be read. The note stays where the name isn't known.
     */
    private static void unreadItemParts(ContainerTransferPayload payload, String itemId, List<RowPart> parts) {
        ItemDetails details = payload.details();
        boolean nameStored = details != null && details.identity().realName() != null;
        RowPart.Thing item = nameStored
                ? storedItem(details.identity(), itemId)
                : new RowPart.Thing(DisplayNameResolver.itemDisplayName(itemId), null, itemId, RowPart.Role.OBJECT);
        boolean detailsStored = details != null
                ? details.state() == ItemDetails.State.CAPTURED || details.state() == ItemDetails.State.UNREADABLE
                : payload.metadataState() == ContainerTransferPayload.MetadataState.CAPTURED;
        if (!nameKnown(item.realName())) {
            parts.add(item);
            parts.add(new RowPart.Note(metadataFidelitySuffix(payload)));
        } else {
            parts.add(detailsStored && nameStored ? item : item.withDetailsHover(detailsStored
                    ? AuditResultsComponentRenderer.DETAILS_UNREADABLE_HOVER
                    : AuditResultsComponentRenderer.DETAILS_NOT_SAVED_HOVER));
        }
    }

    /** The stored name and rename; a rename that couldn't be read is said as DisplayNameResolver says it. */
    private static RowPart.Thing storedItem(ItemDetails.Identity identity, String itemId) {
        DisplayNameResolver.RenameState rename = identity.rename();
        String custom = rename.kind() == DisplayNameResolver.RenameState.Kind.TEXT ? rename.text() : null;
        String unread = switch (rename.kind()) {
            case NONE -> "";
            case TEXT -> custom.isEmpty() ? " (renamed \"\")" : "";
            case UNREADABLE -> " (renamed, name unreadable)";
            case CHECK_FAILED -> " (rename check failed)";
        };
        return new RowPart.Thing(identity.realName() + unread, custom, itemId, RowPart.Role.OBJECT);
    }

    /** Whether an item's real name says what it is: not the marked "Unresolved item (id)", and not a bare key. */
    private static boolean nameKnown(String realName) {
        return !realName.startsWith(UNRESOLVED_ITEM) && !RAW_NAME_KEY.matcher(realName).matches();
    }

    private static void entityParts(TrailEntry record, AuditEvidence.Entity evidence, List<RowPart> parts) {
        EntityEventPayloadCodec.PresentationProjectionResult decoded =
                EntityEventPayloadCodec.decodePresentationProjection(
                        record.about().technicalIdentity(), evidence.encodedPayload());
        boolean kill = record.kind() == ActionKind.KILLED;
        if (!decoded.successful()) {
            if (kill) {
                parts.add(SPACE);
                parts.add(thing(record.about().presentationIdentity(), record.about().technicalIdentity(),
                        RowPart.Role.ENTITY));
            }
            parts.add(new RowPart.Note(" (stored entity metadata unavailable)"));
            return;
        }
        EntityEventPayloadCodec.PresentationProjection projection = decoded.projection();
        if (projection.rowKind() == EntityEventPayloadCodec.RowKind.KILL) {
            parts.add(SPACE);
            switch (projection.subjectKind()) {
                case REDACTED_SYNTHETIC_PLAYER -> parts.add(new RowPart.Name("automated player"));
                case SYNTHETIC_PLAYER -> {
                    parts.add(new RowPart.Name(projection.subjectPresentationIdentity()));
                    parts.add(new RowPart.Note(ActorTexts.MACHINE_MARK));
                }
                case PLAYER -> parts.add(new RowPart.Name(projection.subjectPresentationIdentity()));
                default -> parts.add(thing(projection.subjectPresentationIdentity(),
                        record.about().technicalIdentity(), RowPart.Role.ENTITY));
            }
            mechanismParts(projection, parts);
        } else if (projection.provenance()
                == EntityEventPayloadCodec.PresentationProvenance.EXCLUDED_SYNTHETIC_PLAYER) {
            parts.add(new RowPart.Joiner(", killed by "));
            parts.add(new RowPart.Name("automated player"));
        } else if (projection.provenance()
                == EntityEventPayloadCodec.PresentationProvenance.RETALIATION) {
            // Kill credit A (design-05c 4.2): the hit-back is the killer; no wearer and no weapon are shown.
            parts.add(new RowPart.Joiner(", killed by "));
            parts.add(new RowPart.Note(retaliationLabel(projection)));
            return;
        } else if (projection.accountableActorPresentation() == null
                && projection.killingPresentation() != null
                && projection.viaPresentation() != null
                && (projection.provenance() == EntityEventPayloadCodec.PresentationProvenance.PET_OR_MINION
                || projection.ownerPresentation() != null)) {
            // 4.2's via form: the killing entity with its recorded owner, then the other entity.
            parts.add(new RowPart.Joiner(", killed by "));
            parts.add(thing(projection.killingPresentation(), null, RowPart.Role.ENTITY));
            ownerParts(projection, parts);
            parts.add(new RowPart.Joiner(" via "));
            parts.add(thing(projection.viaPresentation(), null, RowPart.Role.ENTITY));
            mechanismParts(projection, parts);
        } else if (projection.accountableActorPresentation() != null) {
            parts.add(new RowPart.Joiner(projection.provenance()
                    == EntityEventPayloadCodec.PresentationProvenance.ENGINE_KILL_CREDIT
                    ? ", death credited to " : ", killed by "));
            parts.add(new RowPart.Name(projection.accountableActorPresentation()));
            if (projection.accountableActorSynthetic()) parts.add(new RowPart.Note(ActorTexts.MACHINE_MARK));
            mechanismParts(projection, parts);
        } else if (projection.immediateCausePresentation() != null) {
            parts.add(new RowPart.Joiner(", killed by "));
            parts.add(thing(projection.immediateCausePresentation(), null, RowPart.Role.ENTITY));
            ownerParts(projection, parts);
            mechanismParts(projection, parts);
        } else {
            parts.add(new RowPart.Joiner(", damage: "));
            parts.add(new RowPart.Note(projection.damageType()));
            if (projection.sourceIdentityUnavailable()) {
                parts.add(new RowPart.Note(" (source identity unavailable)"));
            }
            // Owner Q265 (a): a plain note on the no-credit death row only, never a kill; no hover (Q266 B).
            if (projection.lastHitByPresentation() != null) {
                parts.add(new RowPart.Joiner(", last hit by "));
                parts.add(new RowPart.Name(projection.lastHitByPresentation()));
            }
        }
        weaponParts(projection.weapon(), evidence, parts);
    }

    private static void ownerParts(EntityEventPayloadCodec.PresentationProjection projection, List<RowPart> parts) {
        if (projection.ownerPresentation() == null) return;
        parts.add(new RowPart.Note(" (owned by " + projection.ownerPresentation()
                + (projection.ownerSynthetic() ? ActorTexts.MACHINE_MARK : "") + ")"));
    }

    private static void mechanismParts(EntityEventPayloadCodec.PresentationProjection projection, List<RowPart> parts) {
        switch (projection.provenance()) {
            case PLAYER_PROJECTILE -> {
                parts.add(new RowPart.Joiner(" via "));
                parts.add(new RowPart.Note(projection.mechanism() == null ? "projectile" : projection.mechanism()));
            }
            case TNT_IGNITER -> {
                parts.add(new RowPart.Joiner(" via "));
                parts.add(new RowPart.Note(explosiveCause(projection)));
            }
            default -> { }
        }
    }

    /**
     * " with Diamond Sword" (the mock's form), or " holding Diamond Sword" for a held-item weapon (Owner K2);
     * the weapon's plain name with no count (the Owner's name rule, 11-22), its ID on hover. As with a
     * moved item, a known name carries no note (Owner 12-24): the hover says that the weapon's details weren't saved,
     * and only when they weren't, or that its saved details can't be read when they are stored without a name. A weapon
     * that wasn't recorded or has no known name keeps its note.
     */
    private static void weaponParts(EntityEventPayloadCodec.WeaponPresentation weapon, AuditEvidence.Entity evidence,
            List<RowPart> parts) {
        if (weapon == null) return;
        parts.add(new RowPart.Joiner(weapon.held() ? " holding " : " with "));
        RowPart.Thing named = thing(weapon.presentationIdentity(), weapon.technicalIdentity(), RowPart.Role.WEAPON);
        if (weapon.metadataStatus() != EntityEventPayloadCodec.WeaponMetadataStatus.CAPTURED
                && weapon.recorded() && nameKnown(named.realName())) {
            CompoundTag damage = EntityEventPayloadCodec.decode(evidence.encodedPayload()).tag().getCompound(DAMAGE);
            boolean detailsStored = damage.contains(WEAPON, Tag.TAG_COMPOUND)
                    && !damage.getBoolean(WEAPON_DETAILS_UNAVAILABLE)
                    && !damage.getCompound(WEAPON).getBoolean(EventTrailTextBounds.METADATA_UNAVAILABLE_KEY);
            boolean nameStored = damage.contains(WEAPON_NAME, Tag.TAG_STRING);
            parts.add(detailsStored && nameStored ? named : named.withDetailsHover(detailsStored
                    ? AuditResultsComponentRenderer.DETAILS_UNREADABLE_HOVER
                    : AuditResultsComponentRenderer.DETAILS_NOT_SAVED_HOVER));
            return;
        }
        parts.add(named);
        switch (weapon.metadataStatus()) {
            case CAPTURED -> { }
            case UNAVAILABLE -> parts.add(new RowPart.Note(" (metadata unavailable)"));
            case TOO_LARGE -> parts.add(new RowPart.Note(" (metadata omitted: too large)"));
        }
    }

    /** A thing from its stored name: {@code real (renamed "custom")} splits into the real and the custom name. */
    static RowPart.Thing thing(String shown, String id, RowPart.Role role) {
        Split split = splitRenamed(shown);
        return new RowPart.Thing(split.real(), split.custom(), id, role);
    }

    /** The two names of a stored {@code real (renamed "custom")} name (DisplayNameResolver's form), or none. */
    record Split(String real, String custom) {}

    static Split splitRenamed(String shown) {
        if (shown == null || !shown.endsWith("\")")) return new Split(shown, null);
        int from = 1;
        while (true) {
            int at = shown.indexOf(RENAMED_MARKER, from);
            if (at < 0) return new Split(shown, null);
            int start = at + RENAMED_MARKER.length();
            int end = shown.length() - 2;
            if (start <= end) {
                String custom = unescape(shown.substring(start, end));
                if (custom != null && !custom.isEmpty()) return new Split(shown.substring(0, at), custom);
            }
            from = at + 1;
        }
    }

    /** Undoes DisplayNameResolver.quoted(): \\ and \" only; null when the text is not one quoted value. */
    private static String unescape(String escaped) {
        StringBuilder out = new StringBuilder(escaped.length());
        for (int index = 0; index < escaped.length(); index++) {
            char ch = escaped.charAt(index);
            if (ch == '"') return null;
            if (ch == '\\') {
                if (index + 1 >= escaped.length()) return null;
                char next = escaped.charAt(++index);
                if (next != '\\' && next != '"') return null;
                out.append(next);
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static String metadataFidelitySuffix(ContainerTransferPayload payload) {
        String reason = payload.metadataUnavailableReason();
        if (payload.metadataState() == ContainerTransferPayload.MetadataState.UNAVAILABLE) {
            if (EventTrailTextBounds.METADATA_REASON_TOO_LARGE.equals(reason)) {
                return " (metadata omitted: too large)";
            }
            if (EventTrailTextBounds.METADATA_REASON_BUFFER_PRESSURE.equals(reason)) {
                return " (metadata unavailable: writer pressure)";
            }
            if (EventTrailTextBounds.METADATA_REASON_CODEC_FAILURE.equals(reason)) {
                return " (metadata unavailable: codec failure)";
            }
        }
        return " (metadata unavailable)";
    }

    private static boolean transferMatches(
            ContainerTransferPayload payload,
            AuditEvidence.ContainerTransfer transfer) {
        TransactionDirection direction = transfer.direction()
                == AuditEvidence.TransferDirection.DEPOSIT
                ? TransactionDirection.DEPOSIT
                : TransactionDirection.WITHDRAWAL;
        return payload.direction() == direction
                && payload.itemId().equals(transfer.itemId())
                && payload.quantity() == transfer.quantity();
    }

    /**
     * The name the stored details give, or null. A version 3 row's details are read as the stored tree: the text form
     * of some items' details (Draconic Evolution's tools: a list of mixed kinds prints an empty key) can't be read back.
     */
    private String capturedItemName(ContainerTransferPayload payload) {
        if (payload.metadataState() != ContainerTransferPayload.MetadataState.CAPTURED) {
            return null;
        }
        try {
            CompoundTag stored = payload.details() != null
                    ? payload.details().details()
                    : AuditSnbtParser.parsePayload(payload.metadataSnbt(), 0).tag();
            if (stored == null) return null;
            ItemAndBlockData.StackDecodeResult decoded = stackDecoder.apply(stored);
            if (decoded.metadataUnavailable() || decoded.stack().isEmpty()) return null;
            return DisplayNameResolver.stackDisplayName(decoded.stack());
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            return null;
        }
    }

    /**
     * 4.2's RETALIATION label: the enchantment text captured at death (signal 1), else its id, else "Thorns" for
     * Thorns-type damage (signal 2), else "hit-back" (signal 3).
     */
    private static String retaliationLabel(EntityEventPayloadCodec.PresentationProjection projection) {
        if (projection.retaliationName() != null) return projection.retaliationName();
        if (projection.retaliationEffect() != null) return projection.retaliationEffect();
        if ("minecraft:thorns".equals(projection.damageType())) return "Thorns";
        return "hit-back";
    }

    /**
     * What exploded in a TNT_IGNITER kill: "TNT", or "Guardian Crystal explosion" for the blast of an entity the player's
     * own hit removed. Only that blast stores a mechanism with no source entity; a TNT row stores the TNT itself.
     */
    private static String explosiveCause(EntityEventPayloadCodec.PresentationProjection projection) {
        if (projection.mechanism() == null || projection.immediateCausePresentation() != null
                || projection.sourceIdentityUnavailable()) return "TNT";
        return DisplayNameResolver.entityTypeDisplayName(projection.mechanism()) + " explosion";
    }

    @FunctionalInterface
    public interface NavigationTargetFactory {
        Optional<String> commandFor(TrailEntry record);
    }

    private static PagePosition navigation(PageWindow<?> page) {
        return PagePosition.of(page);
    }
}
