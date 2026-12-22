package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.Set;

/** The exact SecurityCraft menu and slot contracts used by the owned block route. */
public final class SecurityCraftOwnedScreens {
    private static final String MOD = "net.geforcemods.securitycraft.";
    private static final String MENUS = MOD + "inventory.";
    private static final String BLOCKS = MOD + "blockentities.";
    static final String CUSTOMIZE = MENUS + "CustomizeBlockMenu";
    static final String MODULE_SLOT = CUSTOMIZE + "$CustomSlotItemHandler";
    static final String MODULE_INVENTORY = MOD + "api.IModuleInventory";
    static final String MODULE_OWNER = MOD + "api.CustomizableBlockEntity";
    static final String LASER_MENU = MENUS + "LaserBlockMenu";
    static final String TROPHY_MENU = MENUS + "TrophySystemMenu";
    static final String SINGLE_LENS_MENU = MENUS + "SingleLensMenu";
    static final String LENS_SLOT = MENUS + "LensSlot";
    static final String LENS_CONTAINER = MENUS + "LensContainer";
    static final int PLAYER_CELLS = 36;

    private static final Set<String> MODULE_SLOT_ACCESS = Set.of("getItemHandler", "getSlotIndex", "getContainerSlot",
            "getItem", "setByPlayer", "safeInsert", "safeTake", "tryRemove");

    private SecurityCraftOwnedScreens() {}

    public static boolean isScreenMenu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        return switch (menu.getClass().getName()) {
            case CUSTOMIZE, LASER_MENU, TROPHY_MENU, SINGLE_LENS_MENU -> true;
            default -> false;
        };
    }

    /** Whether this menu presents the pinned native route. Lookalike lens slots retain their ordinary roles. */
    public static boolean isNativeRoute(AbstractContainerMenu menu) {
        if (!isScreenMenu(menu)) return false;
        if (isModuleMenu(menu)) return true;
        int deviceCells = lensCells(menu);
        if (menu.slots.size() != PLAYER_CELLS + deviceCells) {
            // A native slot in a menu with an unexpected span must reach the strict shape refusal.
            return menu.slots.stream().anyMatch(SecurityCraftOwnedScreens::isNativeLensPair);
        }
        return menu.slots.subList(0, deviceCells).stream().allMatch(SecurityCraftOwnedScreens::isNativeLensPair);
    }

    private static boolean isNativeLensPair(Slot slot) {
        return slot != null && slot.getClass().getName().equals(LENS_SLOT)
                && slot.container != null && slot.container.getClass().getName().equals(LENS_CONTAINER);
    }

    static boolean isModuleMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(CUSTOMIZE);
    }

    static boolean knownModuleSlot(AbstractContainerMenu menu, Slot slot) throws ReflectiveOperationException {
        if (!isModuleMenu(menu) || !(slot instanceof SlotItemHandler itemSlot)) return false;
        Class<?> type = slot.getClass();
        if (!type.getName().equals(MODULE_SLOT) || type.getSuperclass() != SlotItemHandler.class) return false;
        for (var method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) && MODULE_SLOT_ACCESS.contains(method.getName())) return false;
        }
        if (readField(type, "this$0", slot) != menu) return false;
        int index = itemSlot.getSlotIndex();
        return readField(type, "index", slot) instanceof Integer storedIndex && storedIndex == index
                && readField(menu.getClass(), "moduleInv", menu) == itemSlot.getItemHandler();
    }

    static boolean knownModuleStore(Object value, Object owner) {
        if (value != owner || !(value instanceof BlockEntity) || !(value instanceof IItemHandlerModifiable)) {
            return false;
        }
        Class<?> type = value.getClass();
        Class<?> base = moduleBase(type);
        if (base == null) return false;
        try {
            Class<?> api = base.getMethod("getStackInSlot", int.class).getDeclaringClass();
            return api.getName().equals(MODULE_INVENTORY)
                    && type.getMethod("getInventory").getDeclaringClass() == base
                    && defaultMethod(type, api, "getStackInSlot", int.class)
                    && defaultMethod(type, api, "getSlots")
                    && defaultMethod(type, api, "getModuleInSlot", int.class)
                    && defaultMethod(type, api, "fixSlotId", int.class)
                    && defaultMethod(type, api, "enableHack")
                    && defaultMethod(type, api, "setStackInSlot", int.class, ItemStack.class)
                    && defaultMethod(type, api, "insertItem", int.class, ItemStack.class, boolean.class)
                    && defaultMethod(type, api, "extractItem", int.class, int.class, boolean.class)
                    && defaultMethod(type, api, "getSlotLimit", int.class)
                    && defaultMethod(type, api, "isItemValid", int.class, ItemStack.class);
        } catch (NoSuchMethodException absent) {
            return false;
        }
    }

    private static boolean defaultMethod(Class<?> type, Class<?> api, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        var method = type.getMethod(name, parameters);
        return method.getDeclaringClass() == api && method.isDefault();
    }

    static Object moduleContents(Object owner) throws ReflectiveOperationException {
        return readField(moduleBase(owner.getClass()), "modules", owner);
    }

    private static Class<?> moduleBase(Class<?> type) {
        for (Class<?> at = type; at != null && at != BlockEntity.class; at = at.getSuperclass()) {
            if (at.getName().equals(MODULE_OWNER)) return at;
        }
        return null;
    }

    static Optional<InventorySlotRole> role(AbstractContainerMenu menu, Slot slot) throws ReflectiveOperationException {
        if (knownModuleSlot(menu, slot)) return Optional.of(InventorySlotRole.REAL_MODULE);
        if (!isScreenMenu(menu) || isModuleMenu(menu) || slot == null
                || !slot.getClass().getName().equals(LENS_SLOT) || slot.getClass().getSuperclass() != Slot.class
                || !(slot.container instanceof SimpleContainer store)
                || !store.getClass().getName().equals(LENS_CONTAINER)
                || store.getClass().getSuperclass() != SimpleContainer.class) return Optional.empty();
        Object owner = readField(menu.getClass(), "be", menu);
        if (!(owner instanceof BlockEntity block)) return Optional.empty();
        String ownerName = block.getClass().getName();
        String lensField;
        switch (menu.getClass().getName()) {
            case LASER_MENU -> {
                if (!ownerName.equals(BLOCKS + "LaserBlockBlockEntity")) return Optional.empty();
                lensField = "lenses";
            }
            case TROPHY_MENU -> {
                if (!ownerName.equals(BLOCKS + "TrophySystemBlockEntity")) return Optional.empty();
                lensField = "lens";
            }
            case SINGLE_LENS_MENU -> {
                if (!ownerName.equals(BLOCKS + "ClaymoreBlockEntity")
                        && !ownerName.equals(BLOCKS + "SecurityCameraBlockEntity")) return Optional.empty();
                lensField = "lens";
            }
            default -> { return Optional.empty(); }
        }
        return readField(block.getClass(), lensField, block) == store
                ? Optional.of(InventorySlotRole.REAL_UPGRADE) : Optional.empty();
    }

    static boolean matchesLensOwner(AbstractContainerMenu menu, Object owner) throws ReflectiveOperationException {
        return readField(menu.getClass(), "be", menu) == owner;
    }

    static int lensCells(AbstractContainerMenu menu) {
        return menu.getClass().getName().equals(LASER_MENU) ? 6 : 1;
    }

    private static Object readField(Class<?> type, String name, Object target) throws ReflectiveOperationException {
        return OwnedBackingProof.readMachineMenuField(type, name, target);
    }
}
