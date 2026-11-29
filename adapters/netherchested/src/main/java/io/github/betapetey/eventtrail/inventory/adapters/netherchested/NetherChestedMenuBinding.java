package io.github.betapetey.eventtrail.inventory.adapters.netherchested;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.ref.WeakReference;
import java.lang.reflect.InaccessibleObjectException;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Associates each server menu with the block entity that created it. */
public final class NetherChestedMenuBinding {
    public static final String MENU_CLASS = "fuzs.netherchested.world.inventory.NetherChestMenu";
    public static final String BLOCK_ENTITY_CLASS = "fuzs.netherchested.world.level.block.entity.NetherChestBlockEntity";
    public static final String SLOT_CLASS = "fuzs.limitlesscontainers.api.limitlesscontainers.v1.MultipliedSlot";

    private static final String CONTAINER_METHOD = "getContainer";
    private static final String CONTAINER_DESCRIPTOR =
            "()Lfuzs/limitlesscontainers/api/limitlesscontainers/v1/MultipliedContainer;";
    private static final String SIZE_FIELD = "CONTAINER_SIZE";

    // Menus use identity equality. Neither end of a binding extends the lifetime of the live game object.
    private static final Map<AbstractContainerMenu, WeakReference<BlockEntity>> BINDINGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private NetherChestedMenuBinding() {
    }

    public static AbstractContainerMenu bind(BlockEntity blockEntity, Inventory inventory, AbstractContainerMenu menu) {
        try {
            if (menu != null && MENU_CLASS.equals(menu.getClass().getName())
                    && blockEntity != null && BLOCK_ENTITY_CLASS.equals(blockEntity.getClass().getName())
                    && inventory != null && inventory.player instanceof ServerPlayer) {
                BINDINGS.put(menu, new WeakReference<>(blockEntity));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(AdapterKey.NETHER_CHESTED, "adapter:NetherChestedMenuBinding.bind", failure);
        }
        return menu;
    }

    static BlockEntity boundBlockEntity(AbstractContainerMenu menu) {
        WeakReference<BlockEntity> binding = BINDINGS.get(menu);
        return binding == null ? null : binding.get();
    }

    static Container container(BlockEntity blockEntity) throws ReflectiveOperationException {
        Class<?> owner = blockEntity.getClass();
        try {
            Object result = owner.getMethod(CONTAINER_METHOD).invoke(blockEntity);
            return result instanceof Container container ? container : null;
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), CONTAINER_METHOD, CONTAINER_DESCRIPTOR, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), CONTAINER_METHOD, CONTAINER_DESCRIPTOR, failure);
        }
    }

    static int size(BlockEntity blockEntity) {
        Class<?> owner = blockEntity.getClass();
        try {
            return owner.getField(SIZE_FIELD).getInt(null);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), SIZE_FIELD, "I", failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), SIZE_FIELD, "I", failure);
        }
    }
}
