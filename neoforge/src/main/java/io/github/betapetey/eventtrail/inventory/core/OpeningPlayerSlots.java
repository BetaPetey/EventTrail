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
 * <p>Identity only, exact NeoForge classes only. The slot must be exactly
 * {@link SlotItemHandler}; its handler exactly {@link InvWrapper} or
 * {@link PlayerMainInvWrapper}; the wrapped object the very {@link Inventory}
 * the caller names. Anything else (another player's inventory, a block's
 * storage, ender-chest storage or other wrappers) provides no player-slot
 * proof. The pinned XNet Controller's McJtyLib BaseSlot is also recognized
 * over the opening inventory when it carries the Controller owner.</p>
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

    public static boolean isOpeningPlayerSlot(Slot slot, Container openingPlayerInventory) {
        if (!(slot instanceof SlotItemHandler itemSlot) || !(openingPlayerInventory instanceof Inventory)) {
            return false;
        }
        if (slot.getClass() != SlotItemHandler.class) {
            Object owner = xnetPlayerSlotOwner(slot);
            return owner != null && OwnedBackingProof.XNET_CONTROLLER.equals(owner.getClass().getName())
                    && itemSlot.getItemHandler() instanceof InvWrapper wrapper && wrapper.getClass() == InvWrapper.class
                    && wrapper.getInv() == openingPlayerInventory;
        }
        IItemHandler handler = itemSlot.getItemHandler();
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
