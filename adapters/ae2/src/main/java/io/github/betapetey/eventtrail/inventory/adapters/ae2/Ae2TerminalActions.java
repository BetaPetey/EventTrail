package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import appeng.helpers.InventoryAction;
import appeng.menu.me.common.MEStorageMenu;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;

/**
 * The actions of an AE2 terminal that come in AE2's own packets: a crafted result, a whole row of cells moved at once, the
 * button that clears the crafting cells into the bag, and the recipe transfer. Each is one action of the tracker, which
 * compares the terminal's cells and the player's items before and after ({@link Ae2MenuAdapter#ownCells}).
 */
public final class Ae2TerminalActions {
    private static final ThreadLocal<Action> OPEN = new ThreadLocal<>();

    private Ae2TerminalActions() {
    }

    /** Around AE2's handling of one slot action; only the crafting result's four actions name their slot. */
    public static void slot(HookGuard.Original<?> once, Object menu, Player player, InventoryAction action, int slot) {
        ClickType click = switch (action) {
            case CRAFT_ITEM -> ClickType.PICKUP;
            case CRAFT_STACK, CRAFT_SHIFT, CRAFT_ALL -> ClickType.QUICK_MOVE; // can craft more than once
            default -> null;
        };
        run(once, menu, player, click == null ? -1 : slot, click);
    }

    /** Around one of the terminal's buttons. */
    public static void button(HookGuard.Original<?> once, Object menu, Player player) {
        run(once, menu, player, -1, null);
    }

    /** AE2 opens another screen inside the running action, so that action's moves are settled first. */
    public static void beforeOtherScreen() {
        Action action = OPEN.get();
        if (action != null) action.finish();
    }

    private static void run(HookGuard.Original<?> once, Object screen, Player actor, int slot, ClickType click) {
        if (!(screen instanceof MEStorageMenu menu) || !(actor instanceof ServerPlayer player)) {
            once.call();
            return;
        }
        Action outer = OPEN.get();
        Action action = new Action(player, menu,
                UniversalContainerTracker.beforeAuthoritativeMenuAction(player, menu, slot, click));
        OPEN.set(action);
        try {
            once.call();
        } catch (Throwable failure) {
            restore(outer);
            action.fail();
            throw failure;
        }
        restore(outer);
        action.finish();
    }

    private static void restore(Action outer) {
        if (outer == null) OPEN.remove();
        else OPEN.set(outer);
    }

    /** One open action, ended once. */
    private static final class Action {
        private final ServerPlayer player;
        private final MEStorageMenu menu;
        private UniversalContainerTracker.ActionToken token;

        private Action(ServerPlayer player, MEStorageMenu menu, UniversalContainerTracker.ActionToken token) {
            this.player = player;
            this.menu = menu;
            this.token = token;
        }

        private void finish() {
            var open = token;
            token = null;
            if (open != null) UniversalContainerTracker.afterSuccessfulMenuAction(player, menu, open);
        }

        private void fail() {
            var open = token;
            token = null;
            if (open != null) UniversalContainerTracker.menuActionFailed(open);
        }
    }
}
