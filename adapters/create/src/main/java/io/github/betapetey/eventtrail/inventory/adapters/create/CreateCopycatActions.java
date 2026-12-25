package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.decoration.copycat.CopycatBlockEntity;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlacementAuditBridge;
import io.github.betapetey.eventtrail.events.platform.UnprovenOwner;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

import java.util.function.Supplier;

/**
 * Records the two moves of a Copycat's block that the general rule can't see, because the Copycat is not there before the
 * click or not after it: placing one takes the block in the off hand straight in, and a sneaking wrench hands the block
 * out and then breaks the Copycat. Creative writes the same rows, although no hand changes there.
 */
public final class CreateCopycatActions {
    private static final String PROVIDER = "create-copycat";

    private CreateCopycatActions() {}

    /** Around what Create does with a Copycat that was just placed. Another mod may still undo the placement. */
    public static void placed(Level level, BlockPos pos, LivingEntity placer, Runnable original) {
        // A cannon can place one for the player steering it, who did not fire it and put nothing in.
        var click = placer instanceof Player player && !UnprovenOwner.names(player)
                ? CreateHandMoves.atBlock(level, pos, player, PROVIDER) : null;
        ItemStack offered = click == null ? ItemStack.EMPTY : placer.getItemInHand(InteractionHand.OFF_HAND).copy();
        boolean bare = inside(level, pos).isEmpty();
        original.run();
        ItemStack inside = inside(level, pos);
        if (click == null || !bare || inside.isEmpty()) return;
        if (ItemStack.isSameItemSameComponents(offered, inside)) click.put(offered, 1); else click.unclear();
        NeoForgePlacementAuditBridge.afterPlacement(click::write);
    }

    /** Around a sneaking wrench. When the Copycat stays, because its break was refused, the general rule has the take. */
    public static InteractionResult dismantled(UseOnContext context, Supplier<InteractionResult> original) {
        Level level = context.getLevel();
        BlockPos pos = context.getClickedPos();
        ItemStack inside = inside(level, pos).copy();
        var click = inside.isEmpty() ? null : CreateHandMoves.atBlock(level, pos, context.getPlayer(), PROVIDER);
        if (click == null) return original.get();
        var copycat = (CopycatBlockEntity) level.getBlockEntity(pos);
        click = click.breaking();
        ItemStack itself = new ItemStack(copycat.getBlockState().getBlock());
        Inventory inventory = context.getPlayer().getInventory();
        boolean creative = context.getPlayer().isCreative();
        int had = inventory.countItem(itself.getItem());
        InteractionResult result = original.get();
        // Still in it: the block fell out when the Copycat broke, and nobody was handed anything.
        if (level.getBlockEntity(pos) != copycat && copycat.getConsumedItem().isEmpty()) {
            click.take(inside, 1);
            // A take written here keeps the general rule off this place, the Copycat's own take included. It is his when he has
            // exactly one more and room is left; without room it may have fallen, and the one more may be a gift. In creative
            // Create hands none back, so one more is always a gift.
            if (!creative && inventory.countItem(itself.getItem()) == had + 1 && (inventory.getFreeSlot() >= 0
                    || inventory.getSlotWithRemainingSpace(itself) >= 0)) click.take(itself, 1);
            click.write();
        }
        return result;
    }

    private static ItemStack inside(Level level, BlockPos pos) {
        return level.getBlockEntity(pos) instanceof CopycatBlockEntity copycat ? copycat.getConsumedItem() : ItemStack.EMPTY;
    }
}
