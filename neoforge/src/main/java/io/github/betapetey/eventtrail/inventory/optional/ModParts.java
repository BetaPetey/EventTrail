package io.github.betapetey.eventtrail.inventory.optional;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookVerdicts;
import io.github.betapetey.eventtrail.adapters.hooks.check.HookCheckResult;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility.IntegrationState;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** The words for a server owner: which mod an adapter key belongs to, and what the log misses while the key is off. */
final class ModParts {
    /** For mods of which nobody has shown yet what the rest of EventTrail logs without a part for them. */
    static final String OWN_PART_ONLY = "what EventTrail logs only through its own part for this mod";
    /** Some hooks sit in a class of another mod that theirs needs. Then it's that mod's version that doesn't fit. */
    private static final Map<String, String> MODS_THAT_OTHERS_NEED = Map.of(
            "net.p3pp3rf1y.sophisticatedcore.", "Sophisticated Core",
            "org.cyclops.integrateddynamics.", "Integrated Dynamics",
            "org.cyclops.commoncapabilities.", "Common Capabilities",
            "org.cyclops.cyclopscore.", "Cyclops Core",
            "it.hurts.sskirillss.relics.", "Relics",
            "net.satisfy.vinery.", "Vinery");
    /**
     * The rest of EventTrail still logs some of what these parts are for. Their mod is then only partly off, also if no
     * other part of it is left. Create's keys aren't here: with all of them off, the lines say "off" and what's missing.
     */
    private static final Set<AdapterKey> SOME_STILL_LOGGED = EnumSet.of(AdapterKey.SOPHISTICATED_STORAGE, AdapterKey.CREATE_ADDITION,
            AdapterKey.CREATE_ORE_EXCAVATION, AdapterKey.AEROWORKS, AdapterKey.INTEGRATED_DIRECT_MACHINES, AdapterKey.MEKANISM_BIN,
            AdapterKey.PARTS_AE2, AdapterKey.PARTS_AE2_INPLACE, AdapterKey.FUNCTIONAL_STORAGE, AdapterKey.STORAGE_NETWORK,
            AdapterKey.PARTS_ENDERIO, AdapterKey.MY_NETHERS_DELIGHT, AdapterKey.ECOLOGICS, AdapterKey.FOUNDATION_STORAGE,
            AdapterKey.VINERY, AdapterKey.QUARK, AdapterKey.TRANSLOCATORS, AdapterKey.COBBLEMON, AdapterKey.EASY_PIGLINS,
            AdapterKey.BOSSES_RISE, AdapterKey.TRANSFER_LABELS, AdapterKey.SUPPLEMENTARIES, AdapterKey.TWILIGHT_FOREST,
            AdapterKey.WAYSTONES, AdapterKey.DRACONIC_RECEPTACLE);

    private ModParts() {
    }

    static boolean isSomeStillLoggedWithout(AdapterKey key) {
        return SOME_STILL_LOGGED.contains(key);
    }

    /** The name of the mod whose installed version doesn't fit the hook that stopped, or null if no mod's version is the reason. */
    static String misfit(HookVerdicts.Stop stop) {
        String target = HookCheckResult.differingTarget(stop.reason());
        if (target == null || target.startsWith("net.minecraft.") || target.startsWith("net.neoforged.")) return null;
        for (Map.Entry<String, String> needed : MODS_THAT_OTHERS_NEED.entrySet()) {
            if (target.startsWith(needed.getKey())) return needed.getValue();
        }
        return of(stop.key()).mod();
    }

    /**
     * @param mod     the mod's name, the same for all its keys
     * @param name    the part of the mod, or empty if the key stands for the whole mod
     * @param missing what isn't logged while it's off, to follow "Not logged: "
     */
    record Part(String mod, String name, String missing) {
    }

    static Part of(IntegrationState state) {
        return state.key() == null ? new Part(state.displayName(), "", "items moved in its screens") : of(state.key());
    }

    /** Has no default on purpose: a new key doesn't compile until it has its words here. */
    static Part of(AdapterKey key) {
        return switch (key) {
            case LOOTR -> new Part("Lootr", "", "items that players put into and take out of its chests, barrels and Shulker Boxes");
            case SOPHISTICATED_BACKPACKS -> new Part("Sophisticated Backpacks", "backpacks",
                    "items moved in a backpack or with its Deposit Upgrade and Restock Upgrade, and items moved with the transfer buttons of moving Sophisticated Storage");
            case SOPHISTICATED_BACKPACK_PICKUPS -> new Part("Sophisticated Backpacks", "pickups",
                    "items from the ground that a Pickup Upgrade or a Magnet Upgrade puts into a carried backpack");
            case SOPHISTICATED_STORAGE -> new Part("Sophisticated Storage", "", "items moved in the screens of its chests, barrels and Shulker Boxes");
            case SOPHISTICATED_LINKED_GROUPS -> new Part("Sophisticated Core", "linked storage", "items moved in storages that are linked to each other");
            case SOPHISTICATED_STORAGE_CREATE -> new Part("Sophisticated Storage Create Integration", "",
                    "items moved in Sophisticated Storage on Create's moving structures");
            case STORAGE_IN_MOTION -> new Part("Sophisticated Storage in Motion", "", "items moved in its moving storages");
            case CREATE -> new Part("Create", "storage, shops and orders",
                    "items moved in storage on moving structures, in Toolboxes, Item Hatches, shops and orders, brackets, and some items put on Depots, Belts and Basins by hand");
            case CREATE_CONTRAPTION_PAUSE -> new Part("Create", "moving structures",
                    "nothing, but the log can name the player who stopped or assembled a moving structure as the one who placed or removed its blocks");
            case CREATE_CLICKS -> new Part("Create", "Mechanical Crafters",
                    "Crafter Slot Covers put on and taken off Mechanical Crafters, and some of the items put into and taken out of them by hand");
            case CREATE_ADDITION -> new Part("Create Crafts & Additions", "Rolling Mill",
                    "some of the items put into and taken out of the Rolling Mill by hand");
            case CREATE_CONNECTED -> new Part("Create: Connected", "Kinetic Bridge", "the far end of a Kinetic Bridge that a player placed");
            case CREATE_MECHANICAL_CONFECTION -> new Part("Create: Mechanical Confection", "food trays", "food put on and taken off a tray");
            case CREATE_MOB_SPAWNERS -> new Part("Create: Mob Spawners", "Mechanical Spawner", "Soul Catchers put into and taken out of a Mechanical Spawner");
            case CREATE_ORE_EXCAVATION -> new Part("Create Ore Excavation", "drills", "some of the drill bits put into and taken out of its machines");
            case CREATE_SUBMARINE -> new Part("Create Submarine", "Underwater Mine", "blocks destroyed by an Underwater Mine");
            case CREATE_TWEAKED_CONTROLLERS -> new Part("Create: Tweaked Controllers", "lecterns", "controllers put on and taken off a lectern");
            case ELECTROENERGETICS -> new Part("Create: Electro Energetics", "panels and fuse holders",
                    "items put into and taken out of electrical panels and fuse holders");
            case GNKINETICS -> new Part("Create: Gears n' Kinetics", "large gears", "the outer blocks of a large gear that a player placed");
            case AEROWORKS -> new Part("Create: Aeroworks", "consoles", "some of the modules put into and taken out of a console");
            case SOME_ASSEMBLY_REQUIRED -> new Part("Create: Some Assembly Required", "sandwiches", "items added to and taken from a placed sandwich");
            case ENDER_STORAGE -> new Part("Ender Storage", "", "items moved in its Ender Chests and Ender Pouches");
            case INTEGRATED_TERMINALS -> new Part("Integrated Terminals", "", "items moved in its storage terminals");
            case PARTS_INTEGRATED_DYNAMICS -> new Part("Integrated Dynamics", "taking parts off", "parts, facades and cables taken off a cable block");
            case PARTS_INTEGRATED_DYNAMICS_PLACE -> new Part("Integrated Dynamics", "putting parts on", "parts put onto a cable that's already there");
            case INTEGRATED_DIRECT_MACHINES -> new Part("Integrated Dynamics", "Drying Basin and Squeezer",
                    "some of the items put into and taken out of the Drying Basin and the Squeezer by hand");
            case OCCULTISM -> new Part("Occultism", "dimensional storage", "items moved in its dimensional storage");
            case RFTOOLS_STORAGE -> new Part("RFTools Storage", "Storage Scanner",
                    "items that a player takes out of storage with the Storage Scanner, or uses up in its crafting grid");
            case MCJTYLIB_MODULE_INSTALL -> new Part("McJtyLib", "RFTools modules", "modules put into an RFTools machine with a click");
            case POCKET_STORAGE -> new Part("Pocket Storage", "", "items moved in a pocket storage");
            case MEKANISM -> new Part("Mekanism", "machines and QIO", "items moved in its machines, personal storage, the Robit and the QIO");
            case MEKANISM_BIN -> new Part("Mekanism", "Bins", "some of the items put into and taken out of a Bin by hand");
            case MEKANISM_MELTDOWN -> new Part("Mekanism", "reactor meltdowns", "blocks destroyed by a reactor's meltdown");
            case AE2 -> new Part("Applied Energistics 2", "terminals and machines", "items moved in its terminals, Portable Cells and machines");
            case PARTS_AE2 -> new Part("Applied Energistics 2", "taking parts off",
                    "parts, facades and cables taken off a cable block, and some of the machines taken down with a wrench");
            case PARTS_AE2_INPLACE -> new Part("Applied Energistics 2", "clicks on placed parts",
                    "parts, facades and upgrades put on by hand, Memory Card pastes, what a Conversion Monitor moves, and some of the items put into and taken out of a Charger");
            case AE2WTLIB -> new Part("AE2WTLib", "", "items moved in its wireless terminals");
            case PARTS_ADVANCED_AE_INPLACE -> new Part("Advanced AE", "pasted patterns", "patterns pasted into its machines");
            case PARTS_APPLIED_PNEUMATICS_INPLACE -> new Part("Applied Pneumatics", "pasted patterns", "patterns pasted into its machines");
            case REFINED_STORAGE -> new Part("Refined Storage", "", "items moved in its grids and at Storage Monitors");
            case METAL_BARRELS -> new Part("Metal Barrels", "", "items moved in its barrels");
            case FUNCTIONAL_STORAGE -> new Part("Functional Storage", "",
                    "items put into and taken out of its normal and framed drawers by hand, and some of those put into its Compacting and Ender Drawers");
            case STORAGE_NETWORK -> new Part("Simple Storage Network", "drawers", "some of the items that a punch takes out of a drawer");
            case STORAGE_RACKS -> new Part("Storage Racks", "controller", "items put in with the controller's Insert screen");
            case ARS_CAST -> new Part("Ars Nouveau", "spells",
                    "mobs killed with a plain Harm spell (Touch or Projectile) from a Spell Book, and who killed a player with one");
            case ARS_ITEM -> new Part("Ars Nouveau", "items moved by spells",
                    "items that a player moves with a plain Item Pickup or Toss spell from a Spell Book");
            case IRONS -> new Part("Iron's Spells 'n Spellbooks", "spells",
                    "mobs killed with the Firebolt or Shockwave spell, and who killed a player with one");
            case MINING_GADGETS -> new Part("Mining Gadgets", "", "blocks broken with a Mining Gadget");
            case BUILDING_GADGETS -> new Part("Building Gadgets 2", "", "blocks placed and removed with its gadgets");
            case PARTS_ENDERIO -> new Part("Ender IO", "conduits",
                    "single conduits and facades taken out of a block, and some of the machines taken down with a wrench");
            case SABLE_RECOGNIZER -> new Part("Sable", "block positions",
                    "nearly everything that happens at a block, kills and deaths, and items moved by hand on entities, on the whole server");
            case SABLE_FRAME -> new Part("Sable", "moving ships", "nearly everything that happens at a block on a ship");
            case GRAVESTONE -> new Part("Gravestone Mod", "", "items that players take out of its graves, and from whose grave dropped items came");
            case TOMBSTONE -> new Part("Corail Tombstone", "", "items that players take out of its graves");
            case SIMPLE_TOMB -> new Part("Simple Tombstone", "", "items that players take out of its graves");
            case CORPSE -> new Part("Corpse", "", OWN_PART_ONLY);
            case YIGD -> new Part("You're in Grave Danger", "", OWN_PART_ONLY);
            case EPITAPHS -> new Part("Epitaphs", "", OWN_PART_ONLY);
            case MINECOLONIES -> new Part("MineColonies", "graves", OWN_PART_ONLY);
            case EXCESSIVE_UTILITIES -> new Part("Excessive Utilities", "Bag of Holding", "items moved in a Bag of Holding");
            case CUSTOM_MACHINERY -> new Part("Custom Machinery", "", "items moved in its machines");
            case LEGENDARY_MONUMENTS -> new Part("Legendary Monuments", "Key Items", "items moved in the Key Items screen");
            case MY_NETHERS_DELIGHT -> new Part("My Nether's Delight", "Blazier", "some of the food put on and taken off a Blazier");
            case NETHER_CHESTED -> new Part("Nether Chested", "", "items moved in its Nether Chest");
            case ECOLOGICS -> new Part("Ecologics", "Pot", "some of the items put into a Pot");
            case SGJOURNEY -> new Part("Stargate Journey", "covers", "covers put on and taken off a Stargate");
            case SNOWY_SPIRIT -> new Part("Snowy Spirit", "wreaths", "wreaths hung on a door");
            case BERRY_POUCH -> new Part("Berry Pouch", "Apricorn Basket", "what a player picks with an Apricorn Basket");
            case FOUNDATION_STORAGE -> new Part("Let's Do Foundation", "storage blocks",
                    "some of the items put on and taken off its shelves, and Vinery's bottle racks and wine boxes");
            case VINERY -> new Part("Vinery", "wine bottles", "some of the bottles added to and taken from a placed wine bottle");
            case FARM_AND_CHARM -> new Part("Let's Do Farm & Charm", "carts", "fields that a player plows and sows with a cart");
            case SNOW_REAL_MAGIC -> new Part("Snow! Real Magic!", "plants under snow", "plants that a player breaks under a layer of snow");
            case QUARK -> new Part("Quark", "storage buttons and tools",
                    "items moved with storage buttons, in a Shulker Box in the inventory or packed with a chest, crops planted with a Seed Pouch, and some harvested by right click");
            case TRANSLOCATORS -> new Part("Translocators", "crafting grid", "some of the items put on and taken off a crafting grid");
            case APOTHIC_ENCHANTING -> new Part("Apothic Enchanting", "Enchantment Library", "books put into and taken out of an Enchantment Library");
            case MEGA_SHOWDOWN -> new Part("Cobblemon: Mega Showdown", "Tera Pouch and Zygarde Cube", "items moved in a Tera Pouch or a Zygarde Cube");
            case COBBLEMON -> new Part("Cobblemon", "lecterns and fossil machines", "some of the items put into and taken out of lecterns and fossil machines");
            case THE_BUMBLEZONE -> new Part("The Bumblezone", "Crystalline Flower", "items moved in a Crystalline Flower");
            case EASY_PIGLINS -> new Part("Easy Piglins", "barterer", "some of the piglins taken out of a barterer");
            case RELIQUIFIED_TWILIGHT_FOREST -> new Part("Reliquified Twilight Forest", "relics that hold items", "items put into and taken out of such a relic");
            case IRREGULAR_IMPLEMENTS -> new Part("Irregular Implements", "Ender Mailbox", "items moved in an Ender Mailbox");
            case BOSSES_RISE -> new Part("Bosses'Rise", "boss kills", "kills of most of its bosses (or the log names the wrong player for them)");
            case PARTS_COBBLEFURNIES -> new Part("CobbleFurnies", "exchangeable pieces", "pieces put into and taken out of its furniture");
            case PLONK -> new Part("Plonk", "", "items put down with Plonk");
            case TRANSFER_LABELS -> new Part("Transfer Labels", "", "some of the items that a player gets back with a removed label");
            case MANTLE -> new Part("Mantle", "lecterns", "books taken from its lecterns");
            case PROJECTE -> new Part("ProjectE", "Alchemical Bags", "items moved in an Alchemical Bag");
            case SUPPLEMENTARIES -> new Part("Supplementaries", "cannons, projectiles and Notice Boards",
                    "most of what cannonballs, bricks, slingshots and Rope Arrows do, bombs picked up again, arrows picked up into a Quiver, and some items in Notice Boards");
            case TWILIGHT_FOREST -> new Part("Twilight Forest", "Uncrafting Table and Lifedrain Scepter",
                    "results that fall to the ground when a player Shift-clicks them at an Uncrafting Table, and some of the kills with a Lifedrain Scepter");
            case WAYSTONES -> new Part("Waystones", "Warp Plates", "some of the items put into and taken out of a Warp Plate by hand");
            case WAYSTONES_MODIFIERS -> new Part("Waystones", "modifiers", "items moved in the modifier slots of a Waystone or a Warp Plate");
            case FARMERS_DELIGHT -> new Part("Farmer's Delight", "Stove", "food put on a Stove");
            case DRACONIC_ENDER_COLLECTION -> new Part("Draconic Evolution", "Ender Collection", "mined items that go straight into a player's Ender Chest");
            case DRACONIC_RECEPTACLE -> new Part("Draconic Evolution", "Dislocator Receptacle",
                    "some of the Dislocators put into and taken out of a Receptacle");
            case DRACONIC_REACTOR_MELTDOWN -> new Part("Draconic Evolution", "reactor meltdowns", "blocks destroyed by a reactor's meltdown");
            case DRACONIC_REACTOR_FUEL -> new Part("Draconic Evolution", "reactor fuel", "fuel and shards put into and taken out of a reactor");
            case ACTUALLYADDITIONS -> new Part("Actually Additions", "Traveler's Sack", "items that a Traveler's Sack picks up");
            case FRAMED_BLOCKS -> new Part("FramedBlocks", "Framed Chests and storage",
                    "items moved in its Framed Chests, single or double, and in its other storage blocks with the same screen");
            case MYSTICAL_AGRICULTURE_PEDESTALS -> new Part("Mystical Agriculture", "pedestals", "items that a click takes off a pedestal");
        };
    }
}
