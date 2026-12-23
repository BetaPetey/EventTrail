package io.github.betapetey.eventtrail.inventory.adapters.mekanism;

import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.util.function.Supplier;

/**
 * What a player moves at Mekanism's QIO Dashboard. A click on an item of the frequency is a packet of Mekanism's own; a
 * shift-click on the player's own items is an ordinary click. Both end in the same two calls, which put items into the
 * frequency or take them out, and only the ones that the player's own action makes are reported here. Within one action
 * the tracker sets off what comes back against what was taken.
 */
public final class MekanismQioActions {
    private MekanismQioActions() { }

    /** One packet of the screen: a put with the cursor, a take, or a shift-take. */
    public static void packet(IPayloadContext context, Runnable original) {
        if (!(context.player() instanceof ServerPlayer player)) {
            original.run();
            return;
        }
        AbstractContainerMenu menu = player.containerMenu;
        var token = UniversalContainerTracker.beforeAuthoritativeMenuAction(player, menu);
        try {
            original.run();
        } catch (Throwable failure) {
            UniversalContainerTracker.menuActionFailed(token);
            throw failure;
        }
        UniversalContainerTracker.afterSuccessfulMenuAction(player, menu, token);
    }

    /** The player's own items go into the frequency; it gives back what it had no room for. */
    public static void put(Player player, ItemStack stack, Supplier<ItemStack> original) {
        ItemStack offered = stack.copy();
        ItemStack left = original.get();
        moved(player, offered, TransactionDirection.DEPOSIT, offered.getCount() - left.getCount());
    }

    /** Items come out of the frequency for the player. */
    public static void take(Player player, Supplier<ItemStack> original) {
        ItemStack taken = original.get();
        moved(player, taken, TransactionDirection.WITHDRAWAL, taken.getCount());
    }

    private static void moved(Player player, ItemStack stack, TransactionDirection direction, int count) {
        if (player instanceof ServerPlayer actor) {
            UniversalContainerTracker.recordAuthoritativeTransfer(actor, stack, direction, count);
        }
    }
}
