package io.github.betapetey.eventtrail.inventory.spi;

import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** A deterministic owner/provider for one family of inventory menus. */
public interface MenuTransactionAdapter {
    String adapterId();

    boolean exact();

    AdapterMatch match(MenuAdapterContext context);

    ObservationStrategy observationStrategy();

    /**
     * True only for an exact adapter that proves its real device slots directly
     * from the menu's bounded handlers rather than a vanilla Container.
     */
    default boolean usesHandlerBackedView() {
        return false;
    }

    /** Complete owner-derived handler cells/roles, revalidated before and after capture. */
    default Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        return Optional.empty();
    }

    /** Exact concrete storage whose access does not require a preceding block click. */
    default boolean usesIndependentBackingTarget() { return false; }

    /** Explicit channel producer; the core separately admits only the exact Ender Storage class. */
    default boolean usesSharedChannelBacking() { return false; }

    /** Opts into a retained native backing guard for OPEN/CLOSE, including access-only recording. */
    default boolean usesCapturedAccessAuthority() { return false; }

    default Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return Optional.empty();
    }

    /**
     * The close guard of an access-point target ({@link MenuAccessTarget#accessPoint()}): true while the terminal block,
     * part or carried item that was opened is still that same object. It is captured once at open, by an exact
     * operation-authoritative adapter, and needs no {@link #usesCapturedAccessAuthority()}. The tracker composes it with
     * the run generation, the adapter's run-time switch, the exact session and (for a terminal) the stationary-frame
     * check; an access-point target with no guard, or a guard false at open, writes no row.
     */
    default Optional<BooleanSupplier> captureAccessPointGuard(MenuAdapterContext context) {
        return Optional.empty();
    }

    /** Action-local conflict witness; shared custody requires one before any inventory read. */
    default Optional<BooleanSupplier> captureActionGuard(MenuAdapterContext context) {
        return Optional.empty();
    }

    /**
     * Captures native evidence of a single item changing components as it moves into or out of STORAGE.
     * The witness is called after custody capture only when ordinary correlation failed.
     */
    default Optional<Supplier<Optional<StackTransition>>> captureStackTransition(
            MenuAdapterContext context, int clickedSlot, ClickType clickType) {
        return Optional.empty();
    }

    /**
     * The player's own inventory slot of a carried container whose cells this screen also shows beside the machine, or
     * -1. What it holds in its CONTAINER component is then counted as the player's, not as part of that one item.
     */
    default int shownPlayerContainerSlot(MenuAdapterContext context) { return -1; }

    /** What the machine's cells hold besides items (fluids), summed per kind under the mod's own keys. */
    default Map<Object, Long> heldFluids(MenuAdapterContext context) { return Map.of(); }

    /** What one carried container holds, under the keys of {@link #heldFluids}, as the mod reads it to pour. */
    default Map<Object, Long> containedFluids(ItemStack container) { return Map.of(); }

    /**
     * The real cells an exact screen keeps beside its item list, such as a terminal's crafting cells: no filter, preview
     * or result cell. {@code keeper} is the player's own item that the cells are part of, as it lies in their inventory now
     * (empty when it is not there any more), or null for the cells of a block. {@code silent} when the storage behind the
     * list does not report what the screen's buttons move between it and the cells.
     */
    record OwnCells(List<Cell> cells, ItemStack keeper, boolean silent) {
        public OwnCells(List<Cell> cells, ItemStack keeper) {
            this(cells, keeper, false);
        }

        /** One cell, known by its store and index; {@code reader} gives what lies in it now. */
        public record Cell(Object store, int index, Supplier<ItemStack> reader) {
            public static Cell of(Container store, int index) {
                return new Cell(store, index, () -> store.getItem(index));
            }

            public ItemStack read() { return reader.get(); }
        }

        public OwnCells {
            cells = List.copyOf(cells);
        }

        public boolean sameAs(OwnCells other) {
            if (keeper != other.keeper || cells.size() != other.cells.size()) return false;
            for (int cell = 0; cell < cells.size(); cell++) {
                Cell mine = cells.get(cell);
                Cell theirs = other.cells.get(cell);
                if (mine.store != theirs.store || mine.index != theirs.index) return false;
            }
            return true;
        }
    }

    /**
     * The cells of an exact screen whose moves its storage operations do not report. The tracker compares them, and what
     * the player holds, before and after each action; a row is written for the player's own gains and losses only.
     *
     * <p>A physical screen names here the proven cells beside the block's own store in which the mod changes an item as
     * it is laid down. They are compared by kind of item, never by exact item.</p>
     */
    default Optional<OwnCells> ownCells(MenuAdapterContext context) { return Optional.empty(); }

    /** What lies now in cells that only this open screen has, and that the mod gives the player when it closes. */
    default List<ItemStack> handedBackOnClose(MenuAdapterContext context) { return List.of(); }

    /**
     * A copy of the item whose own data the screen's filters are written into, as it would be without any filter; empty
     * for every other screen, and while no such item lies there.
     */
    default Optional<ItemStack> withoutFilters(MenuAdapterContext context) { return Optional.empty(); }

    enum PreviousCustody { DEVICE, PLAYER, CURSOR }

    /** The two exact identities of one item, before native custody changed and at receipt. */
    record StackTransition(PreviousCustody source, InventoryItemIdentity previous, InventoryItemIdentity received) {}

    /** Exact entity/member producer; never a generic entity-container admission. */
    default boolean usesMovingBackingTarget() { return false; }

    /** Original live backing plus native motion epoch, retained only by an OPEN session. */
    default Optional<BooleanSupplier> captureMovingAccessGuard(MenuAdapterContext context) {
        return Optional.empty();
    }

    /** Item/placed context from the active menu's authoritative host; refreshed per action. */
    default Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return Optional.empty();
    }

    /**
     * Resolves the physical block actually owned by an exact handler-backed
     * menu. EventTrail compares this with the consumed interaction target so a
     * stale nearby click can never supply audit attribution. An adapter that
     * needs the clicked member of a compound must bind the scoped block use in
     * the context to the native open. Its backing description must then
     * continue to prove that member and every physical cell.
     */
    default Optional<MenuPhysicalBlockTarget> resolvePhysicalBlockTarget(
            MenuAdapterContext context) {
        return Optional.empty();
    }

    /** Entity exposed by a current, exact owner menu. Empty for other physical routes. */
    default Optional<Entity> resolvePhysicalEntity(MenuAdapterContext context) {
        return Optional.empty();
    }

    enum EntityMenuOpening { NONE, INTERACTION, SWITCH }

    /** Identifies the exact server-side caller of an admitted entity menu's open. */
    default EntityMenuOpening physicalEntityOpening(MenuAdapterContext context) {
        return EntityMenuOpening.NONE;
    }

    /** Pins the menu's own inputs before a repair result click and checks their native committed state afterwards. */
    default Optional<BooleanSupplier> captureRepairResult(MenuAdapterContext context, int slotIndex, Slot slot) {
        return Optional.empty();
    }

    /**
     * SOPH-LABELS: the adapter's own name, under the one name rule, for the physical container it resolved with
     * {@link #resolvePhysicalBlockTarget}. Asked only once the open has admitted that block. Empty (the default)
     * keeps EventTrail's own label. Must never throw; a failure here never skips the open or switches the adapter off
     * (the guard does not count it as an adapter failure), and the row is recorded with the block's own name.
     */
    default Optional<String> physicalContainerLabel(MenuAdapterContext context) {
        return Optional.empty();
    }

    /**
     * Resolves the access point for one exact, operation-authoritative virtual
     * storage session. Mobile targets are resolved again at action start.
     */
    default Optional<ContainerTarget> resolveAuthoritativeTarget(
            MenuAdapterContext context) {
        return Optional.empty();
    }

    /**
     * Resolves durable, privacy-safe target evidence for an access session.
     *
     * <p>This contract is intentionally stricter than
     * {@link #resolveAuthoritativeTarget(MenuAdapterContext)}. Short-lived
     * player/menu correlation may prove a committed transaction, but must not
     * be promoted into public OPEN/CLOSE backing identity.</p>
     *
     * <p>Two kinds of evidence are allowed: durable backing identity, or an
     * access point, the exact block, part or carried item the player opened
     * ({@link MenuAccessTarget#accessPoint()}). An access-point row names that
     * access point and claims nothing about the storage behind it; it needs
     * {@link #captureAccessPointGuard(MenuAdapterContext)}.</p>
     */
    default Optional<MenuAccessTarget> resolveContainerAccessTarget(
            MenuAdapterContext context) {
        return Optional.empty();
    }

    /** Classifies a menu slot; unknown custom slots deliberately fail closed. */
    default InventorySlotRole classifySlot(
            MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return InventorySlotRole.UNKNOWN;
    }

    /**
     * GF-WORLDGRID (the Owner, Q-P2-WORLDGRID, 2026-11-15): true only for the result slot of a crafting grid whose
     * ingredients the session's block keeps in the world (saved in the block, not in the menu). A take from it that
     * used up grid ingredients is one withdrawal of the crafted item from that block, of what reached the crafter;
     * the ingredients write nothing. Asked only for a slot this adapter classifies CRAFTING_OUTPUT. Default false:
     * adapters opt in per exact slot. Declare the result cell outside the device capture (CRAFTING_OUTPUT with no
     * access, as BumblezoneMenuAdapter does): the craft gets its row either way (the Owner, 2026-12-03), but with a
     * tracked result cell a grid deposit or take that changes the shown result gets today's refusal and a recording
     * gap. A take the tracker cannot read as a craft gets today's refusal (normally a recording gap).
     *
     * <p>An exact adapter with {@link #ownCells} is asked for the slot an action took from, without
     * {@link #classifySlot}.</p>
     */
    default boolean isWorldGridCraftOutput(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return false;
    }

    /**
     * Supplies an exact backing reader when a custom menu slot is neither a
     * normal Container slot nor NeoForge SlotItemHandler.
     */
    default Optional<MenuSlotAccess> resolveSlotAccess(
            MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return Optional.empty();
    }

    /**
     * Supplies separately synchronized slots that the exact adapter has proven
     * represent real custody. The default is empty because blindly discovering
     * mod-owned virtual slots can confuse filters or configuration cells with
     * items the player actually moved.
     */
    default List<MenuObservedSlot> additionalObservedSlots(MenuAdapterContext context) {
        return List.of();
    }
}
