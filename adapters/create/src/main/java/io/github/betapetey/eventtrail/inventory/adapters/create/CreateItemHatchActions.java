package io.github.betapetey.eventtrail.inventory.adapters.create;

import io.github.betapetey.eventtrail.events.platform.ReceivingStore;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.function.Supplier;

/**
 * Records what a player's click on an Item Hatch puts into the block behind it: the held stack, or while sneaking every
 * stack outside the hotbar. The hatch holds nothing itself, so the amounts are what its own insert call accepted. The
 * rows name the block that provably took all of it in, where its owner looks for it. When no single block does (a storage
 * controller, a store that voids or turns items into others), they name the hatch, the block the player used.
 */
public final class CreateItemHatchActions {
    private static final String PROVIDER = "create-item-hatch";
    private static final ThreadLocal<Use> ACTIVE = new ThreadLocal<>();

    private CreateItemHatchActions() {}

    /** Around Create's whole handling of one click on the hatch. */
    public static <R> R click(Level level, BlockPos hatch, BlockPos behind, Player player, Supplier<R> original) {
        Use outer = ACTIVE.get();
        Use use = new Use(outer == null ? CreateHandMoves.atBlock(level, hatch, player, PROVIDER) : null);
        if (use.click != null) ReceivingStore.before((ServerLevel) level, behind).ifPresent(use.click::behind);
        // A click inside another one: nothing tells whose items its inserts are, so neither gets a row.
        if (outer != null && outer.click != null) outer.click.unclear();
        ACTIVE.set(use);
        R result;
        try {
            result = original.get();
        } finally {
            if (outer == null) ACTIVE.remove(); else ACTIVE.set(outer);
        }
        if (use.click != null) use.click.write();
        return result;
    }

    /** Around the one real insert of a stack that has already left the player; the result is what did not fit. */
    public static ItemStack insert(ItemStack offered, boolean simulate, Supplier<ItemStack> original) {
        Use use = simulate ? null : ACTIVE.get();
        ItemStack given = use == null || use.click == null ? ItemStack.EMPTY : offered.copy();
        ItemStack rest = original.get();
        if (given.isEmpty()) return rest;
        int left = rest.isEmpty() ? 0 : rest.getCount();
        if (left > given.getCount() || left > 0 && !ItemStack.isSameItemSameComponents(given, rest)) {
            use.click.unclear();
        } else {
            use.click.put(given, given.getCount() - left);
        }
        return rest;
    }

    private record Use(CreateHandMoves.Click click) {}
}
