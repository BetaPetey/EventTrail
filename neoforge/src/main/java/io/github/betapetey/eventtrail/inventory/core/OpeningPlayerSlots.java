package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerMainInvWrapper;

import java.lang.reflect.Field;
import java.util.Optional;

/**
 * Recognises a menu slot that shows the opening player's own inventory through
 * NeoForge's item-handler wrappers (Iron Furnaces builds its player rows this
 * way), so the bounded physical path treats it like a vanilla player slot.
 *
 * <p>Identity only. The ordinary route requires the exact {@link SlotItemHandler} class over an
 * exact {@link InvWrapper} or {@link PlayerMainInvWrapper} of the caller's {@link Inventory}.
 * Anything else (another player's inventory, a block's storage, ender-chest storage or other
 * wrappers) provides no player-slot proof. Two McJtyLib BaseSlot routes over the opener's exact
 * InvWrapper are also recognized: the pinned XNet Controller's, when the slot carries the
 * Controller owner, and the Machine Infuser's current menu, which checks the slot's owner field
 * and its membership in the opener's menu. The checks read owned fields and use NeoForge getters.</p>
 */
public final class OpeningPlayerSlots {
    private static final String MCJTY_BASE_SLOT = "mcjty.lib.container.BaseSlot";
    private static final ClassValue<Optional<Field>> MCJTY_OWNER = new ClassValue<>() {
        @Override protected Optional<Field> computeValue(Class<?> type) {
            try {
                Field field = type.getDeclaredField("te");
                return field.trySetAccessible() ? Optional.of(field) : Optional.empty();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return Optional.empty();
            }
        }
    };

    private OpeningPlayerSlots() {}

    /** The Infuser's player rows use BaseSlot over the opener's exact InvWrapper. */
    private static boolean isMcJtyOpeningPlayerSlot(Slot slot, Inventory openingPlayerInventory) {
        if (slot == null || openingPlayerInventory == null
                || !slot.getClass().getName().equals(MCJTY_BASE_SLOT)
                || slot.getClass().getSuperclass() != SlotItemHandler.class) return false;
        IItemHandler handler = ((SlotItemHandler) slot).getItemHandler();
        return handler != null && handler.getClass() == InvWrapper.class
                && ((InvWrapper) handler).getInv() == openingPlayerInventory;
    }

    /** The Infuser's own rows must pass this; the shared test below also accepts plain slots. */
    static boolean isCurrentInfuserPlayerSlot(Slot slot, Inventory inventory) {
        if (!isMcJtyOpeningPlayerSlot(slot, inventory) || inventory.player == null) return false;
        var menu = inventory.player.containerMenu;
        if (menu == null || slot.index < 0 || slot.index >= menu.slots.size() || menu.slots.get(slot.index) != slot) {
            return false;
        }
        try {
            Object owner = OwnedBackingProof.readMachineMenuField(slot.getClass(), "te", slot);
            return WholeMenuPhysicalTargetResolver.isMcJtyInfuserMenu(menu, owner)
                    && OwnedBackingProof.readMachineMenuField(menu.getClass(), "be", menu) == owner;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    public static boolean isOpeningPlayerSlot(Slot slot, Container openingPlayerInventory) {
        if (slot == null || !(openingPlayerInventory instanceof Inventory inventory)) return false;
        if (slot.getClass() != SlotItemHandler.class) {
            Object owner = xnetPlayerSlotOwner(slot);
            if (owner != null && OwnedBackingProof.XNET_CONTROLLER.equals(owner.getClass().getName())) {
                return ((SlotItemHandler) slot).getItemHandler() instanceof InvWrapper wrapper
                        && wrapper.getClass() == InvWrapper.class && wrapper.getInv() == openingPlayerInventory;
            }
            return isCurrentInfuserPlayerSlot(slot, inventory);
        }
        IItemHandler handler = ((SlotItemHandler) slot).getItemHandler();
        if (handler == null) return false;
        if (handler.getClass() == InvWrapper.class) {
            return ((InvWrapper) handler).getInv() == openingPlayerInventory;
        }
        if (handler.getClass() == PlayerMainInvWrapper.class) {
            return ((PlayerMainInvWrapper) handler).getInventoryPlayer() == openingPlayerInventory;
        }
        return false;
    }

    static Object xnetPlayerSlotOwner(Slot slot) {
        if (slot == null || !MCJTY_BASE_SLOT.equals(slot.getClass().getName())
                || slot.getClass().getSuperclass() != SlotItemHandler.class) return null;
        var field = MCJTY_OWNER.get(slot.getClass());
        if (field.isEmpty()) return null;
        try {
            return field.orElseThrow().get(slot);
        } catch (IllegalAccessException unavailable) {
            return null;
        }
    }
}
