package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.storage.LookupThings;
import io.github.betapetey.eventtrail.storage.ThingFilter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The blocks that belong to the items an {@code item:} filter names, by the game's own link ({@link Block#asItem()}):
 * {@code minecraft:redstone_wire} for {@code item:redstone}, a wall torch for a torch, a crop for its seeds, and the
 * same for every installed mod (Owner 8:53 PM 12-24, point 8).
 */
final class ItemBlockLinks {
    /** More linked blocks than this and the filter is refused; only a very short ID with {@code *} can get there. */
    static final int MAX_LINKED_BLOCKS = 256;

    private ItemBlockLinks() {
    }

    /**
     * The IDs of the blocks whose item a value names while no value matches the block's own ID (the search finds those
     * by itself). Empty when the game's lists cannot be read; null for more than {@link #MAX_LINKED_BLOCKS}. Server
     * thread, as the rest of the command's parsing.
     */
    static List<String> linkedBlockIds(List<ThingFilter> items) {
        if (items.isEmpty()) return List.of();
        Set<String> linked = new LinkedHashSet<>();
        try {
            for (Block block : BuiltInRegistries.BLOCK) {
                ResourceLocation blockKey = BuiltInRegistries.BLOCK.getKey(block);
                ResourceLocation itemKey = itemKeyOf(block);
                if (itemKey == null || itemKey.equals(blockKey)) continue;
                String blockId = blockKey.toString();
                if (!matchesAny(items, itemKey.toString()) || matchesAny(items, blockId)) continue;
                if (linked.size() >= MAX_LINKED_BLOCKS) return null;
                linked.add(blockId);
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // No game registries (unit tests): the same ID still matches.
            return List.of();
        }
        return List.copyOf(linked);
    }

    private static boolean matchesAny(List<ThingFilter> items, String id) {
        for (ThingFilter value : items) {
            if (LookupThings.matchesId(value, id)) return true;
        }
        return false;
    }

    /** The key of the block's item; null for a block without one, or whose mod fails to say. */
    private static ResourceLocation itemKeyOf(Block block) {
        try {
            Item item = block.asItem();
            return item == null || item == Items.AIR ? null : BuiltInRegistries.ITEM.getKey(item);
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }
}
