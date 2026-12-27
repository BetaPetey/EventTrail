package io.github.betapetey.eventtrail.events.parts;

import appeng.api.inventories.InternalInventory;
import appeng.blockentity.misc.ChargerBlockEntity;
import appeng.util.inv.AppEngInternalInventory;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * An item a player puts into an AE2 Charger, or takes out of it, with a click. AE2 writes the Charger's one slot exactly
 * once in each click: the item from the hand in {@code ChargerBlock.useItemOn}, or nothing in
 * {@code ChargerBlock.useWithoutItem}, which then drops the item in front of the block. That write is the whole move, so
 * the slot before and after it gives the row. The player's inventory is not asked: the taken item falls to the ground,
 * and whoever picks it up later has a row of their own.
 *
 * <p>The write must go to the slot of the Charger that stands there: its own inventory, which names it as its host, with
 * the same Charger, inventory and list of stacks before and after. A write to any other store leaves one count and no
 * row.</p>
 *
 * <p>The rows go into the click's one report, as the other AE2 moves here do, so the bridge writes them at the Charger
 * when the click ends and a command in the click leaves one count and no row. A machine's click is counted, never
 * credited.</p>
 */
public final class Ae2ChargerMoves {
    private Ae2ChargerMoves() {
    }

    /** Around the click's one write to the Charger's slot. */
    public static void slotWrite(AdapterKey key, String site, HookGuard.Original<?> once, InternalInventory charger,
                                 int slot, Level level, BlockPos position, Player player) {
        run(key, site, once::call, () -> charger.getStackInSlot(slot), () -> Own.store(charger, slot, level, position),
                level, position, player);
    }

    /** The Charger's own store at one moment: the block entity, its inventory and that inventory's list of stacks. */
    record Store(Object charger, Object inventory, Object stacks) {
        boolean same(Store other) {
            return other != null && charger == other.charger && inventory == other.inventory && stacks == other.stacks;
        }
    }

    /** The shared body. {@code store} gives the Charger's own store, or null when the written slot is not proven to be its. */
    static void run(AdapterKey key, String site, Runnable write, Supplier<ItemStack> slot, Supplier<Store> store,
                    Level level, BlockPos position, Player player) {
        if (!(level instanceof ServerLevel serverLevel) || !serverLevel.getServer().isSameThread() || position == null) {
            write.run();
            return;
        }
        ServerPlayer live = player instanceof ServerPlayer user && PartRemovalAuditBridge.liveActor(user) ? user : null;
        PartRemovalAuditBridge.InPlaceFrame frame =
                live == null ? null : PartRemovalAuditBridge.inPlaceFrame(live, position);
        Store own = store.get();
        Map<InventoryItemIdentity, Long> before = InPlaceMoveAudit.totals(List.of(slot.get()));
        write.run();
        Map<InventoryItemIdentity, Long> change =
                InPlaceMoveAudit.change(before, InPlaceMoveAudit.totals(List.of(slot.get())));
        // What went into the slot left the player, and what left it is the player's take.
        InPlaceMoveAudit.afterCall(key, site, !change.isEmpty(), false, false, live != null, true, frame,
                hand -> false, () -> InPlaceMoveAudit.opposite(change),
                moved -> moved.size() == 1 && own != null && own.same(store.get()), InventorySlotRole.STORAGE, null);
    }

    /** The only code here that names AE2's Charger, so the rest runs in tests without AE2. */
    private static final class Own {
        static Store store(InternalInventory written, int slot, Level level, BlockPos position) {
            if (!(level.getBlockEntity(position) instanceof ChargerBlockEntity charger) || charger.isRemoved()
                    || charger.getLevel() != level || !position.equals(charger.getBlockPos())
                    || charger.getInternalInventory() != written
                    || !(written instanceof AppEngInternalInventory own) || own.getHost() != charger) return null;
            return stacks(own) instanceof List<?> stacks
                    && stacks.get(slot) == own.getStackInSlot(slot) ? new Store(charger, own, stacks) : null;
        }

        private static Object stacks(AppEngInternalInventory inventory) {
            try {
                Field stacks = AppEngInternalInventory.class.getDeclaredField("stacks");
                stacks.setAccessible(true);
                return stacks.get(inventory);
            } catch (ReflectiveOperationException | RuntimeException unreadable) {
                return null; // not proven, so the click is counted
            }
        }
    }
}
