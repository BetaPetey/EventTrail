package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.Tags;

import java.util.List;

/**
 * Create's two blocks that one click takes whole: a Toolbox is punched into the inventory, a Backtank is right-clicked
 * onto the back. When the click starts, the block itself says which item it becomes, with its name and contents. A
 * sneaking wrench at a Backtank puts it into the bag or lets it fall: that take is judged like that of any other block.
 */
final class CreateHandPickup {
    private static final String TOOLBOX = "com.simibubi.create.content.equipment.toolbox.ToolboxBlock";
    private static final String BACKTANK = "com.simibubi.create.content.equipment.armor.BacktankBlock";

    private final Inventory inventory;
    private final ItemStack item;
    /** A Toolbox; else a Backtank. */
    private final boolean punched;
    /** Alex sneaks with a wrench in hand: then Create never puts the Backtank onto the back. */
    private final boolean wrenched;
    private final long before;
    private final boolean wornBefore;

    private CreateHandPickup(ServerPlayer player, ItemStack item, boolean punched) {
        this.inventory = player.getInventory();
        this.item = item;
        this.punched = punched;
        this.wrenched = player.isShiftKeyDown() && player.isHolding(stack -> stack.is(Tags.Items.TOOLS_WRENCH));
        this.before = held();
        this.wornBefore = worn();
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
        return item.isEmpty() ? null : new CreateHandPickup(player, item, punch);
    }

    /**
     * This very item as the player has it now, or null when no more of it came in: it fell, or another took it. A Backtank
     * must have come onto the back, and by hand.
     */
    ItemStack taken() {
        return held() > before && (punched || !wrenched && worn() && !wornBefore) ? item.copyWithCount(1) : null;
    }

    /** What the block becomes: a Backtank block's own item is one that no player ever has. */
    Item kind() {
        return item.getItem();
    }

    /** Whether the punched Toolbox itself is among what fell, so one like it in the bag is not the one that stood there. */
    boolean fell(List<ItemStack> fallen) {
        return punched && (fallen == null || fallen.stream().anyMatch(stack -> ItemStack.isSameItemSameComponents(stack, item)));
    }

    private boolean worn() {
        return ItemStack.isSameItemSameComponents(inventory.armor.get(EquipmentSlot.CHEST.getIndex()), item);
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
