package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.decoration.bracket.BracketedBlockEntityBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;

import java.util.function.Supplier;

/**
 * Records a bracket that a click puts on a shaft, cogwheel or fluid pipe or a wrench takes off it. Create keeps it as a
 * second block look, not as an item, so the rows rest on which bracket is there before and after Create's own handling.
 * Creative writes the same rows, although the hand keeps the bracket there and one that comes off is not handed out.
 */
public final class CreateBracketActions {
    private CreateBracketActions() {}

    /** Around Create's whole use of a held bracket, or of a wrench, on one block. */
    public static InteractionResult click(UseOnContext context, Supplier<InteractionResult> original) {
        var click = CreateHandMoves.atBlock(context.getLevel(), context.getClickedPos(), context.getPlayer(),
                "create-bracket");
        if (click == null) return original.get();
        Block before = bracket(context);
        ItemStack held = context.getItemInHand().copyWithCount(1);
        InteractionResult result = original.get();
        Block after = bracket(context);
        // Refused, or the same kind turned another way: Create takes one and gives one back, so he has what he had.
        if (before == after) return result;
        if (before != null) click.take(new ItemStack(before), 1);
        if (after != null) {
            if (held.is(after.asItem())) click.put(held, 1); else click.unclear();
        }
        click.write();
        return result;
    }

    private static Block bracket(UseOnContext context) {
        var holder = BlockEntityBehaviour.get(context.getLevel(), context.getClickedPos(), BracketedBlockEntityBehaviour.TYPE);
        return holder == null || holder.getBracket() == null ? null : holder.getBracket().getBlock();
    }
}
