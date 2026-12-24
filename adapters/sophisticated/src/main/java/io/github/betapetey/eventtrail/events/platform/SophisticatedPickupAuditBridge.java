package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.p3pp3rf1y.sophisticatedbackpacks.util.PlayerInventoryProvider;
import net.p3pp3rf1y.sophisticatedcore.init.ModCoreDataComponents;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Ground items a player's own backpack takes straight into its store. {@link GroundTakes} writes the pickup when the
 * player touches the item; the Pickup and Magnet Upgrades' own inserts are its proof that a backpack the toucher carries
 * or wears got the items, and name the upgrade and the backpack in its detail. The Magnet Upgrade's pull from a distance
 * is no touch, so its one insert opens the window here. A placed backpack's magnet runs with no player and writes nothing
 * (Owner, 11-14).
 *
 * <p>Every entry runs inside {@code HookGuard}, which reports a failure here and keeps the mod's own result.</p>
 */
public final class SophisticatedPickupAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    /** The names under which the mod registers the places where it looks for a player's backpacks. */
    private static final List<String> PLACES = List.of("main", "offhand", "armor", "curios", "accessories");
    /** The backpack whose store the running upgrade inserts into. */
    private static final ThreadLocal<ItemStack> BACKPACK = new ThreadLocal<>();

    private SophisticatedPickupAuditBridge() {
    }

    /** Around one upgrade's insert of a stack; a simulated one moves nothing. */
    public static ItemStack insert(ItemStack upgrade, ItemStack offered, boolean simulate, Supplier<ItemStack> original) {
        if (simulate) return original.get();
        ItemStack before = offered.copy();
        BACKPACK.remove();
        try {
            ItemStack remainder = original.get();
            ItemStack backpack = BACKPACK.get();
            GroundTakes.name(before, means(upgrade), before.getCount() - remainder.getCount(),
                    toucher -> carries(toucher, backpack));
            return remainder;
        } finally {
            BACKPACK.remove();
        }
    }

    /** Around the Magnet Upgrade's one insert of a ground item. The mod passes no player for a placed backpack. */
    public static boolean pull(ItemEntity entity, Player picker, ItemStack upgrade, BooleanSupplier original) {
        BACKPACK.remove();
        try {
            return GroundTakes.pull(entity, picker, () -> means(upgrade), original);
        } finally {
            BACKPACK.remove();
        }
    }

    /** The backpack whose store the running upgrade is about to insert into. */
    public static void store(ItemStack backpack) {
        BACKPACK.set(backpack);
    }

    /**
     * Whether this backpack lies in one of the player's slots where the mod looks for backpacks, worn ones of other mods
     * included. The mod's own walk over them, {@code runOnBackpacks}, returns nothing in 3.25 and a boolean since 3.26, so
     * one compiled call can't serve both; the places it walks are read here one by one, with calls that both have. A
     * failure costs this one proof and never the hook.
     */
    private static boolean carries(Player player, ItemStack backpack) {
        if (backpack == null || backpack.isEmpty()) return false;
        try {
            for (String name : PLACES) {
                var place = PlayerInventoryProvider.get().getPlayerInventoryHandler(name).orElse(null);
                if (place == null) continue;
                for (String identifier : place.getIdentifiers(player)) {
                    for (int slot = 0; slot < place.getSlotCount(player, identifier); slot++) {
                        if (sameBackpack(place.getStackInSlot(player, identifier, slot), backpack)) return true;
                    }
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            FAILURES.acquire().ifPresent(emission -> LOGGER.error(
                    "Could not check whose backpack took a ground item ({}); suppressed {} similar failure(s)",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        }
        return false;
    }

    private static boolean sameBackpack(ItemStack carried, ItemStack backpack) {
        if (carried == backpack) return true;
        UUID store = backpack.get(ModCoreDataComponents.STORAGE_UUID);
        return store != null && store.equals(carried.get(ModCoreDataComponents.STORAGE_UUID));
    }

    private static String means(ItemStack upgrade) {
        ItemStack backpack = BACKPACK.get();
        // Core's default storage names no item: the upgrade is known then, but not the place.
        return " via " + GroundTakes.named(upgrade) + (backpack == null || backpack.isEmpty()
                ? GroundTakes.PLACE_NOT_KNOWN : " into " + GroundTakes.named(backpack));
    }
}
