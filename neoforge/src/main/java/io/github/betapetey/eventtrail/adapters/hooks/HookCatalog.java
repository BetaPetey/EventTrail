package io.github.betapetey.eventtrail.adapters.hooks;

import io.github.betapetey.eventtrail.adapters.AdapterKey;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.github.betapetey.eventtrail.adapters.AdapterKey.AE2;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.AEROWORKS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.APOTHIC_ENCHANTING;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.ARS_CAST;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.ARS_ITEM;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.BERRY_POUCH;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.BOSSES_RISE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.BUILDING_GADGETS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.COBBLEMON;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_CONNECTED;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_SUBMARINE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.EASY_PIGLINS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.ELECTROENERGETICS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.ENDER_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.FOUNDATION_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.FUNCTIONAL_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.GNKINETICS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.GRAVESTONE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.INTEGRATED_TERMINALS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.IRONS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.MEKANISM_MELTDOWN;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.MINING_GADGETS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.OCCULTISM;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.PARTS_ADVANCED_AE_INPLACE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.PARTS_AE2_INPLACE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.PARTS_APPLIED_PNEUMATICS_INPLACE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.PARTS_INTEGRATED_DYNAMICS_PLACE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.POCKET_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.REFINED_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.RELIQUIFIED_TWILIGHT_FOREST;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.RFTOOLS_STORAGE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SABLE_FRAME;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SGJOURNEY;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SNOW_REAL_MAGIC;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SOME_ASSEMBLY_REQUIRED;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SOPHISTICATED_BACKPACKS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SOPHISTICATED_LINKED_GROUPS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SOPHISTICATED_STORAGE_CREATE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SUPPLEMENTARIES;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.STORAGE_IN_MOTION;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.MY_NETHERS_DELIGHT;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.NETHER_CHESTED;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_MECHANICAL_CONFECTION;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_MOB_SPAWNERS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_ORE_EXCAVATION;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.ECOLOGICS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.SNOWY_SPIRIT;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.VINERY;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.STORAGE_RACKS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.TRANSLOCATORS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.CREATE_TWEAKED_CONTROLLERS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.STORAGE_NETWORK;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.PLONK;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.TRANSFER_LABELS;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.MANTLE;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.FARM_AND_CHARM;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.DRACONIC_ENDER_COLLECTION;
import static io.github.betapetey.eventtrail.adapters.AdapterKey.TWILIGHT_FOREST;

/**
 * The hook-to-key table: which adapter keys own each optional-mod hook class (work map R4-wire). Rows are appended in
 * the order the hooks were added, from Sophisticated part 4's linked-group commit hook (the first hook added after
 * the count capture) on, each adapter's hooks together. The number of hooks is not written here: each adapter's hook
 * family declares its own hook classes, and the hook tests hold this table to their sum.
 *
 * <p>Each row names one hook class, relative to the mixin package as in the hook list, and its keys. The first key is
 * the one the hook's own handlers report under; any further key is another family that needs the hook. A hook is
 * checked only when the mod of at least one of its keys is installed, and a hook that does not pass the check stops
 * the hook-based recording of every one of its keys whose mod is installed (Owner risk 3, brief 4.6 Q9 (a)), unless
 * it is a denial-only hook ({@link Group#denialOnly()}). This
 * table wins over a key a family batch chose in its own code (lead decision L14 F4); the coverage test fails a hook
 * whose own code reads a key its row does not name (it does not check which key comes first, nor keys reached
 * through a helper class).</p>
 *
 * <p>Three shared rows (four classes):</p>
 * <ul>
 *   <li>{@code MovingStorageEntityMotionMixin}: Create and Storage in Motion (the handler picks the key per entity,
 *       lead decision L16 H3);</li>
 *   <li>the two Sophisticated Core payload hooks: reported under Sophisticated Backpacks, and they also serve the
 *       Storage in Motion and Sophisticated Storage Create Integration menus (lead decision L16 H2). No "absent mod
 *       means OFF" rule may apply to {@code SOPHISTICATED_BACKPACKS} unless these two hooks first get their own
 *       keying;</li>
 *   <li>{@code GadgetBlockEntityLifecycleMixin}: Mining Gadgets and Building Gadgets (reported under Mining Gadgets,
 *       the F2 lane's choice, which this table keeps).</li>
 * </ul>
 *
 * <p>Two exclusive groups ({@link Group}): Integrated Terminals legacy against current (the current variant wins
 * when both pass; the shared hooks belong to both variants), and the Ars Nouveau spell-casting hooks against
 * {@code ArsDamageDenialMixin} (any positive hook that does not pass skips the whole positive group, which stops
 * {@code ARS_CAST}, and applies the denial hook, brief 4.6 Q10 (a)). Every other hook is checked on its own. The
 * denial hook and the nine Ars damage watchers only deny vanilla last-hit credit (design r3 section 6, D2): they are
 * not evidence a family's recording needs, so skipping one warns and names the lost protection but stops no family
 * (brief 4.6 Q9 default covers evidence and protective hooks only). They keep working while {@code ARS_CAST} is
 * stopped or OFF: they call only {@code HookGuard.wrapDenial} and {@code HookGuard.observeDenial}, whose bodies
 * ignore the family gate and OFF (h review-02 MAJOR-1 (a)). The hook scan test's {@code DENIAL_ONLY_HOOKS} equals
 * the {@link Group#denialOnly()} rows of this table (pinned by the table's test).</p>
 *
 * <p>Links only to the JDK and {@link AdapterKey}, so the hook loader can read it.</p>
 */
public final class HookCatalog {
    /** How a hook takes part in an exclusive choice. */
    public enum Group {
        /** Checked on its own. */
        NONE,
        /** Integrated Terminals: part of both the legacy and the current variant. */
        INTEGRATED_BOTH,
        /** Integrated Terminals: only in the legacy variant. */
        INTEGRATED_LEGACY,
        /** Integrated Terminals: only in the current variant. */
        INTEGRATED_CURRENT,
        /** Ars Nouveau spell casting: the positive group, applied only as a whole. */
        ARS_POSITIVE,
        /** Ars Nouveau: the damage denial hook, applied only when the positive group is not. */
        ARS_DENIAL,
        /**
         * Ars Nouveau: a damage watcher (record-less path D2), checked on its own. It denies vanilla last-hit credit
         * and records nothing, so a skip warns and names the lost protection but stops no family.
         */
        ARS_WATCHER;

        /** Whether the hook only denies credit (D2): skipping it stops no family's recording. */
        public boolean denialOnly() {
            return this == ARS_DENIAL || this == ARS_WATCHER;
        }
    }

    /**
     * One hook class and its keys.
     *
     * @param hookClass the hook class relative to the mixin package, as written in the hook list
     * @param keys      the owning keys; the first is the key the hook's handlers report under
     * @param group     its exclusive group, or {@link Group#NONE}
     * @param note      why a shared row has more than one key; empty otherwise
     */
    public record Entry(String hookClass, List<AdapterKey> keys, Group group, String note) {
        public Entry {
            Objects.requireNonNull(hookClass, "hookClass");
            Objects.requireNonNull(group, "group");
            keys = List.copyOf(keys);
            if (keys.isEmpty()) throw new IllegalArgumentException("A hook needs at least one key: " + hookClass);
            note = note == null ? "" : note;
        }

        /** The key the hook's own handlers report under. */
        public AdapterKey primaryKey() {
            return keys.get(0);
        }
    }

    private static final String MOTION_NOTE = "Create contraption entities report under CREATE, other moving storage"
            + " entities under STORAGE_IN_MOTION (L16 H3)";
    private static final String PAYLOAD_NOTE = "Sophisticated Core payloads: reported under SOPHISTICATED_BACKPACKS;"
            + " also serves the Storage in Motion and Sophisticated Storage Create Integration menus (L16 H2)";
    private static final String GADGET_NOTE = "BlockEntity.setRemoved for both gadget mods' placeholders; reported"
            + " under MINING_GADGETS (F2 lane choice, kept)";

    private static final List<Entry> ENTRIES;
    private static final Map<String, Entry> BY_CLASS;

    static {
        List<Entry> rows = new ArrayList<>();
        // F1: Create mounted storage, Storage in Motion, Sophisticated Backpacks payloads.
        one(rows, CREATE,
                "create.CreateInteractionPacketMixin",
                "create.CreateMountedItemInteractionMixin",
                "create.CreateStorageWrapperMixin",
                "create.CreateEntityBindingMixin",
                "create.CreateControlledMotionMixin",
                "create.CreateOrientedMotionMixin",
                "create.CreateCarriageMotionMixin",
                "create.CreateStorageCallSiteMixin",
                "create.CreateOrderPackagerMixin",
                "create.CreateOrderRequestMixin",
                "create.CreateItemHatchMixin",
                "create.CreateBracketPutMixin",
                "create.CreateBracketWrenchMixin",
                "create.CreateCopycatMixin",
                "create.CreateToolboxEquipMixin",
                "create.CreateToolboxDisposeMixin",
                "create.CreateToolboxDeliveryMixin",
                "create.CreateShopCheckoutMixin",
                "create.CreateTableClothUseMixin",
                "create.CreateDepotDirectStoreMixin",
                "create.CreateBeltDirectStoreMixin",
                "create.CreateBasinDirectStoreMixin");
        one(rows, AdapterKey.CREATE_ADDITION, "createaddition.CreateAdditionRollingMillReturnMixin");
        one(rows, SOPHISTICATED_STORAGE_CREATE,
                "create.SophisticatedMountedMenuCarrierMixin",
                "create.SophisticatedMountedOpenPacketMixin");
        rows.add(new Entry("MovingStorageEntityMotionMixin", List.of(CREATE, STORAGE_IN_MOTION), Group.NONE,
                MOTION_NOTE));
        one(rows, STORAGE_IN_MOTION, "storagemotion.StorageInMotionMotionMixin");
        for (String payload : List.of("SophisticatedBackpackBulkPayloadMixin",
                "SophisticatedBackpackFullSlotPayloadMixin")) {
            rows.add(new Entry(payload,
                    List.of(SOPHISTICATED_BACKPACKS, STORAGE_IN_MOTION, SOPHISTICATED_STORAGE_CREATE, AdapterKey.SOPHISTICATED_STORAGE), Group.NONE,
                    PAYLOAD_NOTE));
        }
        one(rows, AdapterKey.SOPHISTICATED_BACKPACKS,
                "SophisticatedBackpackInteractionMixin",
                "SophisticatedBackpackDepositMixin",
                "SophisticatedBackpackRestockMixin");
        // F2: Ars Nouveau spell casting (positive group, denial hook, nine damage watchers checked one by one).
        grouped(rows, ARS_CAST, Group.ARS_POSITIVE,
                "ArsNetworkMixin",
                "ArsCastPacketMixin",
                "ArsAbstractCasterMixin",
                "ArsSpellResolverMixin",
                "ArsSpellContextMixin",
                "ArsTouchMixin",
                "ArsProjectileMethodMixin",
                "ArsProjectileSpellMixin",
                "ArsHarmMixin",
                "ArsDamageEffectMixin");
        grouped(rows, ARS_CAST, Group.ARS_DENIAL, "ArsDamageDenialMixin");
        grouped(rows, ARS_CAST, Group.ARS_WATCHER,
                "ArsExplosionMixin",
                "ArsWindburstMixin",
                "ArsExplosionConstructionMixin",
                "ArsIgniteMixin",
                "ArsPotionEffectMixin",
                "ArsShockedEffectMixin",
                "ArsLightningEntityMixin",
                "ArsChimeraProjectileMixin",
                "ArsEvokerFangsMixin");
        // F2: Ars Nouveau item actions.
        one(rows, ARS_ITEM,
                "arsitem.ArsItemNetworkMixin",
                "arsitem.ArsItemCastPacketMixin",
                "arsitem.ArsItemAbstractCasterMixin",
                "arsitem.ArsItemResolverMixin",
                "arsitem.ArsItemSelfMixin",
                "arsitem.ArsItemTouchMixin",
                "arsitem.ArsItemPickupMixin",
                "arsitem.ArsItemTossMixin",
                "arsitem.ArsItemExtractedStackMixin");
        // F2: Iron's Spells 'n Spellbooks.
        one(rows, IRONS,
                "IronsCastPacketMixin",
                "IronsQuickCastPacketMixin",
                "IronsAbstractSpellMixin",
                "IronsMagicDataMixin",
                "IronsMagicManagerMixin",
                "IronsFireboltSpellMixin",
                "IronsShockwaveSpellMixin",
                "IronsMagicProjectileMixin",
                "IronsFireboltProjectileMixin",
                "IronsProjectileLifecycleMixin",
                "IronsEntityLifecycleMixin");
        // F2: Building Gadgets 2 and Mining Gadgets.
        one(rows, BUILDING_GADGETS,
                "BuildingGadgetsQueueAuditMixin",
                "BuildingGadgetsRenderAuditMixin",
                "BuildingGadgetsUndoAuditMixin");
        rows.add(new Entry("GadgetBlockEntityLifecycleMixin", List.of(MINING_GADGETS, BUILDING_GADGETS), Group.NONE,
                GADGET_NOTE));
        one(rows, MINING_GADGETS,
                "MiningGadgetItemMixin",
                "MiningGadgetRenderBlockMixin",
                "MiningGadgetUseLifecycleMixin");
        // F2: Functional Storage and Sable (L14 F4).
        one(rows, FUNCTIONAL_STORAGE,
                "FunctionalStorageDrawerMixin",
                "FunctionalStoragePlayerPacketMixin");
        one(rows, SABLE_FRAME,
                "SableSubLevelAuditMixin",
                "SableSubLevelContainerAuditMixin",
                "SablePhysicsPoseAuditMixin",
                "SableRapierPhysicsAuditMixin",
                "SableStaticPhysicsAuditMixin",
                "SableAssemblyAuditMixin");
        // F3: Applied Energistics 2 and Refined Storage.
        one(rows, AE2,
                "Ae2MEStorageMenuMixin",
                "Ae2StorageHelperMixin",
                "Ae2TerminalSlotActionMixin",
                "Ae2CraftingTerminalClearMixin",
                "Ae2RecipeTransferMixin");
        one(rows, REFINED_STORAGE,
                "RefinedStorageCraftingGridTargetMixin",
                "RefinedStorageGridMenuMixin",
                "RefinedStorageGridOperationsMixin",
                "RefinedStorageGridTargetMixin",
                "RefinedStoragePatternGridTargetMixin",
                "RefinedStoragePortableGridBlockTargetMixin",
                "RefinedStoragePortableGridItemAccessMixin",
                "RefinedStorageWirelessGridAccessMixin");
        one(rows, AdapterKey.REFINED_STORAGE, "RefinedStorageMonitorExtractMixin");
        one(rows, AdapterKey.REFINED_STORAGE, "RefinedStorageMonitorInsertMixin");
        one(rows, AdapterKey.REFINED_STORAGE, "RefinedStorageStorageMonitorMixin");
        one(rows, AdapterKey.REFINED_STORAGE, "RefinedStorageCraftingCellsMixin");
        // F3: Integrated Terminals (legacy 1.8.0 against current 1.10.0; the rest belongs to both).
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_BOTH,
                "integrated.IntegratedNetworkMixin",
                "integrated.IntegratedTerminalMenuMixin",
                "integrated.IntegratedTabAccessor",
                "integrated.IntegratedComponentStorageAccessor");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_LEGACY, "integrated.IntegratedTerminalPacketMixin");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_CURRENT,
                "integrated.IntegratedTerminalCurrentPacketMixin",
                "integrated.IntegratedCountingStorageAccessor");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_BOTH, "integrated.IntegratedItemHandlerMixin");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_LEGACY, "integrated.IntegratedChannelMixin");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_CURRENT, "integrated.IntegratedCurrentChannelMixin");
        grouped(rows, INTEGRATED_TERMINALS, Group.INTEGRATED_BOTH, "integrated.IntegratedInvWrapperMixin");
        // F3: Occultism, RFTools Storage, Ender Storage, Pocket Storage.
        one(rows, OCCULTISM,
                "occultism.OccultismStorageMenuMixin",
                "occultism.OccultismStorageConcreteMenuMixin",
                "occultism.OccultismStorageBlockOpeningMixin",
                "occultism.OccultismStorageRemoteOpeningMixin",
                "occultism.OccultismStorageRemoteMenuMixin",
                "occultism.OccultismStorageRemotePacketMixin",
                "occultism.OccultismStoragePacketMixin",
                "occultism.OccultismStorageControllerMixin",
                "occultism.OccultismStorageMapMixin",
                "occultism.OccultismStorageWormholeMixin");
        one(rows, RFTOOLS_STORAGE,
                "rftools.RftoolsRequestPacketMixin",
                "rftools.RftoolsScannerMixin",
                "rftools.RftoolsScannerMenuMixin");
        one(rows, ENDER_STORAGE,
                "enderstorage.EnderChestOpenMixin",
                "enderstorage.EnderPouchOpenMixin",
                "enderstorage.EnderMenuCarrierMixin",
                "enderstorage.EnderFrequencyEpochMixin",
                "enderstorage.EnderStorageEpochMixin",
                "enderstorage.EnderItemCapabilityMixin");
        one(rows, POCKET_STORAGE,
                "pocketstorage.PocketStorageItemMixin",
                "pocketstorage.PocketStorageMenuMixin",
                "pocketstorage.PocketStoragePacketMixin",
                "pocketstorage.PocketStorageHandlerMixin");
        // Sophisticated part 4: the linked-group commit hook (guard design 01, G3), under its own key so a linked
        // failure never stops unlinked Sophisticated recording.
        one(rows, SOPHISTICATED_LINKED_GROUPS,
                "sophisticated.SophisticatedLinkedCommitMixin");
        // Parts readers design-03 section 5: the AE2 in-place hook family, one key per mod whose classes are hooked,
        // so an absent addon is left out quietly and a changed member stops only that mod's hooks.
        one(rows, PARTS_AE2_INPLACE,
                "ae2inplace.Ae2MemoryCardPasteMixin",
                "ae2inplace.Ae2PatternPasteMixin",
                "ae2inplace.Ae2CraftingUnitUpgradeMixin",
                "ae2inplace.Ae2PartPlacementMixin",
                "ae2inplace.Ae2FacadePlacementMixin",
                "ae2inplace.Ae2ChargerClickMixin",
                "ae2inplace.Ae2ConversionMonitorMixin",
                "ae2inplace.Ae2UpgradeCardClickMixin");
        one(rows, PARTS_ADVANCED_AE_INPLACE,
                "ae2inplace.AdvAePatternPasteMixin",
                "ae2inplace.AdvAeQuantumCrafterPasteMixin");
        one(rows, PARTS_APPLIED_PNEUMATICS_INPLACE,
                "ae2inplace.ApnPatternPasteMixin");
        // Graves design r6, 2.1 (M-GS): Gravestone Mod's grave block (the take, the spill and the removal).
        one(rows, GRAVESTONE,
                "gravestone.GraveStoneBlockMixin");
        // SA-integrated-parts (Owner Q24's placement rule): Integrated Dynamics' part placement, under its own key so a
        // changed member never stops the part reader.
        one(rows, PARTS_INTEGRATED_DYNAMICS_PLACE,
                "integrated.IntegratedPartPlacementMixin");
        one(rows, AdapterKey.INTEGRATED_DIRECT_MACHINES,
                "integrated.IntegratedDryingBasinClickMixin", "integrated.IntegratedSqueezerClickMixin");
        // My Nether's Delight: the packet bracket and Blazier food transfers.
        one(rows, MY_NETHERS_DELIGHT,
                "mynethersdelight.MyNethersDelightBlazierBlockMixin",
                "mynethersdelight.MyNethersDelightBlazierEntityMixin",
                "mynethersdelight.MyNethersDelightPlayerPacketMixin");
        // Nether Chested binds the returned menu to its block entity.
        one(rows, NETHER_CHESTED, "netherchested.NetherChestedMenuMixin");
        // Create:Mechanical Confection: the food tray's item moves and their player packet scope.
        one(rows, CREATE_MECHANICAL_CONFECTION,
                "createconfection.CreateConfectionFoodTrayMixin",
                "createconfection.CreateConfectionPlayerPacketMixin");
        // Create: Mob Spawners mechanical spawner (packet, interaction and ejection).
        one(rows, CREATE_MOB_SPAWNERS,
                "createmobspawners.CreateMobSpawnersPlayerPacketMixin",
                "createmobspawners.CreateMobSpawnersSpawnerBlockMixin",
                "createmobspawners.CreateMobSpawnersSpawnerEntityMixin");
        // Create Ore Excavation's drill bit moves and their player packet bracket.
        one(rows, CREATE_ORE_EXCAVATION, "createoreexcavation.CreateOreExcavationExcavatorMixin",
                "createoreexcavation.CreateOreExcavationPlayerPacketMixin");
        // Ecologics Pot deposits: the player's use-item packet and the Pot's block interaction.
        one(rows, ECOLOGICS, "ecologics.EcologicsPlayerPacketMixin", "ecologics.EcologicsPotBlockMixin");
        // Stargate Journey's cover placement and mining hooks.
        one(rows, SGJOURNEY, "sgjourney.SgJourneyCoverBlockMixin", "sgjourney.SgJourneyBreakEventMixin");
        // Snowy Spirit records a wreath deposit at the door.
        one(rows, SNOWY_SPIRIT, "snowyspirit.SnowySpiritWreathHandlerMixin");
        // Create: Electro Energetics: the player's use-item packet, the electrical panel (attach, sneak-wrench removal) and the fuse holder (insert, take-back).
        one(rows, ELECTROENERGETICS, "electroenergetics.ElectroenergeticsPlayerPacketMixin",
                "electroenergetics.ElectroenergeticsPanelBlockMixin", "electroenergetics.ElectroenergeticsFuseHolderBlockMixin");
        // Create Deep Seas (create_submarine): the Underwater Mine's blast, one neutral explosion session.
        one(rows, CREATE_SUBMARINE,
                "createsubmarine.CreateSubmarineMineMixin");
        // Berry Pouch: the apricorn basket harvest click, its pickup rows (row berrypouch#0; the break and place rows are GF-SCOPE's).
        one(rows, BERRY_POUCH,
                "berrypouch.BerryPouchHarvestMixin");
        // Let's Do Foundation storage and Vinery's wine bottle block: direct deposit and withdrawal (no menu opens).
        one(rows, FOUNDATION_STORAGE, "foundation.FoundationStorageBlockMixin");
        one(rows, VINERY, "foundation.VineryWineBottleBlockMixin");
        // Snow! Real Magic: the left-click on a snow layer that hides a plant (a direct break; no menu opens).
        one(rows, SNOW_REAL_MAGIC, "snowrealmagic.SnowRealMagicAttackMixin");
        one(rows, AdapterKey.MEKANISM_BIN, "mekanism.MekanismBinMixin");
        one(rows, AdapterKey.MEKANISM, "mekanism.MekanismBoundingDeferredRemovalMixin", "mekanism.MekanismBoundingUseMixin",
                "mekanism.MekanismMachineScreenMixin", "mekanism.MekanismQioPlaceMixin",
                "mekanism.MekanismQioScreenMixin", "mekanism.MekanismQioShiftTakeMixin",
                "mekanism.MekanismQioTakeMixin");
        // Mekanism (mekanism): the fission meltdown's own block-removal loop, one neutral explosion session.
        one(rows, MEKANISM_MELTDOWN,
                "mekanism.MekanismMeltdownMixin");
        // Translocators: the crafting grid's put and take (a direct operation; no menu opens).
        one(rows, TRANSLOCATORS, "translocators.TranslocatorsCraftingGridMixin");
        // Storage Racks (storageracks): controller Insert-screen click and inventory hooks.
        one(rows, STORAGE_RACKS,
                "storageracks.StorageRacksClickMixin",
                "storageracks.StorageRacksControllerInventoryMixin");
        // Apothic Enchanting (apothic_enchanting): Enchantment Library click, deposit and close hooks.
        one(rows, APOTHIC_ENCHANTING,
                "apothicenchanting.ApothicEnchantingClickMixin",
                "apothicenchanting.ApothicEnchantingLibraryTileMixin",
                "apothicenchanting.ApothicEnchantingMenuRemovedMixin");
        // Create: Tweaked Controllers (row create_tweaked_controllers#2): the dock, the swap and the take-out of the
        // controller on the lectern.
        one(rows, CREATE_TWEAKED_CONTROLLERS,
                "createtweakedcontrollers.TweakedControllersPacketMixin",
                "createtweakedcontrollers.TweakedLecternBlockEntityMixin",
                "createtweakedcontrollers.TweakedLecternBlockMixin",
                "createtweakedcontrollers.TweakedLinkedControllerItemMixin");
        // Simple Storage Network: the Network Drawer's left-click extraction (the listener and its hand-over call).
        one(rows, STORAGE_NETWORK, "storagenetwork.StorageNetworkDrawerMixin");
        // Create: Some Assembly Required: the player's use-item packet and the sandwich block entity's use methods.
        one(rows, SOME_ASSEMBLY_REQUIRED,
                "someassemblyrequired.SomeAssemblyRequiredPacketMixin",
                "someassemblyrequired.SomeAssemblyRequiredSandwichMixin");
        // Create: Connected: the Kinetic Bridge's far end, one tick after the player's own place (later-tick ticket; no menu opens).
        one(rows, CREATE_CONNECTED,
                "createconnected.CreateConnectedBridgeItemMixin",
                "createconnected.CreateConnectedBridgeBlockMixin");
        // Create: Gears n' Kinetics: the gear ring set one tick after the player's own place of a gear (later-tick ticket; no menu opens).
        one(rows, GNKINETICS,
                "gnkinetics.GnKineticsGearItemMixin",
                "gnkinetics.GnKineticsGearBlockMixin");
        // Easy Piglins: the barterer's piglin withdrawal on the player's own shift-click.
        one(rows, EASY_PIGLINS,
                "easypiglins.EasyPiglinsBartererMixin");
        // Create: Aeroworks: console module deposit and wrench withdrawal.
        one(rows, AEROWORKS,
                "aeroworks.AeroworksConsoleEntityMixin",
                "aeroworks.AeroworksConsoleBlockMixin");
        // Reliquified Twilight Forest: the bundle-like relic click proof (Relics' click event constructor and the mod's slot-click handler); no menu opens.
        one(rows, RELIQUIFIED_TWILIGHT_FOREST,
                "reliquifiedtwilightforest.ReliquifiedClickEventMixin",
                "reliquifiedtwilightforest.ReliquifiedSlotClickHandlerMixin");
        // Bosses'Rise (FU-288 F1): the two cancel-death steps that keep a boss's lethal hit for its finishing hit.
        one(rows, BOSSES_RISE, "bossesrise.BossesRiseStateBossDeathMixin", "bossesrise.BossesRiseBossDeathMixin");
        // RFTools Storage: the scanner crafting grid command and its ingredient source (withdrawals at the scanner).
        one(rows, RFTOOLS_STORAGE, "rftools.RftoolsCraftGridMixin", "rftools.RftoolsCraftSourceMixin");
        // Cobblemon lectern and fossil machine right-click transfers.
        one(rows, COBBLEMON, "cobblemon.CobblemonPlayerPacketMixin");
        // Supplementaries: dropped arrows absorbed into the Quiver and projectile contact recoveries.
        one(rows, SUPPLEMENTARIES,
                "supplementaries.SupplementariesQuiverPickupMixin",
                "supplementaries.SupplementariesBombPickupMixin",
                "supplementaries.SupplementariesSlingshotPickupMixin");
        one(rows, SUPPLEMENTARIES,
                "supplementaries.SupplementariesCannonClickMixin",
                "supplementaries.SupplementariesCannonIgnitionMixin",
                "supplementaries.SupplementariesCannonLaunchMixin",
                "supplementaries.SupplementariesCannonballExplosionMixin");
        one(rows, SUPPLEMENTARIES,
                "supplementaries.SupplementariesBrickImpactMixin",
                "supplementaries.SupplementariesRopeArrowContinuationMixin",
                "supplementaries.SupplementariesSlingshotImpactMixin");
        // Plonk: the placed items deposit on the player's own place-item key (row plonk#1).
        one(rows, PLONK, "plonk.PlonkPlaceItemMixin");
        // Transfer Labels: the label removal by the player's own left-click (row transfer_labels#2).
        one(rows, TRANSFER_LABELS, "transferlabels.TransferLabelsPlayerPacketMixin", "transferlabels.TransferLabelsStorageMixin", "transferlabels.TransferLabelsLabelBlockMixin");
        one(rows, AdapterKey.QUARK, "quark.QuarkSmartTransferMixin");
        // Mantle: the take-book payload of a lectern (a direct withdrawal and the player's overflow drop; no menu opens).
        one(rows, MANTLE, "mantle.MantleLecternBookMixin");
        one(rows, AdapterKey.QUARK, "quark.QuarkShulkerPackingMixin");
        one(rows, AdapterKey.QUARK, "quark.QuarkPickarangReturnMixin");
        one(rows, AdapterKey.QUARK, "quark.QuarkSimpleHarvestMixin");
        one(rows, AdapterKey.QUARK, "quark.QuarkSeedPouchPlantingMixin");
        // Twilight Forest: the Uncrafting Table result's shift-click spill.
        one(rows, TWILIGHT_FOREST, "twilightforest.TwilightUncraftingResultSpillMixin");
        one(rows, TWILIGHT_FOREST, "twilightforest.TwilightLifedrainFinishMixin");
        one(rows, AdapterKey.WAYSTONES, "waystones.WaystonesWarpPlateMixin");
        one(rows, AdapterKey.WAYSTONES_MODIFIERS, "waystones.WaystoneModifierPacketMixin");
        // Farmer's Delight: the Stove's native food placement (row farmersdelight#3).
        one(rows, AdapterKey.FARMERS_DELIGHT, "farmersdelight.FarmersDelightStoveEntityMixin");
        // Let's Do Farm & Charm: the plow and seeder carts a player pulls on foot (row farm_and_charm#6).
        one(rows, FARM_AND_CHARM, "farmandcharm.FarmAndCharmCartAccessor", "farmandcharm.FarmAndCharmPendingSowAccessor", "farmandcharm.FarmAndCharmPlowCartPullMixin", "farmandcharm.FarmAndCharmSeederCartPullMixin", "farmandcharm.FarmAndCharmPendingSowMixin");

        // Draconic Evolution's mined drops and the corresponding personal Ender Chest receipt.
        one(rows, DRACONIC_ENDER_COLLECTION,
                "draconicevolution.DraconicEnderCollectionMixin",
                "draconicevolution.DraconicEnderCollectionReceiptMixin");
        one(rows, AdapterKey.DRACONIC_RECEPTACLE, "draconicevolution.DraconicReceptacleMixin");
        // Draconic Evolution: the reactor meltdown's own block-removal process, neutral or the breaker's ticket.
        one(rows, AdapterKey.DRACONIC_REACTOR_MELTDOWN,
                "draconicevolution.DraconicMeltdownCoreMixin",
                "draconicevolution.DraconicMeltdownHelperMixin",
                "draconicevolution.DraconicMeltdownLavaMixin",
                "draconicevolution.DraconicMeltdownRemovalMixin");
        one(rows, AdapterKey.DRACONIC_REACTOR_FUEL, "draconicevolution.DraconicReactorFuelMixin");
        one(rows, AdapterKey.MCJTYLIB_MODULE_INSTALL, "mcjtylib.McjtylibModuleInstallMixin");
        one(rows, AdapterKey.MYSTICAL_AGRICULTURE_PEDESTALS, "mysticalagriculture.AwakeningPedestalEjectMixin",
                "mysticalagriculture.InfusionPedestalEjectMixin");
        // Actually Additions: the Traveler's Sack's ground pickup (row actuallyadditions#5).
        one(rows, AdapterKey.ACTUALLYADDITIONS, "actuallyadditions.ActuallyAdditionsSackPickupMixin");
        // Sophisticated Backpacks: the upgrade and backpack a ground pickup went through (row sophisticatedbackpacks#2).
        one(rows, AdapterKey.SOPHISTICATED_BACKPACK_PICKUPS,
                "sophisticated.SophisticatedPickupUpgradeMixin",
                "sophisticated.SophisticatedMagnetPullMixin");
        // Create: the blocks of a moving structure that come back or are taken up inside a player's action.
        one(rows, AdapterKey.CREATE_CONTRAPTION_PAUSE,
                "create.CreateContraptionPauseMixin",
                "create.CreatePulleyPauseMixin");
        // Create: a click on a block that no store rule can read.
        one(rows, AdapterKey.CREATE_CLICKS, "create.CreateClickedHolderMixin");
        Map<String, Entry> byClass = new LinkedHashMap<>();
        for (Entry row : rows) {
            if (byClass.put(row.hookClass(), row) != null) {
                throw new IllegalStateException("Hook class named twice in the hook-to-key table: " + row.hookClass());
            }
        }
        ENTRIES = List.copyOf(rows);
        BY_CLASS = Collections.unmodifiableMap(byClass);
    }

    private HookCatalog() {
    }

    private static void one(List<Entry> rows, AdapterKey key, String... hookClasses) {
        grouped(rows, key, Group.NONE, hookClasses);
    }

    private static void grouped(List<Entry> rows, AdapterKey key, Group group, String... hookClasses) {
        for (String hookClass : hookClasses) rows.add(new Entry(hookClass, List.of(key), group, ""));
    }

    /** Every row, in table order. */
    public static List<Entry> entries() {
        return ENTRIES;
    }

    /** The row of {@code hookClass} (relative to the mixin package), if the table names it. */
    public static Optional<Entry> find(String hookClass) {
        return hookClass == null ? Optional.empty() : Optional.ofNullable(BY_CLASS.get(hookClass));
    }
}
