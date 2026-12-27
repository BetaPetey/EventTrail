package io.github.betapetey.eventtrail.adapters;

import java.util.Objects;
import java.util.Optional;

/**
 * One independently switchable EventTrail optional-mod adapter.
 *
 * <p>The OFF state, the de-duplicated skip warnings and the hook family gate
 * are kept per key, never per adapter id string, because an adapter id names a
 * behaviour path and one adapter may choose between several paths. Each menu
 * key belongs to exactly one specification of
 * {@code OptionalMenuAdapterLoader}, which names its key explicitly (GF-ADAPTERSPECS:
 * a mod may have several specifications, each with its own appended menu key;
 * today each mod has one); the other keys cover the
 * optional-mod bridges (the four part-removal readers, the three AE2
 * in-place hook keys and the seven grave-mod keys included), the
 * Sophisticated linked-group guard and the Sable location provider, which have
 * no menu specification.</p>
 *
 * <p>The constants and their mod ids are frozen at B0: the hook-to-family
 * table, the loader snapshot and the status lines all refer to them. Build B
 * Sophisticated part 4 appends {@link #SOPHISTICATED_LINKED_GROUPS} (the
 * linked-group commit hook and watch, Advisor Q5), so a linked-group failure
 * never switches off unlinked Sophisticated Storage or Storage in Motion
 * recording. {@link #METAL_BARRELS} was added after B0 with its adapter (Metal
 * Barrels B); it has no hooks, so it has no row in the hook-to-family table.</p>
 */
public enum AdapterKey {
    LOOTR(Kind.MENU, "lootr", "Lootr"),
    SOPHISTICATED_BACKPACKS(Kind.MENU, "sophisticatedbackpacks", "Sophisticated Backpacks"),
    SOPHISTICATED_STORAGE(Kind.MENU, "sophisticatedstorage", "Sophisticated Storage"),
    CREATE(Kind.MENU, "create", "Create mounted storage"),
    ENDER_STORAGE(Kind.MENU, "enderstorage", "Ender Storage"),
    INTEGRATED_TERMINALS(Kind.MENU, "integratedterminals", "Integrated Terminals"),
    OCCULTISM(Kind.MENU, "occultism", "Occultism dimensional storage"),
    RFTOOLS_STORAGE(Kind.MENU, "rftoolsstorage", "RFTools Storage scanner"),
    POCKET_STORAGE(Kind.MENU, "pocketstorage", "Pocket Storage"),
    SOPHISTICATED_STORAGE_CREATE(
            Kind.MENU, "sophisticatedstoragecreateintegration", "Sophisticated Storage Create Integration"),
    STORAGE_IN_MOTION(Kind.MENU, "sophisticatedstorageinmotion", "Sophisticated Storage in Motion"),
    MEKANISM(Kind.MENU, "mekanism", "Mekanism"),
    AE2(Kind.MENU, "ae2", "Applied Energistics 2"),
    AE2WTLIB(Kind.MENU, "ae2wtlib", "AE2WTLib"),
    REFINED_STORAGE(Kind.MENU, "refinedstorage", "Refined Storage"),
    METAL_BARRELS(Kind.MENU, "metalbarrels", "Metal Barrels"),
    FUNCTIONAL_STORAGE(Kind.BRIDGE, "functionalstorage", "Functional Storage"),
    ARS_CAST(Kind.BRIDGE, "ars_nouveau", "Ars Nouveau spell casting"),
    ARS_ITEM(Kind.BRIDGE, "ars_nouveau", "Ars Nouveau item actions"),
    IRONS(Kind.BRIDGE, "irons_spellbooks", "Iron's Spells 'n Spellbooks"),
    MINING_GADGETS(Kind.BRIDGE, "mininggadgets", "Mining Gadgets"),
    BUILDING_GADGETS(Kind.BRIDGE, "buildinggadgets2", "Building Gadgets 2"),
    /** Parts A: single-part removals; share mod ids with other keys, so status and OFF stay per key. */
    PARTS_AE2(Kind.BRIDGE, "ae2", "Applied Energistics 2 parts"),
    PARTS_INTEGRATED_DYNAMICS(Kind.BRIDGE, "integrateddynamics", "Integrated Dynamics parts"),
    PARTS_ENDERIO(Kind.BRIDGE, "enderio", "Ender IO parts"),
    SABLE_RECOGNIZER(Kind.LOCATION, "sable", "Sable sub-level recognizer"),
    SABLE_FRAME(Kind.LOCATION, "sable", "Sable moving frames"),
    /**
     * Sophisticated part 4: Core's linked-storage group commit hook and the EventTrail-side group watch. A bridge
     * key on Core's mod id: the hook target is a Core class, and no menu specification belongs to it. Installed only
     * while Core's file holds the linked-storage package ({@link AdapterKeyPresence}): on a Core 1.4.x its hook is left
     * out quietly and its status line reads "absent".
     */
    SOPHISTICATED_LINKED_GROUPS(Kind.BRIDGE, "sophisticatedcore", "Sophisticated linked storage groups"),
    /**
     * Parts readers design-03 5.1: the AE2 in-place hook family (memory-card pastes of upgrade cards and patterns,
     * crafting-unit upgrades), one key per mod whose classes are hooked, so an absent addon is left out quietly and a
     * changed member turns off only that mod's hooks, never the AE2 part reader. Rows leave through the part-removal
     * bridge's open use action.
     */
    PARTS_AE2_INPLACE(Kind.BRIDGE, "ae2", "Applied Energistics 2 in-place moves"),
    PARTS_ADVANCED_AE_INPLACE(Kind.BRIDGE, "advanced_ae", "Advanced AE in-place moves"),
    PARTS_APPLIED_PNEUMATICS_INPLACE(Kind.BRIDGE, "appliedpneumatics", "Applied Pneumatics in-place moves"),
    /**
     * Graves: one bridge key per grave mod, appended so no earlier ordinal moves. The mod id and the display name are
     * the mod's own (its mods.toml, the name the game's mod list shows); the display name is also the parenthesised
     * mod name of a grave row, so each grave mod id has exactly one bridge key. MineColonies' colony grave rows show
     * no parenthesis.
     */
    GRAVESTONE(Kind.BRIDGE, "gravestone", "Gravestone Mod"),
    TOMBSTONE(Kind.BRIDGE, "tombstone", "Corail Tombstone"),
    SIMPLE_TOMB(Kind.BRIDGE, "simpletomb", "Simple Tombstone"),
    CORPSE(Kind.BRIDGE, "corpse", "Corpse"),
    YIGD(Kind.BRIDGE, "yigd", "You're in Grave Danger"),
    EPITAPHS(Kind.BRIDGE, "epitaphs", "Epitaphs"),
    MINECOLONIES(Kind.BRIDGE, "minecolonies", "MineColonies"),
    /**
     * SA-integrated-parts (Owner Q24's placement rule, build-plan :1796): the Integrated Dynamics part placement hook
     * ({@code ItemPart.useOn}), a part put onto a cable that is already there. Its own key, appended so no earlier
     * ordinal moves, so a changed member turns off only the placement hook, never the part reader
     * ({@link #PARTS_INTEGRATED_DYNAMICS}). Rows leave through the part-removal bridge.
     */
    PARTS_INTEGRATED_DYNAMICS_PLACE(Kind.BRIDGE, "integrateddynamics", "Integrated Dynamics part placement"),
    /** Menu key added with the Excessive Utilities Bag of Holding adapter. */
    EXCESSIVE_UTILITIES(Kind.MENU, "excessive_utilities", "Excessive Utilities"),
    /** Menu key added with the Custom Machinery adapter. */
    CUSTOM_MACHINERY(Kind.MENU, "custommachinery", "Custom Machinery"),
    /** Menu key added with the Legendary Monuments Key Items adapter. */
    LEGENDARY_MONUMENTS(Kind.MENU, "legendarymonuments", "Legendary Monuments"),
    /** My Nether's Delight Blazier food deposit and lit-branch withdrawal bridge (three hooks, no menu). */
    MY_NETHERS_DELIGHT(Kind.BRIDGE, "mynethersdelight", "My Nether's Delight"),
    /** Menu key added with the Nether Chested adapter. */
    NETHER_CHESTED(Kind.MENU, "netherchested", "Nether Chested"),
    /** Create:Mechanical Confection food tray deposit and withdrawal bridge (two hook classes, no menu). */
    CREATE_MECHANICAL_CONFECTION(Kind.BRIDGE, "createmechanicalconfection", "Create:Mechanical Confection"),
    /** Create: Mob Spawners mechanical spawner Soul Catcher deposits and withdrawals (three hooks, no menu). */
    CREATE_MOB_SPAWNERS(Kind.BRIDGE, "create_mob_spawners", "Create: Mob Spawners"),
    /** Create Ore Excavation drill bit deposit and withdrawal bridge key (two hook classes, no menu). */
    CREATE_ORE_EXCAVATION(Kind.BRIDGE, "createoreexcavation", "Create Ore Excavation"),
    /** Ecologics Pot deposit bridge key (two hook classes, no menu). */
    ECOLOGICS(Kind.BRIDGE, "ecologics", "Ecologics"),
    /** Stargate Journey cover bridge key (two hooks, no menu). */
    SGJOURNEY(Kind.BRIDGE, "sgjourney", "Stargate Journey"),
    /** Snowy Spirit wreath deposit bridge key (one hook class, no menu). */
    SNOWY_SPIRIT(Kind.BRIDGE, "snowyspirit", "Snowy Spirit"),
    /** Create: Electro Energetics direct-action bridge key (three hook classes, no menu). */
    ELECTROENERGETICS(Kind.BRIDGE, "electroenergetics", "Create: Electro Energetics"),
    /** Create Submarine (Create Deep Seas): the Underwater Mine's blast, written as one neutral explosion session. */
    CREATE_SUBMARINE(Kind.BRIDGE, "create_submarine", "Create Submarine"),
    /** Berry Pouch: the Apricorn Basket harvest hook (pickup rows). A bridge key on Berry Pouch's mod id; no menu specification belongs to it. */
    BERRY_POUCH(Kind.BRIDGE, "berrypouch", "Berry Pouch"),
    /** Let's Do Foundation storage (Vinery's racks, bottle storage and wine box and Foundation's wall shelf): the deposit and withdrawal of its storage blocks (a direct operation). A bridge key on Foundation's mod id; no menu specification belongs to it. */
    FOUNDATION_STORAGE(Kind.BRIDGE, "foundation", "Let's Do Foundation storage"),
    /** Vinery: the wine bottle block's own deposit and withdrawal (a direct operation). A bridge key on Vinery's mod id; no menu specification belongs to it. */
    VINERY(Kind.BRIDGE, "vinery", "Vinery wine bottles"),
    /** Snow! Real Magic: the covered-block break hook (a left-click on a snow layer that hides a plant). A bridge key on the mod's id; no menu specification belongs to it. */
    SNOW_REAL_MAGIC(Kind.BRIDGE, "snowrealmagic", "Snow! Real Magic!"),
    /** The Quark menu key, added with its held shulker box adapter. */
    QUARK(Kind.MENU, "quark", "Quark"),
    /** Mekanism: the fission meltdown's own block-removal loop, written as one neutral explosion session. */
    MEKANISM_MELTDOWN(Kind.BRIDGE, "mekanism", "Mekanism meltdown"),
    /**
     * Translocators: the crafting grid's put and take (a direct operation, the grid being a block entity with a bare
     * item array). A bridge key on Translocators' mod id; no menu specification belongs to it.
     */
    TRANSLOCATORS(Kind.BRIDGE, "translocators", "Translocators"),
    /** Storage Racks: menu key added with the controller Insert-screen adapter. */
    STORAGE_RACKS(Kind.MENU, "storageracks", "Storage Racks"),
    /** Apothic Enchanting: menu key added with the Enchantment Library adapter. */
    APOTHIC_ENCHANTING(Kind.MENU, "apothic_enchanting", "Apothic Enchanting"),
    /** Cobblemon: Mega Showdown menu key added with the Tera Pouch and Zygarde Cube adapter. */
    MEGA_SHOWDOWN(Kind.MENU, "mega_showdown", "Cobblemon: Mega Showdown"),
    /** The Bumblezone: menu key added with the Crystalline Flower adapter. */
    THE_BUMBLEZONE(Kind.MENU, "the_bumblezone", "The Bumblezone"),
    /** Create: Tweaked Controllers lectern dock, swap and take-out bridge key (four hook classes, no menu). */
    CREATE_TWEAKED_CONTROLLERS(Kind.BRIDGE, "create_tweaked_controllers", "Create: Tweaked Controllers"),
    /** Simple Storage Network drawer withdrawal bridge (one hook class, no menu). */
    STORAGE_NETWORK(Kind.BRIDGE, "storagenetwork", "Simple Storage Network"),
    /** Create: Some Assembly Required: pieces added to and taken from a placed sandwich (bridge key, hooks only, no menu specification). */
    SOME_ASSEMBLY_REQUIRED(Kind.BRIDGE, "someassemblyrequired", "Create: Some Assembly Required"),
    /** Create: Connected: the Kinetic Bridge's far end, placed one tick after the player's own place of the bridge (the later-tick ticket). A bridge key on the mod's id; no menu specification belongs to it. */
    CREATE_CONNECTED(Kind.BRIDGE, "create_connected", "Create: Connected"),
    /** Create: Gears n' Kinetics: the planetary and ring gears' structure blocks, set one tick after the player's own place of the gear (the later-tick ticket). A bridge key on the mod's id; no menu specification belongs to it. */
    GNKINETICS(Kind.BRIDGE, "gnkinetics", "Gears n' Kinetics"),
    /** Easy Piglins barterer withdrawal bridge key (one hook class, no menu). */
    EASY_PIGLINS(Kind.BRIDGE, "easy_piglins", "Easy Piglins"),
    /** Create: Aeroworks console module deposit and wrench withdrawal bridge key (two hook classes, no menu). */
    AEROWORKS(Kind.BRIDGE, "aeroworks", "Create: Aeroworks"),
    /** Reliquified Twilight Forest: the bundle-like relics' right-click insert and pop, which Relics' click event cancels before vanilla's item-click step (the click proof). A bridge key on the mod's id; no menu specification belongs to it. */
    RELIQUIFIED_TWILIGHT_FOREST(Kind.BRIDGE, "reliquified_twilight_forest", "Reliquified Twilight Forest"),
    /** Menu key added with the Irregular Implements Ender Mailbox adapter. */
    IRREGULAR_IMPLEMENTS(Kind.MENU, "irregular_implements", "Irregular Implements"),
    /**
     * Bosses'Rise (FU-288 F1, kill credit B): the two cancel-death hooks that keep each boss's lethal hit for its
     * later finishing hit. A bridge key on the mod's id; no menu specification belongs to it.
     */
    BOSSES_RISE(Kind.BRIDGE, "block_factorys_bosses", "Bosses'Rise"),
    /** Cobblemon lectern and fossil machine bridge key (one hook, no menu). */
    COBBLEMON(Kind.BRIDGE, "cobblemon", "Cobblemon"),
    /** CobbleFurnies part reader key: the pot, concrete and glass pieces taken out and put in (no hook, no menu). */
    PARTS_COBBLEFURNIES(Kind.BRIDGE, "cobblefurnies", "CobbleFurnies parts"),
    /** Plonk placed-items deposit bridge key (one hook class, no menu). */
    PLONK(Kind.BRIDGE, "plonk", "Plonk"),
    /** Transfer Labels label-removal withdrawal bridge key (three hooks, no menu). */
    TRANSFER_LABELS(Kind.BRIDGE, "transfer_labels", "Transfer Labels"),
    /** Mantle: the lectern take-book payload hook, a direct withdrawal and the player's own overflow drop (bridge key, no menu). */
    MANTLE(Kind.BRIDGE, "mantle", "Mantle"),
    /** Let's Do Farm & Charm: the plow and seeder carts a player pulls on foot (the pulled scope and the sow permit); no menu. */
    FARM_AND_CHARM(Kind.BRIDGE, "farm_and_charm", "Let's Do Farm & Charm"),
    /** Menu key added with the ProjectE Alchemical Bag adapter. */
    PROJECTE(Kind.MENU, "projecte", "ProjectE"),
    /** Supplementaries Notice Board direct-store reader (no menu, no hook). */
    SUPPLEMENTARIES(Kind.BRIDGE, "supplementaries", "Supplementaries"),
    /** Twilight Forest: the result spill from a shift-click at the Uncrafting Table. */
    TWILIGHT_FOREST(Kind.BRIDGE, "twilightforest", "Twilight Forest"),
    WAYSTONES(Kind.BRIDGE, "waystones", "Waystones"),
    /** Farmer's Delight: the Stove's native food placement (row farmersdelight#3). */
    FARMERS_DELIGHT(Kind.BRIDGE, "farmersdelight", "Farmer's Delight"),
    /** Draconic Evolution mining drops delivered to the acting player's personal Ender Chest. */
    DRACONIC_ENDER_COLLECTION(Kind.BRIDGE, "draconicevolution", "Draconic Evolution Ender Collection"),
    DRACONIC_RECEPTACLE(Kind.BRIDGE, "draconicevolution", "Draconic Evolution Dislocator Receptacle"),
    MCJTYLIB_MODULE_INSTALL(Kind.BRIDGE, "mcjtylib", "RFTools module installation"),
    WAYSTONES_MODIFIERS(Kind.MENU, "waystones", "Waystones modifiers"),
    ACTUALLYADDITIONS(Kind.BRIDGE, "actuallyadditions", "Actually Additions"),
    FRAMED_BLOCKS(Kind.MENU, "framedblocks", "FramedBlocks"),
    MYSTICAL_AGRICULTURE_PEDESTALS(Kind.BRIDGE, "mysticalagriculture", "Mystical Agriculture Pedestals"),
    INTEGRATED_DIRECT_MACHINES(Kind.BRIDGE, "integrateddynamics", "Integrated Dynamics direct machines"),
    /** Draconic Evolution #11 M: the reactor meltdown's own block-removal process. */
    DRACONIC_REACTOR_MELTDOWN(Kind.BRIDGE, "draconicevolution", "Draconic Evolution reactor meltdown"),
    MEKANISM_BIN(Kind.BRIDGE, "mekanism", "Mekanism Bin"),
    CREATE_ADDITION(Kind.BRIDGE, "createaddition", "Create Crafts & Additions Rolling Mill"),
    /** Draconic Evolution #8: fuel clicks in the reactor's screen. */
    DRACONIC_REACTOR_FUEL(Kind.BRIDGE, "draconicevolution", "Draconic Evolution reactor fuel"),
    /** Names the upgrade and backpack that took a ground item, and sees a carried magnet's pull. Its own key, so a
     * changed upgrade class turns off only that, never the backpack menus. */
    SOPHISTICATED_BACKPACK_PICKUPS(Kind.BRIDGE, "sophisticatedbackpacks", "Sophisticated Backpacks pickups"),
    /** Create sets a moving structure's blocks back, or takes them up, inside a player's action: they aren't
     * the player's. Its own key, so a changed Create class turns off only this, never Create's other logging. */
    CREATE_CONTRAPTION_PAUSE(Kind.BRIDGE, "create", "Create moving structures"),
    /** Clicks that move an item in or out of a Create block no store rule can read. Its own key: a Create that lacks
     * something these hooks use turns off only them, never what {@link #CREATE} logs. */
    CREATE_CLICKS(Kind.BRIDGE, "create", "Create clicked blocks");

    /** What kind of EventTrail code the key switches. */
    public enum Kind {
        /** A menu adapter registered by the optional menu adapter loader. */
        MENU,
        /** An optional-mod bridge reached from hooks or lifecycle callbacks. */
        BRIDGE,
        /** The optional location provider. */
        LOCATION
    }

    private final Kind kind;
    private final String modId;
    private final String displayName;

    AdapterKey(Kind kind, String modId, String displayName) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.modId = Objects.requireNonNull(modId, "modId");
        this.displayName = Objects.requireNonNull(displayName, "displayName");
    }

    public Kind kind() {
        return kind;
    }

    /** The installed mod whose presence this key's adapter depends on. */
    public String modId() {
        return modId;
    }

    /** Operator-facing name used in warnings and status lines. */
    public String displayName() {
        return displayName;
    }

    /**
     * The menu key whose loader specification has this mod id. Bridge and
     * location keys are never returned, because two of them can share a mod id.
     * GF-ADAPTERSPECS: when several menu keys share the mod id (a mod with
     * several specifications), none is returned, so a lookup by mod id never
     * picks one of them by declaration order: look such keys up by key.
     */
    public static Optional<AdapterKey> forMenuModId(String modId) {
        if (modId == null) return Optional.empty();
        AdapterKey found = null;
        for (AdapterKey key : values()) {
            if (key.kind == Kind.MENU && key.modId.equals(modId)) {
                if (found != null) return Optional.empty();
                found = key;
            }
        }
        return Optional.ofNullable(found);
    }
}
