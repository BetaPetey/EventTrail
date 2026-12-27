package io.github.betapetey.eventtrail.inventory.adapters.storageracks;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

/** Proof of the live controller owned by this Insert menu. */
record StorageRacksBinding(ServerPlayer player, AbstractContainerMenu menu, IItemHandler handler,
                           BlockEntity controller, ServerLevel level, BlockPos position) {
    private static final String INSERT_MENU = "com.ldtteam.storageracks.inv.InsertContainer";
    private static final String INVENTORY_CLASS =
            "com.ldtteam.storageracks.tileentities.TileEntityController$ControllerInventory";
    private static final String CONTROLLER_CLASS = "com.ldtteam.storageracks.tileentities.TileEntityController";
    private static final String INVENTORY_DESCRIPTOR = "Lnet/neoforged/neoforge/items/IItemHandler;";
    private static final String CONTROLLER_DESCRIPTOR = "Lcom/ldtteam/storageracks/tileentities/TileEntityController;";
    private static final String BACKING_NAMESPACE = "storageracks:1.13-1.21.1:controller:";
    static final int INSERT_SLOTS = 5;
    static final int MENU_SLOTS = 41;

    static boolean isInsertMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(INSERT_MENU);
    }

    static boolean isInsertMenuFamily(AbstractContainerMenu menu) {
        for (Class<?> type = menu.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(INSERT_MENU)) return true;
        }
        return false;
    }

    static boolean isControllerInventory(Object handler) {
        return handler != null && handler.getClass().getName().equals(INVENTORY_CLASS);
    }

    static StorageRacksBinding bind(MenuAdapterContext context) {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (!StorageRacksOperations.human(player) || player.containerMenu != menu || !isInsertMenu(menu)
                || !AdapterFailSafe.active(AdapterKey.STORAGE_RACKS) || menu.slots.size() != MENU_SLOTS) return null;

        IItemHandler handler = null;
        for (int i = 0; i < INSERT_SLOTS; i++) {
            Slot slot = menu.getSlot(i);
            if (!isInsertSlot(i, slot)) return null;
            IItemHandler slotHandler = ((SlotItemHandler) slot).getItemHandler();
            if (i == 0) {
                handler = slotHandler;
                if (handler == null || handler.getSlots() != INSERT_SLOTS) return null;
            } else if (slotHandler != handler) {
                return null;
            }
        }
        Inventory playerInventory = player.getInventory();
        for (int i = INSERT_SLOTS; i < MENU_SLOTS; i++) {
            if (!isPlayerSlot(playerInventory, i, menu.getSlot(i))) return null;
        }
        if (!isControllerInventory(handler) || member(menu, "inventory", INVENTORY_DESCRIPTOR) != handler) return null;

        // The handler's outer instance owns the racks. Capability lookups can return new handlers.
        Object owner = member(handler, "this$0", CONTROLLER_DESCRIPTOR);
        if (!(owner instanceof BlockEntity controller) || !controller.getClass().getName().equals(CONTROLLER_CLASS)
                || controller.isRemoved() || controller.getLevel() != player.serverLevel()) return null;
        ServerLevel level = player.serverLevel();
        BlockPos position = controller.getBlockPos().immutable();
        if (!level.hasChunkAt(position) || level.getBlockEntity(position) != controller || !stationary(level, position)) return null;
        return new StorageRacksBinding(player, menu, handler, controller, level, position);
    }

    static boolean isInsertSlot(int index, Slot slot) {
        return index >= 0 && index < INSERT_SLOTS && slot != null && slot.index == index
                && slot.getClass() == SlotItemHandler.class && ((SlotItemHandler) slot).getSlotIndex() == index;
    }

    static boolean isPlayerSlot(Inventory inventory, int index, Slot slot) {
        return index >= INSERT_SLOTS && index < MENU_SLOTS && slot != null && slot.index == index
                && slot.getClass() == Slot.class && slot.container == inventory
                && slot.getContainerSlot() == (index < 32 ? index + 4 : index - 32);
    }

    private static boolean stationary(ServerLevel level, BlockPos position) {
        return AuditBlockLocations.capture(level, position)
                .filter(frame -> !frame.moving() && frame.isCurrent())
                .flatMap(AuditBlockLocations.Frame::currentLocation)
                .filter(location -> location.position().equals(position)).isPresent();
    }

    boolean current() {
        StorageRacksBinding fresh = bind(new MenuAdapterContext(menu, player, false));
        return fresh != null && fresh.controller == controller && fresh.level == level && fresh.position.equals(position);
    }

    ContainerTarget target() {
        String dimension = level.dimension().location().toString();
        String backingKey = BACKING_NAMESPACE + dimension + ":" + position.getX() + ":" + position.getY() + ":" + position.getZ();
        return new ContainerTarget(dimension, position.getX(), position.getY(), position.getZ(),
                "Storage Racks Controller", AccessKind.WIRED_NETWORK, BackingContextKind.NETWORK, backingKey);
    }

    String targetId() {
        return BuiltInRegistries.BLOCK.getKey(controller.getBlockState().getBlock()).toString();
    }

    private static Object member(Object instance, String name, String descriptor) {
        Class<?> owner = instance.getClass();
        try {
            var field = owner.getDeclaredField(name);
            if (Modifier.isStatic(field.getModifiers()) || !field.getType().descriptorString().equals(descriptor)) {
                throw new NoSuchFieldException(name + " " + descriptor);
            }
            field.setAccessible(true);
            return field.get(instance);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException | SecurityException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, descriptor, failure);
        }
    }
}
