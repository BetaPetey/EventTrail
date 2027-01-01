package io.github.betapetey.eventtrail.events.block;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;

import java.util.Set;

/**
 * Minecraft's own ground, as it lies in the world. A tree that grows turns it into other ground, and that isn't worth a
 * line. The list is closed on purpose: Minecraft's tag for dirt can also hold blocks that somebody made and placed, such as
 * a mod's planter, and a line about one of those has to stay.
 */
public final class NaturalGround {
    private static final Set<String> BLOCKS = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt",
            "minecraft:rooted_dirt", "minecraft:podzol", "minecraft:mycelium", "minecraft:moss_block", "minecraft:mud",
            "minecraft:clay");

    private NaturalGround() {
    }

    public static boolean has(Block block) {
        return has(BuiltInRegistries.BLOCK.getKey(block).toString());
    }

    /** {@code blockId}: as in a line, such as "minecraft:dirt". */
    public static boolean has(String blockId) {
        return BLOCKS.contains(blockId);
    }
}
