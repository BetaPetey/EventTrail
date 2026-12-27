package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.Map;

/**
 * The filter and upgrade cells of one side of an Ender IO conduit.
 *
 * <p>A conduit block keeps no store in a field of its own. It keeps one container per conduit in a map, and each
 * container keeps one store per side in another map. This names exactly that chain, from the block down to the store
 * and back up through the owner fields, so a store that was replaced (a conduit upgrade) or belongs to another block
 * is not accepted.</p>
 */
public final class EnderIoConduitStore {
    private static final String MENU = "com.enderio.enderio.content.conduits.menu.ConduitMenu";
    private static final String BUNDLE = "com.enderio.enderio.content.conduits.bundle.ConduitBundleBlockEntity";
    private static final String CONTAINER = BUNDLE + "$ConnectionContainer";
    static final String STORE = CONTAINER + "$ConnectionInventory";

    private EnderIoConduitStore() {}

    /** Whether {@code owner} keeps {@code value} right now as the store of one side of one of its conduits. */
    static boolean isKeptBy(Object value, Object owner) throws ReflectiveOperationException {
        if (!(value instanceof ItemStackHandler store) || owner == null) return false;
        Class<?> type = store.getClass();
        if (!type.getName().equals(STORE) || type.getSuperclass() != ItemStackHandler.class
                || !owner.getClass().getName().equals(BUNDLE)
                || !NamedMachineStores.keepsNeoForgeAccess(type)) return false;
        Object container = OwnedBackingProof.readMachineMenuField(type, "this$1", store);
        if (container == null || !container.getClass().getName().equals(CONTAINER)
                || OwnedBackingProof.readMachineMenuField(container.getClass(), "this$0", container) != owner) {
            return false;
        }
        return holds(OwnedBackingProof.readMachineMenuField(owner.getClass(), "conduitConnections", owner), container)
                && holds(OwnedBackingProof.readMachineMenuField(container.getClass(), "inventories", container), store);
    }

    /** The block that a conduit screen names as its own, or null for any other screen. It proves nothing by itself. */
    public static BlockPos screenPosition(AbstractContainerMenu menu) throws ReflectiveOperationException {
        if (menu == null || !menu.getClass().getName().equals(MENU)) return null;
        return OwnedBackingProof.readMachineMenuField(menu.getClass(), "pos", menu) instanceof BlockPos pos ? pos : null;
    }

    private static boolean holds(Object map, Object value) {
        return map instanceof Map<?, ?> kept && kept.values().stream().anyMatch(entry -> entry == value);
    }
}
