package io.github.betapetey.eventtrail.events.parts;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Names the three block-state pieces and builds their one-item snapshots. */
public final class CobbleFurniesPartSlots {
    static final String POT = "pot";
    static final String TOP = "top";
    static final String GLASS = "glass";
    private static final Pattern SLOT = Pattern.compile("[a-z0-9_:./-]{1,64}");

    private CobbleFurniesPartSlots() {
    }

    static String concreteBlockPath(String dyeName) {
        return dyeName + "_concrete";
    }

    static Item concreteItem(String dyeName) {
        ResourceLocation id = ResourceLocation.tryParse("minecraft:" + concreteBlockPath(dyeName));
        return id == null ? Items.AIR : BuiltInRegistries.BLOCK.get(id).asItem();
    }

    static boolean validSlot(String key) {
        return key != null && SLOT.matcher(key).matches();
    }

    static boolean validPieceId(String id) {
        return id != null && id.length() <= PartReader.Piece.MAX_PIECE_ID_CHARS;
    }

    static List<PartReader.Piece> pieces(
            boolean hasPot, Item potItem, boolean hasConcrete, Item concreteItem, boolean hasGlass) {
        List<PartReader.Piece> pieces = new ArrayList<>(3);
        if (hasPot) pieces.add(piece(POT, potItem));
        if (hasConcrete) pieces.add(piece(TOP, concreteItem));
        if (hasGlass) pieces.add(piece(GLASS, Items.GLASS_PANE));
        return List.copyOf(pieces);
    }

    private static PartReader.Piece piece(String slot, Item item) {
        if (item != null && item != Items.AIR) {
            String id = BuiltInRegistries.ITEM.getResourceKey(item)
                    .map(key -> key.location().toString()).orElse(null);
            if (validPieceId(id)) return new PartReader.Piece(slot, id, new ItemStack(item));
        }
        return new PartReader.Piece(slot, "unknown", ItemStack.EMPTY);
    }
}
