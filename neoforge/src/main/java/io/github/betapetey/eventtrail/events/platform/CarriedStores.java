package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelAccessor;
import net.neoforged.neoforge.items.IItemHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * How many of one item the bags in a player's own slots hold, for the two mods whose bag takes a ground item with no
 * hook of ours on the way: Reliquary's Void Tear and Industrial Foregoing's Infinity Backpack. Both are read through the
 * mod's own public store, before and after a touch; what a bag gained is what the player demonstrably got.
 *
 * <p>A bag that can't be read, left the player's slots or was not there before proves nothing. A bag worn in another
 * mod's slot is not looked at.</p>
 */
final class CarriedStores {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    private static final String VOID_TEAR = "reliquary.item.VoidTearItem";
    private static final String INFINITY_BACKPACK = "com.buuz135.industrial.item.infinity.item.ItemInfinityBackpack";

    private final ServerPlayer player;
    private final ItemStack item;
    private final List<Store> stores = new ArrayList<>(0);

    private record Store(ItemStack bag, long before) {
    }

    CarriedStores(ServerPlayer player, ItemStack item) {
        this.player = player;
        this.item = item;
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack bag = inventory.getItem(slot);
            long before = count(bag);
            if (before >= 0) stores.add(new Store(bag, before));
        }
    }

    /** What each bag the player still carries has more of now, by the detail its row shows. */
    Map<String, Integer> gains() {
        Map<String, Integer> gains = new LinkedHashMap<>();
        for (Store store : stores) {
            if (!carried(store.bag)) continue;
            long gain = count(store.bag) - store.before;
            if (gain > 0) gains.merge(" into " + GroundTakes.named(store.bag), Math.toIntExact(gain), Math::addExact);
        }
        return gains;
    }

    private boolean carried(ItemStack bag) {
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot) == bag) return true;
        }
        return false;
    }

    /** How many of the item this bag holds, or -1 when it is no bag this class can read. */
    private long count(ItemStack bag) {
        if (bag.isEmpty()) return -1;
        try {
            IItemHandler store = switch (bag.getItem().getClass().getName()) {
                case VOID_TEAR -> voidTear(bag);
                case INFINITY_BACKPACK -> infinityBackpack(bag);
                default -> null;
            };
            if (store == null) return -1;
            long count = 0;
            for (int slot = 0; slot < store.getSlots(); slot++) {
                ItemStack held = store.getStackInSlot(slot);
                if (ItemStack.isSameItemSameComponents(item, held)) count += held.getCount();
            }
            return count;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            FAILURES.acquire().ifPresent(emission -> LOGGER.error(
                    "Could not read a carried bag ({}); suppressed {} similar failure(s)",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
            return -1;
        }
    }

    private static IItemHandler voidTear(ItemStack bag) throws ReflectiveOperationException {
        return (IItemHandler) bag.getItem().getClass().getMethod("createHandler", ItemStack.class)
                .invoke(bag.getItem(), bag);
    }

    /** The mod keeps the contents beside the world, under the id that the backpack carries. */
    private IItemHandler infinityBackpack(ItemStack bag) throws ReflectiveOperationException {
        ClassLoader loader = bag.getItem().getClass().getClassLoader();
        var component = (Supplier<?>) Class.forName("com.buuz135.industrial.utils.IFAttachments", true, loader)
                .getField("INFINITY_BACKPACK_ID").get(null);
        if (!(bag.get((DataComponentType<?>) component.get()) instanceof String id)) return null;
        Class<?> manager = Class.forName("com.buuz135.industrial.worlddata.BackpackDataManager", true, loader);
        Object data = manager.getMethod("getData", LevelAccessor.class).invoke(null, player.level());
        return data == null ? null : (IItemHandler) manager.getMethod("getBackpack", String.class).invoke(data, id);
    }
}
