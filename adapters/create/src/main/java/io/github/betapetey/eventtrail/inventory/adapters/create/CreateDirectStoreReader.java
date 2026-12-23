package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.kinetics.belt.BeltBlock;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.kinetics.belt.transport.BeltInventory;
import com.simibubi.create.content.kinetics.belt.transport.ItemHandlerBeltSegment;
import com.simibubi.create.content.logistics.depot.DepotBehaviour;
import com.simibubi.create.content.logistics.depot.DepotBlock;
import com.simibubi.create.content.logistics.depot.DepotBlockEntity;
import com.simibubi.create.content.processing.basin.BasinBlock;
import com.simibubi.create.content.processing.basin.BasinBlockEntity;
import com.simibubi.create.content.processing.basin.BasinInventory;
import com.simibubi.create.foundation.item.SmartInventory;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions.CreateUse;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReader;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.NativeBacking;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.Store;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Reads the stores reached by Create's three placed hand routes. Native receipts prove the transfers. */
public final class CreateDirectStoreReader implements DirectStoreReader {
    private static final Field DEPOT_OUTPUT = field(DepotBehaviour.class, "processingOutputBuffer");
    private static final Field BELT_INVENTORY = field(BeltBlockEntity.class, "inventory");
    private static final Field HANDLER_INVENTORY = field(ItemHandlerBeltSegment.class, "beltInventory");
    private static final Field HANDLER_OFFSET = field(ItemHandlerBeltSegment.class, "offset");
    private static final Field BASIN_CAPABILITY = field(BasinBlockEntity.class, "itemCapability");

    @Override
    public Store read(Level level, BlockPos position, BlockState state, BlockEntity holder) {
        if (level == null || level.isClientSide() || position == null || state == null || holder == null
                || holder.isRemoved() || holder.getLevel() != level || !position.equals(holder.getBlockPos())
                || !level.hasChunkAt(position) || level.getBlockEntity(position) != holder
                || holder.getBlockState().getBlock() != state.getBlock()) return null;
        List<ItemStack> stacks = new ArrayList<>();
        NativeBacking backing;
        if (state.getBlock() instanceof DepotBlock && holder.getClass() == DepotBlockEntity.class) {
            var depot = ((DepotBlockEntity) holder).getBehaviour(DepotBehaviour.TYPE);
            if (depot == null || depot.blockEntity != holder) return null;
            var output = (IItemHandler) value(DEPOT_OUTPUT, depot);
            if (output == null) return null;
            backing = new NativeBacking(depot, output, null, -1);
            stacks.add(depot.getHeldItemStack());
            readSlots(output, stacks);
        } else if (state.getBlock() instanceof BeltBlock && holder.getClass() == BeltBlockEntity.class) {
            backing = belt((BeltBlockEntity) holder);
            if (backing == null) return null;
            var transported = ((BeltInventory) backing.secondary()).getStackAtOffset(backing.segment());
            if (transported != null) stacks.add(transported.stack);
        } else if (state.getBlock() instanceof BasinBlock && holder.getClass() == BasinBlockEntity.class) {
            var basin = (BasinBlockEntity) holder;
            var input = basin.getInputInventory();
            var output = basin.getOutputInventory();
            Object combined = value(BASIN_CAPABILITY, basin);
            if (!(input instanceof BasinInventory) || !(output instanceof BasinInventory)
                    || input == output || !(combined instanceof CombinedInvWrapper)) return null;
            backing = new NativeBacking(input, output, combined, -1);
            readSlots(input, stacks);
            readSlots(output, stacks);
        } else {
            return null;
        }
        return new Store(position, holder, stacks, Set.of(), Set.of(), null, backing);
    }

    private static NativeBacking belt(BeltBlockEntity segment) {
        Level level = segment.getLevel();
        BlockPos controllerPos = segment.getController();
        if (level == null || controllerPos == null || !level.hasChunkAt(controllerPos)
                || segment.index < 0 || !(level.getBlockEntity(controllerPos) instanceof BeltBlockEntity controller)
                || controller.isRemoved() || !controller.isController() || controller.getLevel() != level
                || !controller.getBlockPos().equals(controllerPos)) return null;
        // getInventory() can create the backing. Require the cached store of the live controller.
        Object inventory = value(BELT_INVENTORY, controller);
        return inventory instanceof BeltInventory
                ? new NativeBacking(controller, inventory, null, segment.index) : null;
    }

    public static boolean beltHandler(CreateUse use, IItemHandler handler) {
        return AdapterFailSafe.call(AdapterKey.CREATE, "adapter:CreateDirectStoreReader.beltHandler", () -> {
            var binding = use.backing();
            return handler.getClass() == ItemHandlerBeltSegment.class
                    && value(HANDLER_INVENTORY, handler) == binding.secondary()
                    && Integer.valueOf(binding.segment()).equals(value(HANDLER_OFFSET, handler))
                    && binding.same(belt((BeltBlockEntity) use.holder()));
        }, false);
    }

    public static boolean beltWindow(CreateUse use, BeltInventory inventory, float center, float distance) {
        return AdapterFailSafe.call(AdapterKey.CREATE, "adapter:CreateDirectStoreReader.beltWindow", () -> {
            var binding = use.backing();
            return inventory == binding.secondary() && center == binding.segment() + 0.5f && distance == 0.55f
                    && binding.same(belt((BeltBlockEntity) use.holder()));
        }, false);
    }

    public static boolean basinSlot(CreateUse use, BasinBlockEntity holder, IItemHandlerModifiable combined,
                                   int slot, ItemStack stack) {
        return AdapterFailSafe.call(AdapterKey.CREATE, "adapter:CreateDirectStoreReader.basinSlot", () -> {
            var binding = use.backing();
            if (use.holder() != holder || combined != binding.tertiary() || slot < 0
                    || !(binding.primary() instanceof SmartInventory input)
                    || !(binding.secondary() instanceof SmartInventory output)
                    || holder.getInputInventory() != input || holder.getOutputInventory() != output) return false;
            int inputSize = input.getSlots();
            if (slot < inputSize) return input.getStackInSlot(slot) == stack;
            int outputSlot = slot - inputSize;
            return outputSlot < output.getSlots() && output.getStackInSlot(outputSlot) == stack;
        }, false);
    }

    private static void readSlots(IItemHandler handler, List<ItemStack> stacks) {
        for (int slot = 0; slot < handler.getSlots(); slot++) stacks.add(handler.getStackInSlot(slot));
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(owner.getName() + "." + name, failure);
        }
    }

    private static Object value(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException(field.getName(), failure);
        }
    }
}
