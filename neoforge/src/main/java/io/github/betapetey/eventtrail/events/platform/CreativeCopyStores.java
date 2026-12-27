package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.common.Tags;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The blocks whose mod leaves a creative player's hand alone by its own check and still keeps the item he put in. The
 * game skips nothing in such a click, so it looks exactly like a slot that only shows a copy; only the block says which it
 * is. Each class here was read in its pinned jar: in creative the click writes a real copy into the block's one store, and
 * the block gives that item out again later. Exact classes only: a subclass or another mod's block changes nothing.
 */
final class CreativeCopyStores {
    private static final String JAR = "net.mehvahdjukaar.supplementaries.common.block.blocks.JarBlock";
    private static final String DISPLAY_STAND = "de.ellpeck.actuallyadditions.mod.blocks.BlockDisplayStand";
    private static final String CUTTING_BOARD = "vectorwing.farmersdelight.common.block.CuttingBoardBlock";
    private static final String SKILLET = "vectorwing.farmersdelight.common.block.SkilletBlock";
    private static final String COPYCAT_PANEL = "com.simibubi.create.content.decoration.copycat.CopycatPanelBlock";
    private static final String COPYCAT_STEP = "com.simibubi.create.content.decoration.copycat.CopycatStepBlock";

    static final Set<String> BLOCKS = Set.of(
            // Handcrafted 4.0.3, plate and cup sets: setStack keeps one; an empty hand makes it fall out.
            "earth.terrarium.handcrafted.common.blocks.crockery.CrockeryComboBlock",
            // Cooking for Blockheads 21.1.24: one slice goes into the first free cell and pops out as toast.
            "net.blay09.mods.cookingforblockheads.block.ToasterBlock",
            // SecurityCraft 1.10.2.1, also the glowing one: setDisplayedStack keeps one; a sneaking click gives it back.
            "net.geforcemods.securitycraft.blocks.DisplayCaseBlock",
            // Supplementaries 4.0.2: a cookie goes into the first free cell; an empty hand takes the last one out.
            JAR,
            // Twilight Forest 4.8.3345: setTheItem keeps one; the next click gives it back.
            "twilightforest.block.DryingRackBlock",
            // Twilight Forest 4.8.3345: as many of the held stack as fit; an empty hand takes them out.
            "twilightforest.block.MasonJarBlock",
            // Actually Additions 1.3.26, the Empowerer is the same class: slot 0 keeps one; an empty hand takes it.
            DISPLAY_STAND,
            // Actually Additions 1.3.26: slot 0 keeps the lens; an empty hand takes it.
            "de.ellpeck.actuallyadditions.mod.blocks.BlockAtomicReconstructor",
            // Actually Additions 1.3.26, every kind of relay: slot 0 keeps the upgrade; a sneaking empty hand takes it.
            "de.ellpeck.actuallyadditions.mod.blocks.BlockLaserRelay",
            // PneumaticCraft 8.2.23 and 8.2.24, table and shelf: slot 0 keeps one; the next click makes it fall out. Not
            // the Tag Workbench: its item lies in two places at once, so no store of it is proven, in survival either.
            "me.desht.pneumaticcraft.common.block.DisplayTableBlock",
            "me.desht.pneumaticcraft.common.block.DisplayTableBlock$Shelf",
            // Iron Furnaces 4.3.2: the augment stays in its own slot of the furnace and works there; its screen gives it back.
            "ironfurnaces.blocks.furnaces.BlockCopperFurnace",
            "ironfurnaces.blocks.furnaces.BlockCrystalFurnace",
            "ironfurnaces.blocks.furnaces.BlockDiamondFurnace",
            "ironfurnaces.blocks.furnaces.BlockEmeraldFurnace",
            "ironfurnaces.blocks.furnaces.BlockGoldFurnace",
            "ironfurnaces.blocks.furnaces.BlockIronFurnace",
            "ironfurnaces.blocks.furnaces.BlockMillionFurnace",
            "ironfurnaces.blocks.furnaces.BlockNetheriteFurnace",
            "ironfurnaces.blocks.furnaces.BlockObsidianFurnace",
            "ironfurnaces.blocks.furnaces.BlockSilverFurnace",
            "ironfurnaces.blocks.furnaces.other.BlockAllthemodiumFurnace",
            "ironfurnaces.blocks.furnaces.other.BlockUnobtainiumFurnace",
            "ironfurnaces.blocks.furnaces.other.BlockVibraniumFurnace",
            // Create 6.0.10: heldItem keeps one; a left click gives it back, and so does breaking the block.
            "com.simibubi.create.content.decoration.placard.PlacardBlock",
            // Create 6.0.10: consumedItem keeps the block it now looks like; a wrench takes it out again.
            COPYCAT_PANEL, COPYCAT_STEP,
            // Silent Gear 4.2.1.1: the whole held stack lies on the anvil; the next click makes it fall off.
            "net.silentchaos512.gear.block.stoneanvil.StoneAnvilBlock",
            // Farmer's Delight 1.3.4: as many of the held stack as fit; an empty hand takes them all off.
            CUTTING_BOARD,
            // Farmer's Delight 1.3.4: as many of the held food as fit; an empty hand takes them all out.
            SKILLET);

    private CreativeCopyStores() {
    }

    static boolean holds(Block block) {
        return block != null && BLOCKS.contains(block.getClass().getName());
    }

    /**
     * The one move of a creative click at a listed block that his inventory does not show ({@link CreativeStoreMoves#prove},
     * which also asks for a real player in creative). A put: the store gained only the held stack's exact item, no more of it
     * than he held. A take: exactly one item left, or all of them where the mod takes all, and {@link #givesNothing} says why
     * he got none. Null for anything else.
     */
    static List<Transfer> move(ServerPlayer player, Block block, ItemStack held,
                               Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> playerBefore,
                               Map<InventoryItemIdentity, Long> storeAfter, Map<InventoryItemIdentity, Long> playerAfter) {
        if (!holds(block)) return null;
        var proof = CreativeStoreMoves.prove(CreativeStoreMoves.actor(player, false), held, storeBefore, storeAfter,
                playerBefore, playerAfter, item -> givesNothing(player, block, held, item, playerBefore));
        if (!proof.proven()) return null;
        Transfer move = proof.transfer();
        if (move.direction() != TransactionDirection.WITHDRAWAL) return List.of(move);
        return (takesAll(block) ? storeAfter.isEmpty() : move.quantity() == 1) ? List.of(move) : null;
    }

    /** Farmer's Delight's board and skillet hold one stack, and a take is the whole of it. */
    private static boolean takesAll(Block block) {
        String name = block.getClass().getName();
        return name.equals(CUTTING_BOARD) || name.equals(SKILLET);
    }

    /**
     * Four mods take an item out in creative and give nothing. Farmer's Delight 1.3.4 empties its Cutting Board and its
     * Skillet for an empty hand and drops what was there; the board looks at the main hand, whichever hand clicked, and
     * would cut with a knife in it. The Display Stand (Actually Additions 1.3.26) empties for a
     * hand that holds the same item and never adds to it. The Jar (Supplementaries 4.0.2) gives its cookie to an empty hand
     * through the game's {@code ItemUtils.createFilledResult}, which gives a creative player nothing he already has. A
     * wrench empties both Copycats (Create 6.0.10) and hands the block out in survival only.
     */
    private static boolean givesNothing(ServerPlayer player, Block block, ItemStack held, InventoryItemIdentity item,
                                        Map<InventoryItemIdentity, Long> playerBefore) {
        return switch (block.getClass().getName()) {
            case DISPLAY_STAND -> !held.isEmpty() && InventoryItemIdentity.of(held).equals(item);
            case JAR -> held.isEmpty() && playerBefore.getOrDefault(item, 0L) > 0;
            case CUTTING_BOARD -> held.isEmpty() && player.getMainHandItem().isEmpty();
            case SKILLET -> held.isEmpty();
            case COPYCAT_PANEL, COPYCAT_STEP -> held.is(Tags.Items.TOOLS_WRENCH);
            default -> false;
        };
    }

    /**
     * Whether a block's store lost an item in a creative click while his inventory stayed as it was: with no row, a gap. At
     * the Jar, the Display Stand and the two Copycats always; at any other block only for a right click with an empty hand
     * after which the store holds nothing more than before. A tool or an ingredient in the hand may use the item up, and an
     * item that turned into another one was made, not taken.
     */
    static boolean lostUnseen(Block block, boolean useOn, ItemStack held, Map<InventoryItemIdentity, Long> storeBefore,
                              Map<InventoryItemIdentity, Long> playerBefore, Map<InventoryItemIdentity, Long> storeAfter,
                              Map<InventoryItemIdentity, Long> playerAfter) {
        if (!playerBefore.equals(playerAfter) || storeBefore.entrySet().stream()
                .noneMatch(had -> storeAfter.getOrDefault(had.getKey(), 0L) < had.getValue())) return false;
        return Set.of(DISPLAY_STAND, JAR, COPYCAT_PANEL, COPYCAT_STEP).contains(block.getClass().getName())
                || useOn && held.isEmpty() && storeAfter.entrySet().stream()
                .noneMatch(has -> has.getValue() > storeBefore.getOrDefault(has.getKey(), 0L));
    }
}
