package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof.readMachineMenuField;

/**
 * The screens of Immersive Engineering's machines that are built from many blocks.
 *
 * <p>Such a machine keeps its items in one state object. Its master block holds that state, and every other block of
 * the machine only knows where the master is. A player can open the screen at any of the blocks. This names the way
 * from the clicked block to its live master, to the master's own state and to the one store in it. Every cell of the
 * screen must show that store's cell of the same number. The row belongs to the clicked block, while the store is
 * registered to the master, so two players at two blocks of one machine use the same store and keep their own rows.</p>
 *
 * <p>Read from Immersive Engineering 12.4.2-194. A machine, state, store or slot class that is not named here, or no
 * longer matches, is refused. The Assembler (its screen has pattern cells) and the Shelf are left out on purpose.</p>
 */
final class MultiblockMachineStores {
    private static final String IE = "blusunrize.immersiveengineering.";
    private static final String BLOCKS = IE + "api.multiblocks.blocks.registry.";
    private static final String MASTER = BLOCKS + "MultiblockBlockEntityMaster";
    private static final String PART = BLOCKS + "MultiblockBlockEntityDummy";
    private static final String HELPERS = IE + "common.blocks.multiblocks.blockimpl.";
    private static final String HELPER = HELPERS + "MultiblockBEHelperCommon";
    private static final String MASTER_HELPER = HELPERS + "MultiblockBEHelperMaster";
    private static final String PART_HELPER = HELPERS + "MultiblockBEHelperDummy";
    private static final String CONTEXT = HELPERS + "MultiblockContext";
    private static final String LOGIC = IE + "common.blocks.multiblocks.logic.";
    private static final String IMPROVED_BLAST_FURNACE = LOGIC + "AdvBlastFurnaceLogic$State";
    private static final String BLAST_FURNACE = LOGIC + "BlastFurnaceLogic$State";
    private static final String ARC_FURNACE = LOGIC + "arcfurnace.ArcFurnaceLogic$State";
    private static final String SHEET_METAL_TANK = LOGIC + "SheetmetalTankLogic$State";
    private static final String GUI = IE + "common.gui.";
    private static final String OUTPUT_SLOT = GUI + "IESlot$NewOutput";
    private static final String GHOST_SLOT = GUI + "IESlot$ItemHandlerGhost";
    /** The store asks a rule per cell before an item goes in or out, and keeps the items in its inner store. */
    private static final String RULED_STORE = IE + "common.util.inventory.SlotwiseItemHandler";
    private static final int PLAYER_CELLS = 36;

    /** Furniture that takes up more than one block and keeps its items in one of them. */
    private static final Set<String> LARGE_BLOCKS = Set.of(IE + "common.blocks.metal.ClocheBlockEntity",
            IE + "common.blocks.metal.TurretGunBlockEntity", IE + "common.blocks.wooden.CircuitTableBlockEntity");

    /** {@code shown} counts the cells on the screen: always the first ones, in order. */
    record Machine(Set<String> states, int cells, int shown) {
        Machine(String state, int cells) { this(Set.of(state), cells, cells); }
    }

    static final Map<String, Machine> MACHINES = Map.of(
            GUI + "CokeOvenMenu", new Machine(LOGIC + "CokeOvenLogic$State", 4),
            GUI + "BlastFurnaceMenu", new Machine(Set.of(BLAST_FURNACE, IMPROVED_BLAST_FURNACE), 4, 4),
            GUI + "AlloySmelterMenu", new Machine(LOGIC + "AlloySmelterLogic$State", 4),
            GUI + "ArcFurnaceMenu", new Machine(ARC_FURNACE, 26),
            GUI + "FermenterMenu", new Machine(LOGIC + "FermenterLogic$State", 11),
            GUI + "SqueezerMenu", new Machine(LOGIC + "SqueezerLogic$State", 11),
            GUI + "RefineryMenu", new Machine(LOGIC + "RefineryLogic$State", 3),
            GUI + "MixerMenu", new Machine(LOGIC + "mixer.MixerLogic$State", 8),
            // The store has one cell more than the blueprint and the sixteen inputs. No screen, pipe or recipe of the
            // machine reaches it, so it stays outside what a click can be credited with.
            GUI + "AutoWorkbenchMenu", new Machine(Set.of(LOGIC + "AutoWorkbenchLogic$State"), 18, 17));

    /** The described screen and the machine's master block, which names the store for every block of the machine. */
    record Described(WholeMenuPhysicalTargetResolver.OwnedMenu menu, BlockPos master) {}

    private record Store(IItemHandler outer, ItemStackHandler inner) {}

    private MultiblockMachineStores() {}

    static boolean isListedMenu(AbstractContainerMenu menu) {
        return menu != null && MACHINES.containsKey(menu.getClass().getName());
    }

    static Optional<Described> describe(AbstractContainerMenu menu, Inventory inventory, BlockEntity clicked,
            Level level) throws ReflectiveOperationException {
        Machine machine = MACHINES.get(menu.getClass().getName());
        if (machine == null || inventory.player.containerMenu != menu
                || menu.slots.size() != machine.shown() + PLAYER_CELLS) return Optional.empty();
        Object helper = masterHelper(clicked);
        if (helper == null) return Optional.empty();
        BlockEntity master = liveMaster(helper, level);
        if (master == null) return Optional.empty();
        Object state = readMachineMenuField(helper.getClass(), "state", helper);
        if (state == null || !machine.states().contains(state.getClass().getName())) return Optional.empty();
        Store store = store(state);
        if (store == null || !showsStore(menu, inventory, machine, store)) return Optional.empty();
        var leaf = OwnedBackingProof.multiblockLeaf(master, store.inner(), machine.cells());
        if (leaf == null) return Optional.empty();

        var cells = new ArrayList<OwnedBackingProof.Cell>(machine.shown());
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (index >= machine.shown()) {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                        Optional.empty()));
                continue;
            }
            int cell = index;
            cells.add(new OwnedBackingProof.Cell(leaf, cell));
            var role = slot.getClass().getName().equals(OUTPUT_SLOT)
                    ? InventorySlotRole.MACHINE_OUTPUT : InventorySlotRole.STORAGE;
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, role,
                    Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
        }
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), machine.shown(), leaf::read);
        var description = new MenuPhysicalBacking.Description(clicked, List.of(backing), declared, true);
        return Optional.of(new Described(new WholeMenuPhysicalTargetResolver.OwnedMenu(description, cells),
                master.getBlockPos().immutable()));
    }

    /** The block that keeps the clicked block's items: itself, or the main one of a large one. Null when it is gone. */
    static BlockEntity keeper(BlockEntity clicked, Level level) throws ReflectiveOperationException {
        if (!LARGE_BLOCKS.contains(clicked.getClass().getName())) return clicked;
        Object main = clicked.getClass().getMethod("getGuiMaster").invoke(clicked);
        if (main == clicked) return clicked;
        if (!(main instanceof BlockEntity block) || block.getClass() != clicked.getClass()) return null;
        BlockPos pos = block.getBlockPos();
        return level.hasChunkAt(pos)
                && WholeMenuPhysicalTargetResolver.isCurrentMember(block, level, pos, level.getBlockEntity(pos))
                ? block : null;
    }

    /** The one fluid store of the sheet metal tank this block is part of, kept by its master; null at any other block. */
    static IFluidHandler sheetMetalTank(BlockEntity clicked, Level level) throws ReflectiveOperationException {
        Object helper = masterHelper(clicked);
        if (helper == null || liveMaster(helper, level) == null) return null;
        Object state = readMachineMenuField(helper.getClass(), "state", helper);
        return state != null && state.getClass().getName().equals(SHEET_METAL_TANK)
                && readMachineMenuField(state.getClass(), "tank", state) instanceof IFluidHandler tank ? tank : null;
    }

    /** The helper of the master this block belongs to right now, or null when the machine is not whole. */
    private static Object masterHelper(BlockEntity clicked) throws ReflectiveOperationException {
        Class<?> type = clicked.getClass();
        boolean isMaster = type.getName().equals(MASTER);
        if (!isMaster && !type.getName().equals(PART)) return null;
        Object own = readMachineMenuField(type, "helper", clicked);
        if (own == null || !own.getClass().getName().equals(isMaster ? MASTER_HELPER : PART_HELPER)
                || common(own, "be") != clicked) return null;
        // The mod's own way to its master: it looks the master block up in the world and never loads a chunk for it.
        Object context = own.getClass().getMethod("getContext").invoke(own);
        if (context == null || !context.getClass().getName().equals(CONTEXT)) return null;
        Object helper = readMachineMenuField(context.getClass(), "masterHelper", context);
        if (helper == null || !helper.getClass().getName().equals(MASTER_HELPER) || isMaster && helper != own
                || common(helper, "multiblock") != common(own, "multiblock")) return null;
        return helper;
    }

    private static BlockEntity liveMaster(Object helper, Level level) throws ReflectiveOperationException {
        if (!(common(helper, "be") instanceof BlockEntity master) || !master.getClass().getName().equals(MASTER)
                || readMachineMenuField(master.getClass(), "helper", master) != helper) return null;
        BlockPos pos = master.getBlockPos();
        return level.hasChunkAt(pos)
                && WholeMenuPhysicalTargetResolver.isCurrentMember(master, level, pos, level.getBlockEntity(pos))
                ? master : null;
    }

    private static Object common(Object helper, String field) throws ReflectiveOperationException {
        Class<?> base = helper.getClass().getSuperclass();
        return base.getName().equals(HELPER) ? readMachineMenuField(base, field, helper) : null;
    }

    private static Store store(Object state) throws ReflectiveOperationException {
        Object holder = state;
        if (state.getClass().getName().equals(IMPROVED_BLAST_FURNACE)) {
            holder = readMachineMenuField(state.getClass(), "innerState", state);
            if (holder == null || !holder.getClass().getName().equals(BLAST_FURNACE)) return null;
        }
        Object outer = readMachineMenuField(holder.getClass(), "inventory", holder);
        if (!(outer instanceof IItemHandler handler)) return null;
        boolean arcFurnace = holder.getClass().getName().equals(ARC_FURNACE);
        if (!arcFurnace && !outer.getClass().getName().equals(RULED_STORE)) return null;
        Object inner = arcFurnace ? outer : readMachineMenuField(outer.getClass(), "rawHandler", outer);
        String innerType = (arcFurnace ? ARC_FURNACE : RULED_STORE) + "$1";
        return inner instanceof ItemStackHandler items && items.getClass().getName().equals(innerType)
                && items.getClass().getSuperclass() == ItemStackHandler.class
                && NamedMachineStores.keepsNeoForgeAccess(items.getClass()) ? new Store(handler, items) : null;
    }

    /** The first slots show the store's cells in order, and the rest are the opener's own rows. */
    private static boolean showsStore(AbstractContainerMenu menu, Inventory inventory, Machine machine, Store store) {
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || slot.index != index) return false;
            if (index < machine.shown()) {
                if (!(slot instanceof SlotItemHandler shown) || !isMachineSlot(slot) || shown.getSlotIndex() != index
                        || shown.getItemHandler() != store.outer() && shown.getItemHandler() != store.inner()) {
                    return false;
                }
            } else if (slot.getClass() != Slot.class || slot.container != inventory
                    || slot.getSlotIndex() != (index - machine.shown() + 9) % PLAYER_CELLS) {
                return false;
            }
        }
        return true;
    }

    private static boolean isMachineSlot(Slot slot) {
        String type = slot.getClass().getName();
        return (slot.getClass() == SlotItemHandler.class || type.startsWith(GUI)) && !type.equals(GHOST_SLOT)
                && WholeMenuPhysicalTargetResolver.nativeSlotAccess(slot, false);
    }
}
