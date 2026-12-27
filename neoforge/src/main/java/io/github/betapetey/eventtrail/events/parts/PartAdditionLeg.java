package io.github.betapetey.eventtrail.events.parts;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Matches newly occupied slots to the player's inventory loss or a recorded free use. */
final class PartAdditionLeg {
    private PartAdditionLeg() {
    }

    static List<PartReader.Piece> appeared(List<PartReader.Piece> before, List<PartReader.Piece> after) {
        Set<String> occupied = new HashSet<>();
        for (PartReader.Piece piece : before) occupied.add(piece.slot());
        return after.stream().filter(piece -> !occupied.contains(piece.slot())).toList();
    }

    static Map<Item, Long> lossByItem(List<ItemStack> before, List<ItemStack> after) {
        Map<Item, Long> losses = new IdentityHashMap<>();
        for (ItemStack stack : before) {
            if (!stack.isEmpty()) losses.merge(stack.getItem(), (long) stack.getCount(), Long::sum);
        }
        for (ItemStack stack : after) {
            if (!stack.isEmpty()) losses.merge(stack.getItem(), -(long) stack.getCount(), Long::sum);
        }
        losses.values().removeIf(loss -> loss <= 0);
        return losses;
    }

    static List<ItemStack> plan(
            List<PartReader.Piece> before, List<PartReader.Piece> after, boolean freeUse, Item handAtOpen,
            List<ItemStack> inventoryBefore, List<ItemStack> inventoryAfter,
            Map<InventoryItemIdentity, Long> creativeSkips) {
        Map<Item, Long> losses = lossByItem(inventoryBefore, inventoryAfter);
        List<ItemStack> deposits = new ArrayList<>();
        boolean skippedHandUse = freeUse && handAtOpen != null && creativeSkips.entrySet().stream().anyMatch(
                skip -> skip.getValue() < 0 && skip.getKey().stackWithCount(1).getItem() == handAtOpen);
        boolean usedHandProof = false;
        for (PartReader.Piece piece : appeared(before, after)) {
            ItemStack stack = piece.item();
            if (stack.isEmpty()) continue;
            Item item = stack.getItem();
            long available = losses.getOrDefault(item, 0L);
            if (available > 0) {
                losses.put(item, available - 1);
            } else if (skippedHandUse && !usedHandProof && item == handAtOpen) {
                usedHandProof = true;
            } else {
                continue;
            }
            deposits.add(stack.copyWithCount(1));
        }
        return List.copyOf(deposits);
    }
}
