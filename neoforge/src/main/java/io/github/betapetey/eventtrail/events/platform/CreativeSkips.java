package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.LinkedHashMap;
import java.util.Map;

/** The inventory changes that vanilla skipped or undid for the actor of the current click. */
public final class CreativeSkips {
    private static final ThreadLocal<Watch> ACTIVE = new ThreadLocal<>();

    private CreativeSkips() {
    }

    public static Watch open(Player player) {
        Watch watch = new Watch(player, ACTIVE.get());
        ACTIVE.set(watch);
        return watch;
    }

    public static boolean watching(LivingEntity entity) {
        Watch watch = ACTIVE.get();
        return watch != null && entity != null && watch.player == entity && !CommandPresence.inCommand();
    }

    public static void skippedUse(LivingEntity entity, ItemStack stack, int count) {
        if (count > 0 && watching(entity)) note(entity, stack, -Math.min(count, stack.getCount()));
    }

    public static void restoredUse(Player player, ItemStack original, int countBefore, int countAfter) {
        if (countAfter < countBefore) note(player, original, -(countBefore - countAfter));
    }

    public static void discardedTake(Player player, ItemStack stack) {
        if (watching(player)) note(player, stack, stack.getCount());
    }

    private static void note(LivingEntity entity, ItemStack stack, int change) {
        if (change == 0 || !watching(entity)) return;
        Watch watch = ACTIVE.get();
        try {
            InventoryItemIdentity item = InventoryItemIdentity.of(stack);
            watch.changes.merge(item, (long) change, Math::addExact);
            if (watch.changes.get(item) == 0) watch.changes.remove(item);
        } catch (RuntimeException | LinkageError failure) {
            watch.failed = true;
            watch.changes.clear();
        }
    }

    /** Applies the skipped delta to observed totals or to an already computed signed change. */
    public static Map<InventoryItemIdentity, Long> apply(
            Map<InventoryItemIdentity, Long> observed, Map<InventoryItemIdentity, Long> skips) {
        if (skips.isEmpty()) return observed;
        Map<InventoryItemIdentity, Long> adjusted = new LinkedHashMap<>(observed);
        skips.forEach((item, change) -> adjusted.merge(item, change, Math::addExact));
        adjusted.values().removeIf(count -> count == 0);
        return adjusted;
    }

    /** A watch owns only the calls made while it is the current watch on its thread. */
    public static final class Watch implements AutoCloseable {
        private final Player player;
        private final Watch parent;
        private final Map<InventoryItemIdentity, Long> changes = new LinkedHashMap<>();
        private boolean failed;
        private boolean closed;

        private Watch(Player player, Watch parent) {
            this.player = player;
            this.parent = parent;
        }

        public Map<InventoryItemIdentity, Long> changes() {
            return failed ? Map.of() : Map.copyOf(changes);
        }

        @Override
        public void close() {
            closed = true;
            Watch current = ACTIVE.get();
            while (current != null && current.closed) current = current.parent;
            if (current == null) ACTIVE.remove();
            else ACTIVE.set(current);
        }
    }
}
