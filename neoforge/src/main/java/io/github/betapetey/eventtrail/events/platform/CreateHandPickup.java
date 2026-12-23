package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Create's two blocks that one click takes whole: a Toolbox is punched into the inventory, a Backtank is right-clicked
 * onto the back. When the click starts, the block itself says which item it becomes, with its name and contents.
 */
final class CreateHandPickup {
    private static final String TOOLBOX = "com.simibubi.create.content.equipment.toolbox.ToolboxBlock";
    private static final String BACKTANK = "com.simibubi.create.content.equipment.armor.BacktankBlock";

    private final Inventory inventory;
    private final ItemStack item;
    private final long before;

    private CreateHandPickup(Inventory inventory, ItemStack item) {
        this.inventory = inventory;
        this.item = item;
        this.before = held();
    }

    /** Null at every other block. */
    static CreateHandPickup begin(ServerPlayer player, BlockPos clicked, boolean punch) {
        ServerLevel level = player.serverLevel();
        if (!level.hasChunkAt(clicked)) return null;
        BlockState state = level.getBlockState(clicked);
        if (!state.getBlock().getClass().getName().equals(punch ? TOOLBOX : BACKTANK)) return null;
        BlockEntity holder = level.getBlockEntity(clicked);
        if (holder == null) return null;
        // The same call Create makes for the item it hands over. A Toolbox then adds its block entity's own data.
        ItemStack item = state.getBlock().getCloneItemStack(level, clicked, state);
        if (punch) item.applyComponents(holder.collectComponents());
        return item.isEmpty() ? null : new CreateHandPickup(player.getInventory(), item);
    }

    /** This very item as the player has it now, or null when no more of it came in: it fell, or another took it. */
    ItemStack taken() {
        return held() > before ? item.copyWithCount(1) : null;
    }

    private long held() {
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (ItemStack.isSameItemSameComponents(stack, item)) count += stack.getCount();
        }
        return count;
    }
}
