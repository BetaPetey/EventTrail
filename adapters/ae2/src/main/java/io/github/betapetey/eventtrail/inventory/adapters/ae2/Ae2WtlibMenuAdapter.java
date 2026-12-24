package io.github.betapetey.eventtrail.inventory.adapters.ae2;

import appeng.helpers.WirelessTerminalMenuHost;
import appeng.menu.me.common.MEStorageMenu;
import appeng.menu.me.items.PatternEncodingTermMenu;
import appeng.menu.slot.CraftingTermSlot;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.Map;
import java.util.Optional;

/**
 * Exact AE2WTLib 19.5.1 ownership for the wireless crafting and pattern encoding terminals.
 *
 * <p>The optional addon types are named by string. The crafting terminal
 * keeps its first-use compatibility probe. Encoding checks the live menu
 * and host against the corresponding AE2 types.</p>
 */
public final class Ae2WtlibMenuAdapter implements MenuTransactionAdapter {
    static final String ADAPTER_ID = "ae2wtlib-19.5.1-exact-operation";
    public static final String WET_MENU = "de.mari_023.ae2wtlib.wet.WETMenu";
    static final String WET_MENU_HOST = "de.mari_023.ae2wtlib.wet.WETMenuHost";
    static final String WET_LABEL = "Wireless Pattern Encoding Terminal";
    static final String WCT_MENU = Ae2MenuAdapter.AE2WTLIB_WCT_MENU;
    static final String WCT_MENU_HOST = "de.mari_023.ae2wtlib.wct.WCTMenuHost";
    static final String AE2_WIRELESS_HOST = "appeng.helpers.WirelessTerminalMenuHost";
    static final String LABEL = "Wireless ME Crafting Terminal";
    static final String SITE = "adapter:Ae2WtlibMenuAdapter.match";
    static final String MENU_CONCEPT = WCT_MENU + " as an AE2 MEStorageMenu";
    static final String HOST_CONCEPT = WCT_MENU_HOST + " as an AE2 WirelessTerminalMenuHost";

    /** Finds a class by name without initialising it; {@code null} when it is not present. */
    @FunctionalInterface
    interface ClassLookup {
        Class<?> find(String name) throws Exception;
    }

    @Override
    public String adapterId() {
        return ADAPTER_ID;
    }

    @Override
    public boolean exact() {
        return true;
    }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) {
            return AdapterMatch.NO_MATCH;
        }
        String menuClass = context.menu().getClass().getName();
        AdapterMatch byName = classifyMenuClassName(menuClass);
        if (WET_MENU.equals(menuClass)) {
            return context.menu() instanceof PatternEncodingTermMenu ? byName : AdapterMatch.AMBIGUOUS;
        }
        return context.menu() instanceof MEStorageMenu
                ? decide(byName, Probe.MISSING)
                : AdapterMatch.NO_MATCH;
    }

    @Override
    public ObservationStrategy observationStrategy() {
        return ObservationStrategy.AUTHORITATIVE_OPERATION;
    }

    @Override
    public Optional<ContainerTarget> resolveAuthoritativeTarget(MenuAdapterContext context) {
        if (match(context) != AdapterMatch.SUPPORTED) {
            return Optional.empty();
        }
        if (WET_MENU.equals(context.menu().getClass().getName())) {
            return hasEncodingHost(context)
                    ? Ae2MenuAdapter.resolveProvenTarget(context, WET_LABEL)
                    : Optional.empty();
        }
        return Ae2MenuAdapter.resolveProvenTarget(context, LABEL);
    }

    @Override
    public Map<Object, Long> containedFluids(ItemStack container) {
        return Ae2MenuAdapter.fluidsIn(container);
    }

    @Override
    public Optional<OwnCells> ownCells(MenuAdapterContext context) {
        return match(context) == AdapterMatch.SUPPORTED ? Ae2MenuAdapter.terminalCells((MEStorageMenu) context.menu()) : Optional.empty();
    }

    @Override
    public boolean isWorldGridCraftOutput(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return slot instanceof CraftingTermSlot && match(context) == AdapterMatch.SUPPORTED;
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(
            MenuAdapterContext context) {
        // The existing linked-access evidence belongs to the crafting terminal.
        if (match(context) != AdapterMatch.SUPPORTED
                || !WCT_MENU.equals(context.menu().getClass().getName())) {
            return Optional.empty();
        }
        return Ae2MenuAdapter.resolveProvenAccessTarget(context, LABEL);
    }

    private static boolean hasEncodingHost(MenuAdapterContext context) {
        MEStorageMenu menu = (MEStorageMenu) context.menu();
        return context.player() instanceof ServerPlayer player
                && player.containerMenu == menu
                && menu.getTarget() instanceof WirelessTerminalMenuHost<?> host
                && WET_MENU_HOST.equals(host.getClass().getName())
                && host.getPlayer() == player;
    }

    static AdapterMatch classifyMenuClassName(String menuClassName) {
        return WCT_MENU.equals(menuClassName) || WET_MENU.equals(menuClassName)
                ? AdapterMatch.SUPPORTED
                : AdapterMatch.NO_MATCH;
    }

    /**
     * With both facts found, the name decides. Otherwise AE2WTLib goes OFF
     * until restart (one warning; the call is idempotent) and its own menu is
     * still owned (AMBIGUOUS: blocked, no row, no generic fallback).
     */
    static AdapterMatch decide(AdapterMatch byName, Optional<String> missing) {
        if (missing.isEmpty()) return byName;
        AdapterFailSafe.conceptNotFound(AdapterKey.AE2WTLIB, SITE, missing.get());
        return byName == AdapterMatch.SUPPORTED ? AdapterMatch.AMBIGUOUS : AdapterMatch.NO_MATCH;
    }

    /**
     * The presence probe. It reports nothing itself; a lookup that throws counts
     * as not found (present but unusable = missing), never as found.
     */
    static Optional<String> missingConcept(ClassLookup lookup) {
        try {
            Class<?> storageMenu = lookup.find(Ae2MenuAdapter.STORAGE_MENU_BASE);
            Class<?> menu = lookup.find(WCT_MENU);
            if (storageMenu == null || menu == null || !storageMenu.isAssignableFrom(menu)) {
                return Optional.of(MENU_CONCEPT);
            }
            Class<?> wirelessHost = lookup.find(AE2_WIRELESS_HOST);
            Class<?> host = lookup.find(WCT_MENU_HOST);
            if (wirelessHost == null || host == null || !wirelessHost.isAssignableFrom(host)) {
                return Optional.of(HOST_CONCEPT);
            }
            return Optional.empty();
        } catch (Throwable failure) {
            return Optional.of(MENU_CONCEPT + " and " + HOST_CONCEPT
                    + " (the lookup failed: " + failure.getClass().getSimpleName() + ")");
        }
    }

    /** The production lookup: this class's loader, no initialisation; absent is {@code null}. */
    static Class<?> runtimeClass(String name) {
        try {
            return Class.forName(name, false, Ae2WtlibMenuAdapter.class.getClassLoader());
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    /** Computed once per JVM, at first use (class initialisation of this holder), never at start-up. */
    private static final class Probe {
        static final Optional<String> MISSING = missingConcept(Ae2WtlibMenuAdapter::runtimeClass);
    }
}
