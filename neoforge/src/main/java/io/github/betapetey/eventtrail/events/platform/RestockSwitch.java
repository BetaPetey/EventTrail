package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import org.apache.logging.log4j.LogManager;

import java.util.function.Predicate;

/**
 * Whether AE2 Wireless Terminals' Restock can have filled up the hand inside a player's click. The mod does that before the
 * clicked block's own use and again after it, so what the player has more of then is the ME network's, not the block's.
 *
 * <p>It only ever adds more of the very item in the clicking hand, never in creative, and a single item (a tool, a bucket of
 * water) only once that one is gone, which leaves no more of it than before. So a line about any other item stays as it is.</p>
 */
final class RestockSwitch {
    private static final String MOD = "ae2wtlib";
    private static final String HANDLER = "de.mari_023.ae2wtlib.wct.CraftingTerminalHandler";
    private static final String COMPONENTS = "de.mari_023.ae2wtlib.api.AE2wtlibComponents";

    /** How to ask whether Restock is on for a player. */
    @FunctionalInterface
    interface Question {
        boolean on(ServerPlayer player) throws ReflectiveOperationException;
    }

    /** Without the mod nothing of it is ever looked for. */
    static final Question NOT_INSTALLED = player -> false;

    /** Found once, at the first click that asks; null until then. Package-private for the tests. */
    static Question question;
    private static boolean warned;

    private RestockSwitch() {
    }

    /** The first question of every place that asks this class. */
    static boolean installed() {
        if (question == null) {
            ModList mods = ModList.get();
            if (mods == null) return false;
            question = find(mods::isLoaded);
        }
        return question != NOT_INSTALLED;
    }

    static Question find(Predicate<String> loaded) {
        return loaded.test(MOD) ? reading(RestockSwitch.class.getClassLoader()) : NOT_INSTALLED;
    }

    /**
     * Whether a line about the item in {@code held}, the clicking hand's stack as the click began, can speak of what came from
     * the ME network. {@code written}: whether the click is about to write a line about that item.
     */
    static boolean mayHaveFilled(ServerPlayer player, ItemStack held, Predicate<Item> written) {
        return installed() && !held.isEmpty() && held.getMaxStackSize() > 1 && !player.isCreative()
                && written.test(held.getItem()) && on(player);
    }

    /** A switch that can't be read counts as on: then a line may be missing, but none can be wrong. */
    private static boolean on(ServerPlayer player) {
        try {
            return question.on(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            if (!warned) {
                warned = true;
                LogManager.getLogger("eventtrail").warn("[EVENTTRAIL_RESTOCK] The Restock switch of AE2 Wireless Terminals"
                        + " could not be read ({}). Items that a player puts into or takes out of a block by hand may have no"
                        + " entry when the hand held the same item.", EventTrailDiagnostics.safeFailureSummary(unreadable));
            }
            return true;
        }
    }

    /** The mod's own reading, as in its AE2wtlibEvents.restock: the switch on the wireless crafting terminal it finds. */
    static Question reading(ClassLoader mods) {
        return player -> {
            Class<?> handlers = Class.forName(HANDLER, true, mods);
            Object handler = handlers.getMethod("getCraftingTerminalHandler", Player.class).invoke(null, player);
            ItemStack terminal = (ItemStack) handlers.getMethod("getCraftingTerminal").invoke(handler);
            Object restock = Class.forName(COMPONENTS, true, mods).getField("RESTOCK").get(null);
            return Boolean.TRUE.equals(terminal.get((DataComponentType<?>) restock));
        };
    }
}
