package io.github.betapetey.eventtrail.inventory.adapters.createaddition;

import io.github.betapetey.eventtrail.inventory.core.DirectStoreReader;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.RollingMill;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.Store;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Reads the two owned stores used by the Rolling Mill's native player return. */
public final class CreateAdditionRollingMillReader implements DirectStoreReader {
    private static final ResourceLocation MILL_ID = ResourceLocation.fromNamespaceAndPath("createaddition", "rolling_mill");
    private static final String MILL = "com.mrh0.createaddition.blocks.rolling_mill.RollingMillBlock";
    private static final String HOLDER = MILL + "Entity";

    @Override
    public Store read(Level level, BlockPos position, BlockState state, BlockEntity holder) {
        if (level == null || position == null || state == null || holder == null || level.isClientSide()
                || !MILL_ID.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()))
                || !MILL.equals(state.getBlock().getClass().getName())
                || !HOLDER.equals(holder.getClass().getName()) || holder.getLevel() != level
                || !position.equals(holder.getBlockPos()) || holder.isRemoved()) return null;

        try {
            return readOwnedHandlers(position, holder);
        } catch (ReflectiveOperationException unreadable) {
            throw new IllegalStateException("Cannot read the Rolling Mill's owned handlers", unreadable);
        }
    }

    private static Store readOwnedHandlers(BlockPos position, BlockEntity holder) throws ReflectiveOperationException {
        var type = holder.getClass();
        var inputField = type.getDeclaredField("inputInv");
        var outputField = type.getDeclaredField("outputInv");
        if (inputField.getType() != ItemStackHandler.class || outputField.getType() != ItemStackHandler.class) return null;
        Object input = inputField.get(holder);
        Object output = outputField.get(holder);
        if (input == null || output == null || input == output
                || input.getClass() != ItemStackHandler.class || output.getClass() != ItemStackHandler.class) return null;
        var inputHandler = (ItemStackHandler) input;
        var outputHandler = (ItemStackHandler) output;
        if (inputHandler.getSlots() != 1 || outputHandler.getSlots() != 9) return null;

        List<ItemStack> cells = new ArrayList<>(10);
        cells.add(inputHandler.getStackInSlot(0));
        for (int slot = 0; slot < outputHandler.getSlots(); slot++) cells.add(outputHandler.getStackInSlot(slot));
        if (cells.stream().anyMatch(stack -> stack == null
                || !stack.isEmpty() && stack.getCount() > stack.getMaxStackSize())) return null;
        return new Store(position, holder, cells, Set.of(), Set.of(), null,
                new RollingMill(inputHandler, outputHandler, cells));
    }
}
