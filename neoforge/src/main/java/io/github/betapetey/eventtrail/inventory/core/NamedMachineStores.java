package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;

/**
 * Machine stores and menu slots, named by exact class, that change when an item may move but not where it is kept.
 *
 * <p>The plain proof refuses every store or slot class that overrides an access method, because an override can
 * forward to a different inventory. A mod whose overrides were read and only add a rule or a notice in front of
 * NeoForge's own code is listed here. Each entry names the whole class chain down to the NeoForge class and the
 * overrides that were read. An unlisted subclass, a further override, or an override of a read is refused as before,
 * and the cells are still read through {@link ItemStackHandler}'s own list.</p>
 */
public final class NamedMachineStores {
    private static final Set<String> STORE_READS = Set.of("getSlots", "getStackInSlot");
    private static final Set<String> STORE_WRITES = Set.of("setStackInSlot", "insertItem", "extractItem");

    /** {@code ownerField} is declared by the store's own class, or null when the class keeps no owner. */
    record Store(List<String> chain, Set<String> writes, String ownerField) {
        Store {
            chain = List.copyOf(chain);
            writes = Set.copyOf(writes);
        }
    }

    /**
     * {@code storeField} is the slot's second reference to its store and {@code indexField} its second copy of the
     * cell number, both declared by the last class of the chain, or null when there is none.
     */
    record Cell(List<String> chain, Set<String> access, String storeField, String indexField, InventorySlotRole role) {
        Cell {
            chain = List.copyOf(chain);
            access = Set.copyOf(access);
        }

        Cell(List<String> chain, Set<String> access, InventorySlotRole role) {
            this(chain, access, null, null, role);
        }
    }

    /** NeoForge's own slot over a store whose cells have one known purpose. */
    record PlainCell(String store, InventorySlotRole role) {}

    private static final Set<String> INSERT_EXTRACT = Set.of("insertItem", "extractItem");
    private static final Set<String> ALL_WRITES = Set.of("insertItem", "extractItem", "setStackInSlot");

    // Actually Additions: the store asks its machine whether an item may go in or out; the slots skip that question.
    private static final String AA = "de.ellpeck.actuallyadditions.mod.";
    private static final String AA_SLOT = AA + "inventory.slot.SlotItemHandlerUnconditioned";
    private static final Set<String> AA_ACCESS = Set.of("getItem", "set", "remove");

    // Cucumber, the library Mystical Agriculture's machines use: rules for output cells, and a slot that skips them.
    private static final String CUCUMBER_STORE = "com.blakebr0.cucumber.inventory.BaseItemStackHandler";
    private static final String CUCUMBER_SLOT = "com.blakebr0.cucumber.inventory.slot.BaseItemStackHandlerSlot";
    private static final String MA = "com.blakebr0.mysticalagriculture.";

    // Ender IO: the store tells its machine about each change. Ghost, preview and result cells share that store.
    private static final String EIO = "com.enderio.enderio.";
    private static final String EIO_STORE = EIO + "foundation.inventory.MachineInventory";
    private static final String EIO_SLOT = EIO + "foundation.menu.MachineSlot";
    private static final Set<String> EIO_ACCESS = Set.of("getItemHandler");

    // Building Gadgets' Template Manager: the store repeats NeoForge's insert and adds nothing to it.
    private static final String GADGETS = "com.direwolf20.buildinggadgets2.common.containers.";

    // Create's Toolbox: the store remembers which item a compartment is for, and moves items to the front of their
    // compartment. A compartment kept for an item refuses stone, so its cells need a named role.
    private static final String TOOLBOX = "com.simibubi.create.content.equipment.toolbox.";

    static final NamedMachineStores KNOWN = new NamedMachineStores(List.of(
            new Store(List.of(TOOLBOX + "ToolboxInventory"), Set.of("insertItem", "setStackInSlot"), "blockEntity"),
            new Store(List.of(AA + "tile.TileEntityInventoryBase$TileStackHandler", AA + "util.ItemStackHandlerAA"),
                    INSERT_EXTRACT, "this$0"),
            new Store(List.of(CUCUMBER_STORE), INSERT_EXTRACT, null),
            new Store(List.of(EIO + "foundation.block.entity.MachineBlockEntity$1", EIO_STORE), ALL_WRITES, "this$0"),
            new Store(List.of(EIO + "foundation.block.entity.legacy.LegacyMachineBlockEntity$1", EIO_STORE),
                    ALL_WRITES, "this$0"),
            new Store(List.of(EIO + "content.enchanter.EnchanterBlockEntity$1", EIO_STORE), ALL_WRITES, "this$0"),
            new Store(List.of(GADGETS + "customhandler.TemplateManagerHandler"), Set.of("insertItem"), "blockEntity")
    ), List.of(
            new Cell(List.of(TOOLBOX + "ToolboxSlot"), Set.of(), InventorySlotRole.STORAGE),
            new Cell(List.of(GADGETS+ "TemplateManagerContainer$SlotTemplateManager"), Set.of(),
                    InventorySlotRole.STORAGE),
            new Cell(List.of(AA_SLOT), AA_ACCESS, "inv", null, InventorySlotRole.STORAGE),
            new Cell(List.of(AA + "inventory.ContainerEnergizer$1", AA_SLOT), AA_ACCESS, "inv", null,
                    InventorySlotRole.STORAGE),
            new Cell(List.of(AA + "inventory.slot.SlotOutput", AA_SLOT), AA_ACCESS, "inv", null,
                    InventorySlotRole.MACHINE_OUTPUT),
            new Cell(List.of(AA + "inventory.slot.SlotFilter", AA_SLOT), AA_ACCESS, "inv", null,
                    InventorySlotRole.GHOST_FILTER),
            new Cell(List.of(CUCUMBER_SLOT), Set.of("remove"), "inventory", "index", InventorySlotRole.STORAGE),
            new Cell(List.of("com.blakebr0.cucumber.inventory.slot.SingleSlot"), Set.of(), InventorySlotRole.STORAGE),
            new Cell(List.of("com.blakebr0.cucumber.inventory.slot.OutputSlot"), Set.of(),
                    InventorySlotRole.MACHINE_OUTPUT),
            new Cell(List.of(MA + "container.slot.EnchanterSlot", CUCUMBER_SLOT), Set.of("remove", "set"),
                    "inventory", "index", InventorySlotRole.STORAGE),
            new Cell(List.of(MA + "container.slot.EnchanterOutputSlot"), Set.of(), InventorySlotRole.CRAFTING_OUTPUT),
            new Cell(List.of(EIO_SLOT), EIO_ACCESS, InventorySlotRole.STORAGE),
            new Cell(List.of(EIO + "content.machines.powered_spawner.PoweredSpawnerMenu$SpawnerSlot", EIO_SLOT),
                    EIO_ACCESS, InventorySlotRole.STORAGE),
            new Cell(List.of(EIO + "foundation.menu.GhostMachineSlot", EIO_SLOT),
                    Set.of("getItemHandler", "safeInsert", "remove"), InventorySlotRole.GHOST_FILTER),
            new Cell(List.of(EIO + "foundation.menu.PreviewMachineSlot", EIO_SLOT), EIO_ACCESS,
                    InventorySlotRole.DISPLAY_ONLY),
            new Cell(List.of(EIO + "content.enchanter.EnchanterMenu$EnchanterOutputMachineSlot", EIO_SLOT),
                    EIO_ACCESS, InventorySlotRole.CRAFTING_OUTPUT)
    ), List.of(
            new PlainCell(CUCUMBER_STORE, InventorySlotRole.STORAGE),
            new PlainCell(EnderIoConduitStore.STORE, InventorySlotRole.STORAGE),
            new PlainCell(MA + "api.machine.MachineUpgradeItemStackHandler", InventorySlotRole.REAL_UPGRADE)));

    private final List<Store> stores;
    private final List<Cell> cells;
    private final List<PlainCell> plainCells;

    NamedMachineStores(List<Store> stores, List<Cell> cells, List<PlainCell> plainCells) {
        this.stores = List.copyOf(stores);
        this.cells = List.copyOf(cells);
        this.plainCells = List.copyOf(plainCells);
    }

    List<Store> stores() { return stores; }

    List<Cell> cells() { return cells; }

    /** The result cell of a named crafting screen whose ingredients stay in the block. */
    public static boolean isCraftOutput(Slot slot) {
        try {
            return KNOWN.role(slot) == InventorySlotRole.CRAFTING_OUTPUT;
        } catch (ReflectiveOperationException unreadable) {
            return false;
        }
    }

    /** Whether a screen shows at least one listed slot. */
    public static boolean isListedScreen(AbstractContainerMenu menu) {
        try {
            for (Slot slot : menu.slots) {
                if (KNOWN.role(slot) != null) return true;
            }
            return false;
        } catch (ReflectiveOperationException unreadable) {
            return true;
        }
    }

    /** Whether this is a listed store of exactly this owner, with no override beyond the listed ones. */
    boolean namesStore(ItemStackHandler handler, Object owner) throws ReflectiveOperationException {
        Class<?> type = handler.getClass();
        for (Store store : stores) {
            if (!matches(type, ItemStackHandler.class, store.chain())) continue;
            return declaresOnly(type, ItemStackHandler.class, STORE_READS, Set.of())
                    && declaresOnly(type, ItemStackHandler.class, STORE_WRITES, store.writes())
                    && (store.ownerField() == null
                            || OwnedBackingProof.readMachineMenuField(type, store.ownerField(), handler) == owner);
        }
        return false;
    }

    /** Whether a store class leaves every read and write to {@link ItemStackHandler}. */
    static boolean keepsNeoForgeAccess(Class<?> type) {
        return declaresOnly(type, ItemStackHandler.class, STORE_READS, Set.of())
                && declaresOnly(type, ItemStackHandler.class, STORE_WRITES, Set.of());
    }

    /** The role of a listed slot, or null when the slot is not listed or no longer matches its entry. */
    InventorySlotRole role(Slot slot) throws ReflectiveOperationException {
        Class<?> type = slot.getClass();
        IItemHandler store = slot instanceof SlotItemHandler itemSlot ? itemSlot.getItemHandler() : null;
        if (type == SlotItemHandler.class && store != null) {
            for (PlainCell plain : plainCells) {
                if (plain.store().equals(store.getClass().getName())) return plain.role();
            }
            return null;
        }
        Class<?> base = slot instanceof SlotItemHandler ? SlotItemHandler.class : Slot.class;
        for (Cell cell : cells) {
            if (!matches(type, base, cell.chain())) continue;
            if (!declaresOnly(type, base, WholeMenuPhysicalTargetResolver.SLOT_ACCESS, cell.access())) return null;
            Class<?> last = type;
            while (last.getSuperclass() != base) last = last.getSuperclass();
            if (cell.storeField() != null
                    && OwnedBackingProof.readMachineMenuField(last, cell.storeField(), slot) != store) return null;
            if (cell.indexField() != null && !Integer.valueOf(slot.getSlotIndex())
                    .equals(OwnedBackingProof.readMachineMenuField(last, cell.indexField(), slot))) return null;
            return cell.role();
        }
        return null;
    }

    private static boolean matches(Class<?> type, Class<?> base, List<String> chain) {
        Class<?> at = type;
        for (String name : chain) {
            if (at == base || at == null || !at.getName().equals(name)) return false;
            at = at.getSuperclass();
        }
        return at == base;
    }

    private static boolean declaresOnly(Class<?> type, Class<?> base, Set<String> guarded, Set<String> allowed) {
        for (Class<?> at = type; at != base; at = at.getSuperclass()) {
            for (var method : at.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && guarded.contains(method.getName())
                        && !allowed.contains(method.getName())) return false;
            }
        }
        return true;
    }
}
