package io.github.betapetey.eventtrail.events.parts;

import appeng.api.parts.IPartHost;
import appeng.api.upgrades.IUpgradeInventory;
import appeng.parts.AEBasePart;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Upgrade cards a player puts into an AE2 machine or cable part by sneaking and clicking it with them. AE2's
 * {@code UpgradeCardItem.onItemUseFirst} offers the whole held stack to the machine's card slots in one call, and puts
 * what did not fit back into the hand. The card slots before and after that call give the row, so it has the number of
 * cards that stayed in the machine, whatever came back and in either game mode.
 *
 * <p>The row goes into the click's one report, as the other AE2 moves here do, so the bridge writes it at the clicked
 * block when the click ends and a command in the click leaves one count and no row. A machine's click is counted, never
 * credited.</p>
 */
public final class Ae2UpgradeCardMoves {
    private Ae2UpgradeCardMoves() {
    }

    /** Around the click's one call that puts the held cards into {@code cards}. */
    public static void addCards(AdapterKey key, String site, HookGuard.Original<?> once, IUpgradeInventory cards,
                                UseOnContext context) {
        run(key, site, once::call, () -> Ae2InPlaceMoves.slots(cards), context.getLevel(), context.getClickedPos(),
                context.getPlayer(), () -> clickedPart(context));
    }

    static void run(AdapterKey key, String site, Runnable add, Supplier<List<ItemStack>> cards, Level level,
                    BlockPos position, Player player, Supplier<String> label) {
        if (!(level instanceof ServerLevel serverLevel) || !serverLevel.getServer().isSameThread() || position == null) {
            add.run();
            return;
        }
        ServerPlayer live = player instanceof ServerPlayer user && PartRemovalAuditBridge.liveActor(user) ? user : null;
        PartRemovalAuditBridge.InPlaceFrame frame =
                live == null ? null : PartRemovalAuditBridge.inPlaceFrame(live, position);
        Map<InventoryItemIdentity, Long> before = InPlaceMoveAudit.totals(cards.get());
        add.run();
        Map<InventoryItemIdentity, Long> change =
                InPlaceMoveAudit.change(before, InPlaceMoveAudit.totals(cards.get()));
        if (change.isEmpty()) return;
        // One kind of card went in, and nothing came out: anything else is not this click's move.
        InPlaceMoveAudit.afterCall(key, site, true, false, false, live != null, true, frame,
                hand -> false, () -> InPlaceMoveAudit.opposite(change),
                moved -> moved.size() == 1 && moved.values().iterator().next() < 0L,
                InventorySlotRole.REAL_UPGRADE, label.get());
    }

    /** The clicked cable part's name, found as AE2 finds the part; null for a machine, which its block names. */
    private static String clickedPart(UseOnContext context) {
        return context.getLevel().getBlockEntity(context.getClickedPos()) instanceof IPartHost host
                && host.selectPartWorld(context.getClickLocation()).part instanceof AEBasePart part
                ? Ae2InPlaceMoves.partLabel(part) : null;
    }
}
