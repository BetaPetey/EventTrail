package io.github.betapetey.eventtrail.inventory.adapters.framedblocks;

import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.lang.StackWalker.StackFrame;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Consumer;

/** The exact server double menu. FramedBlocks remains an optional, runtime-only integration. */
public final class FramedChestMenuAdapter implements MenuTransactionAdapter {
    private static final String MENU = "xfacthd.framedblocks.common.menu.FramedStorageMenu";
    private static final String COMPOUND = "xfacthd.framedblocks.common.capability.CompoundStorageBlockItemHandler";
    private static final String NATIVE = "xfacthd.framedblocks.common.capability.StorageBlockItemStackHandler";
    private static final String CHEST = "xfacthd.framedblocks.common.blockentity.special.FramedChestBlockEntity";
    private static final String STORAGE = "xfacthd.framedblocks.common.blockentity.special.FramedStorageBlockEntity";
    private static final String BLOCK = "xfacthd.framedblocks.common.block.cube.FramedChestBlock";
    private static final int HALF_SIZE = 27;
    private static final int DOUBLE_SIZE = 2 * HALF_SIZE;
    private static final int PLAYER_SIZE = 36;
    private static final MethodType NATIVE_OPEN = MethodType.methodType(OptionalInt.class, MenuProvider.class);
    private static final MethodType NEOFORGE_OPEN = NATIVE_OPEN.appendParameterTypes(Consumer.class);
    private static final StackWalker OPEN_STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    @Override
    public String adapterId() {
        return "framedblocks-10.6.3";
    }

    @Override
    public boolean exact() {
        return true;
    }

    @Override
    public ObservationStrategy observationStrategy() {
        return ObservationStrategy.ACTION_SCOPED_PHYSICAL;
    }

    @Override
    public boolean usesHandlerBackedView() {
        return true;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        // The same menu class is used by both single stores and the client double.
        return compound(context) == null ? AdapterMatch.NO_MATCH : AdapterMatch.SUPPORTED;
    }

    @Override
    public Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(MenuAdapterContext context) {
        if (context.openingBlockUse().isEmpty() || !insideNativeOpen()) return Optional.empty();
        return pair(context) == null ? Optional.empty() : context.openingBlockUse();
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        IItemHandler compound = compound(context);
        if (compound == null || context.player() == null) return InventorySlotRole.UNKNOWN;
        return slotRole(slot, menuSlotIndex, context.player().getInventory(), compound);
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        Pair pair = pair(context);
        if (pair == null) return Optional.empty();

        var menu = context.menu();
        Inventory playerInventory = context.player().getInventory();
        if (menu.slots.size() != DOUBLE_SIZE + PLAYER_SIZE) return Optional.empty();
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(menu.slots.size());
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            InventorySlotRole role = slotRole(slot, i, playerInventory, pair.compound());
            if (role == InventorySlotRole.UNKNOWN) return Optional.empty();
            if (role == InventorySlotRole.STORAGE) {
                IItemHandler nativeHandler = i < HALF_SIZE ? pair.firstHandler() : pair.secondHandler();
                int nativeCell = i % HALF_SIZE;
                var access = new MenuSlotAccess(nativeHandler, nativeCell,
                        () -> nativeHandler.getStackInSlot(nativeCell));
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, role, Optional.of(access)));
            } else {
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, role, Optional.empty()));
            }
        }
        return Optional.of(new MenuPhysicalBacking.Description(pair.compound(),
                List.of(backing(pair.firstHandler()), backing(pair.secondHandler())), slots, true,
                List.of(pair.first(), pair.second())));
    }

    private static InventorySlotRole slotRole(Slot slot, int index, Inventory playerInventory, IItemHandler compound) {
        if (slot == null || slot.index != index || index < 0 || index >= DOUBLE_SIZE + PLAYER_SIZE) {
            return InventorySlotRole.UNKNOWN;
        }
        if (index < DOUBLE_SIZE) {
            if (slot.getClass() == SlotItemHandler.class
                    && ((SlotItemHandler) slot).getItemHandler() == compound && slot.getSlotIndex() == index) {
                return InventorySlotRole.STORAGE;
            }
        } else if (slot.getClass() == Slot.class && slot.container == playerInventory
                && slot.getSlotIndex() == (index - DOUBLE_SIZE + 9) % PLAYER_SIZE) {
            return InventorySlotRole.PLAYER;
        }
        return InventorySlotRole.UNKNOWN;
    }

    private static MenuPhysicalBacking.Backing backing(IItemHandler handler) {
        return new MenuPhysicalBacking.Backing(handler, HALF_SIZE, handler::getStackInSlot);
    }

    private static Pair pair(MenuAdapterContext context) {
        ServerPlayer player = context.player();
        var use = context.openingBlockUse().orElse(null);
        if (player == null || use == null || player.containerMenu != context.menu()) return null;
        Level level = player.level();
        if (!level.dimension().equals(use.dimension())) return null;

        IItemHandler compound = compound(context);
        if (compound == null || compound.getSlots() != DOUBLE_SIZE) return null;
        Object first = field(compound, compound.getClass(), "innerOne");
        Object second = field(compound, compound.getClass(), "innerTwo");
        if (!named(first, NATIVE) || !named(second, NATIVE) || first == second
                || !(first instanceof IItemHandler firstHandler) || !(second instanceof IItemHandler secondHandler)
                || firstHandler.getSlots() != HALF_SIZE || secondHandler.getSlots() != HALF_SIZE) return null;
        BlockEntity firstOwner = owner(firstHandler, level);
        BlockEntity secondOwner = owner(secondHandler, level);
        if (firstOwner == null || secondOwner == null || firstOwner == secondOwner
                || firstOwner.getType() != secondOwner.getType()
                || !reciprocal(level, firstOwner, secondOwner, use.position())
                || !context.menu().stillValid(player)) return null;
        return new Pair(compound, firstHandler, secondHandler, firstOwner, secondOwner);
    }

    private static BlockEntity owner(IItemHandler handler, Level level) {
        Object owner = field(handler, handler.getClass(), "be");
        if (!named(owner, CHEST) || !(owner instanceof BlockEntity block)
                || MenuPhysicalBlockTarget.fromBlockEntity(block, level, level.dimension()).isEmpty()) return null;
        Class<?> storage = block.getClass().getSuperclass();
        return STORAGE.equals(storage.getName()) && field(block, storage, "itemHandler") == handler ? block : null;
    }

    private static boolean reciprocal(Level level, BlockEntity first, BlockEntity second, BlockPos clicked) {
        BlockPos firstPos = first.getBlockPos();
        BlockPos secondPos = second.getBlockPos();
        if (!clicked.equals(firstPos) && !clicked.equals(secondPos)) return false;
        BlockState right = level.getBlockState(firstPos);
        BlockState left = level.getBlockState(secondPos);
        if (right != first.getBlockState() || left != second.getBlockState()
                || !named(right.getBlock(), BLOCK) || right.getBlock() != left.getBlock()
                || !right.hasProperty(BlockStateProperties.CHEST_TYPE) || !left.hasProperty(BlockStateProperties.CHEST_TYPE)
                || right.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.RIGHT
                || left.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.LEFT
                || !right.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                || !left.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) return false;
        Direction facing = right.getValue(BlockStateProperties.HORIZONTAL_FACING);
        return facing == left.getValue(BlockStateProperties.HORIZONTAL_FACING)
                && firstPos.relative(facing.getCounterClockWise()).equals(secondPos)
                && secondPos.relative(facing.getClockWise()).equals(firstPos);
    }

    private static IItemHandler compound(MenuAdapterContext context) {
        if (context == null || !named(context.menu(), MENU)) return null;
        Object handler = field(context.menu(), context.menu().getClass(), "itemHandler");
        return named(handler, COMPOUND) && handler instanceof IItemHandler itemHandler ? itemHandler : null;
    }

    private static boolean insideNativeOpen() {
        // The BLOCK event arms a click before the mod runs. The synchronous provider call distinguishes the
        // actual open from another handler opening a menu after that event in the same tick.
        List<StackFrame> frames = OPEN_STACK.walk(stack -> stack.dropWhile(frame ->
                !frame.getMethodName().equals("openMenu")
                        || !ServerPlayer.class.isAssignableFrom(frame.getDeclaringClass())).limit(5).toList());
        // NeoForge emits Open inside the overload that carries the extra-data writer. Accept that frame only
        // when it was reached immediately through ServerPlayer's native one-argument entry point. The walk keeps a
        // five-frame prefix of the stack, so a size of 5 means at least five frames remain, as the old size of 4
        // meant at least four; the check is a prefix check with exact adjacency. The adapter id is pinned to
        // framedblocks-10.6.3, whose open calls the one-argument form: read its open chain again when the id moves.
        int entry = frames.size() == 5
                && frames.get(0).getDeclaringClass() == ServerPlayer.class
                && frames.get(0).getMethodType().equals(NEOFORGE_OPEN)
                && frames.get(1).getDeclaringClass() == ServerPlayer.class
                && frames.get(1).getMethodName().equals("openMenu") ? 1 : 0;
        return frames.size() >= entry + 4
                && frames.get(entry).getMethodType().equals(NATIVE_OPEN)
                && method(frames.get(entry + 1), STORAGE, "open")
                && method(frames.get(entry + 2), CHEST, "open")
                && method(frames.get(entry + 3), BLOCK, "useWithoutItem");
    }

    private static boolean method(StackFrame frame, String owner, String name) {
        return owner.equals(frame.getClassName()) && name.equals(frame.getMethodName());
    }

    private static boolean named(Object object, String type) {
        return object != null && type.equals(object.getClass().getName());
    }

    private static Object field(Object target, Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Framed Chest member is unavailable: " + owner.getName() + "." + name,
                    failure);
        }
    }

    private record Pair(IItemHandler compound, IItemHandler firstHandler, IItemHandler secondHandler,
            BlockEntity first, BlockEntity second) {}
}
