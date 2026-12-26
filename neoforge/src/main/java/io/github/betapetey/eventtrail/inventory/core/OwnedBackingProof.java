package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.RangedWrapper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/** Bounded, server-thread-only evidence that a slot exposes an owner's own item cells. */
public final class OwnedBackingProof {
    static final int MAX_FIELDS = 32;
    /**
     * Places for stores and their cell lists. A store takes up to two, at XNet's Controller three: 5,000 stores fit.
     * A place whose block is still there is never given to another store: without it, a store that two blocks
     * share would look like the second block's own. A store that finds no place is not proven.
     */
    static final int MAX_REGISTERED = 16_384;
    /**
     * A full list is searched for places of blocks that are gone once in this time at most, because a search takes
     * milliseconds of the server's tick. Until the next one, a store that finds no place is not proven.
     */
    static final long SEARCH_PAUSE_MILLIS = 5_000;
    private static final int MAX_OWNERS_PER_STORE = 8;
    private static final int MAX_WRAPPER_DEPTH = 8;
    private static final int MAX_CELLS = MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS;
    private static final Set<String> HANDLER_ACCESS = Set.of("getSlots", "getStackInSlot", "setStackInSlot",
            "insertItem", "extractItem");
    private static final String FORGEENDERTECH_TILE_INVENTORY =
            "com.endertech.minecraft.forge.tiles.TileInventory";
    private static final Set<String> CONTAINER_ACCESS = Set.of("getContainerSize", "getItem", "setItem",
            "getItems", "removeItem", "removeItemNoUpdate", "clearContent");
    private static final Set<String> MACHINE_CONTAINER_READS = Set.of(
            "getItem", "getContainerSize", "getItems", "removeItemNoUpdate", "clearContent");
    static final String KITCHEN = "net.blay09.mods.cookingforblockheads.";
    static final String BALM_CONTAINER = "net.blay09.mods.balm.api.container.";
    private static final Logger LOGGER = LogManager.getLogger(OwnedBackingProof.class);
    private static RateLimitedDiagnosticGate sharedWarning = new RateLimitedDiagnosticGate(60_000);
    private static RateLimitedDiagnosticGate limitWarning = new RateLimitedDiagnosticGate(60_000);
    private static final long STARTED = System.nanoTime();
    /** Real time, which a change of the server's clock doesn't move. A test sets its own, until {@link #clear}. */
    static LongSupplier realMillis = OwnedBackingProof::millisSinceStart;
    private static RateLimitedDiagnosticGate storeSearch = new RateLimitedDiagnosticGate(SEARCH_PAUSE_MILLIS);
    private static RateLimitedDiagnosticGate portSearch = new RateLimitedDiagnosticGate(SEARCH_PAUSE_MILLIS);
    private static final Map<StoreReference, Registration> REGISTRY = new HashMap<>();
    private static final Map<StoreReference, Registration> PACKAGE_PORT_REGISTRY = new HashMap<>();
    static final int PACKAGE_PORT_CELLS = 18;
    static final String SECURITYCRAFT = "net.geforcemods.securitycraft.";
    static final String SCANNER_OWNER = SECURITYCRAFT + "blockentities.InventoryScannerBlockEntity";
    static final int SCANNER_FILTER_CELLS = 10;
    static final int SCANNER_INVENTORY_CELLS = 37;
    static final int MCJTY_INFUSER_CELLS = 2;
    static final String MCJTY_INFUSER_OWNER =
            "mcjty.rftoolsbase.modules.infuser.blocks.MachineInfuserTileEntity";
    private static final ReferenceQueue<Object> COLLECTED_STORES = new ReferenceQueue<>();

    private static final String REFINED_STORAGE = "com.refinedmods.refinedstorage.common.";
    static final String INTERFACE_MENU = REFINED_STORAGE + "iface.InterfaceContainerMenu";
    static final String INTERFACE_OWNER = REFINED_STORAGE + "iface.InterfaceBlockEntity";
    static final int INTERFACE_EXPORT_CELLS = 9;
    private static final String RESOURCE_CONTAINER = REFINED_STORAGE + "support.resource.ResourceContainerImpl";
    private static final String EXPORTED_RESOURCES = REFINED_STORAGE + "iface.ExportedResourcesContainer";
    private static final String EXPORT_ITEM_VIEW = RESOURCE_CONTAINER + "$1";
    private static final String ITEM_RESOURCE = REFINED_STORAGE + "support.resource.ItemResource";

    record MachineMenuShape(Set<String> menus, Set<String> leaves, Map<String, InventorySlotRole> slotRoles,
            String ghostSlot, String ghostTypeField, Set<String> ghostTypes) {}

    static final MachineMenuShape REFINED_STORAGE_MACHINE_MENUS = new MachineMenuShape(
            Set.of(
                    "com.refinedmods.refinedstorage.common.storage.diskdrive.DiskDriveContainerMenu",
                    "com.refinedmods.refinedstorage.common.storage.diskinterface.DiskInterfaceContainerMenu",
                    "com.refinedmods.refinedstorage.common.importer.ImporterContainerMenu",
                    "com.refinedmods.refinedstorage.common.exporter.ExporterContainerMenu",
                    "com.refinedmods.refinedstorage.common.constructordestructor.ConstructorContainerMenu",
                    "com.refinedmods.refinedstorage.common.constructordestructor.DestructorContainerMenu",
                    "com.refinedmods.refinedstorage.common.networking.WirelessTransmitterContainerMenu",
                    "com.refinedmods.refinedstorage.common.autocrafting.autocrafter.AutocrafterContainerMenu",
                    "com.refinedmods.refinedstorage.common.security.SecurityManagerContainerMenu",
                    "com.refinedmods.refinedstorage.common.networking.NetworkTransmitterContainerMenu",
                    INTERFACE_MENU),
            Set.of(
                    "com.refinedmods.refinedstorage.common.storage.DiskInventory",
                    "com.refinedmods.refinedstorage.common.upgrade.UpgradeContainer",
                    "com.refinedmods.refinedstorage.common.autocrafting.PatternInventory",
                    "com.refinedmods.refinedstorage.common.support.FilteredContainer",
                    "com.refinedmods.refinedstorage.common.networking.NetworkCardInventory"),
            Map.of(
                    "com.refinedmods.refinedstorage.common.support.containermenu.ValidatedSlot", InventorySlotRole.STORAGE,
                    "com.refinedmods.refinedstorage.common.autocrafting.PatternSlot", InventorySlotRole.STORAGE,
                    "com.refinedmods.refinedstorage.common.upgrade.UpgradeSlot", InventorySlotRole.REAL_UPGRADE),
            "com.refinedmods.refinedstorage.common.support.containermenu.ResourceSlot",
            "type", Set.of("FILTER", "FILTER_WITH_AMOUNT"));

    static final String XNET_CONTROLLER = "mcjty.xnet.modules.controller.blocks.TileEntityController";
    static final int XNET_BAYS = 4;
    private static final String MCJTY_HANDLER = "mcjty.lib.container.GenericItemHandler";

    /**
     * The Controller holds a builder-backed handler. Its read methods delegate to a single
     * plain ItemStackHandler, while the builder subclass supplies the placement and update rules.
     */
    static Result xnetControllerBays(BlockEntity owner, Object store, Object factory)
            throws ReflectiveOperationException {
        if (!XNET_CONTROLLER.equals(owner.getClass().getName()) || !isLive(owner)) {
            return refused(Refusal.OWNER_NOT_CURRENT);
        }
        if (store == null || store != readMachineMenuField(owner.getClass(), "items", owner)) {
            return refused(Refusal.NO_OWNER_FIELD);
        }
        Class<?> type = store.getClass();
        Class<?> base = type.getSuperclass();
        if (!(store instanceof IItemHandler handler) || !type.getName().equals(MCJTY_HANDLER + "$Builder$1")
                || !base.getName().equals(MCJTY_HANDLER)
                || readMachineMenuField(base, "tileEntity", store) != owner
                || factory == null || readMachineMenuField(base, "containerFactory", store) != factory
                || !(readMachineMenuField(base, "stacks", store) instanceof ItemStackHandler stacks)
                || stacks.getClass() != ItemStackHandler.class
                || stacks.getSlots() != XNET_BAYS || handler.getSlots() != XNET_BAYS) {
            return refused(Refusal.UNKNOWN_STORE);
        }
        Object contents = readMachineMenuField(ItemStackHandler.class, "stacks", stacks);
        if (contents == null || contents.getClass() != NonNullList.class) return refused(Refusal.UNKNOWN_STORE);
        try {
            register(handler, type, owner);
            register(stacks, type, owner);
            register(contents, type, owner);
        } catch (Rejected refusal) {
            return refused(refusal.reason);
        }
        var leaf = new Leaf(stacks, Kind.HANDLER, XNET_BAYS, owner, contents);
        var cells = new ArrayList<Cell>(XNET_BAYS);
        for (int index = 0; index < XNET_BAYS; index++) cells.add(new Cell(leaf, index));
        return new Result(cells, null);
    }

    static boolean namesMenu(MachineMenuShape shape, Class<?> menu) {
        return namesMenu(shape, menu.getName());
    }

    static boolean namesMenu(MachineMenuShape shape, String name) {
        return shape.menus().contains(name);
    }

    static boolean hasNamedType(Class<?> type, String binaryName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (current.getName().equals(binaryName)) return true;
        }
        return false;
    }

    private OwnedBackingProof() {}

    static final String SUPPLEMENTARIES_CANNON_MENU =
            "net.mehvahdjukaar.supplementaries.common.inventories.CannonContainerMenu";
    static final String SUPPLEMENTARIES_CANNON_SLOT =
            "net.mehvahdjukaar.supplementaries.common.inventories.DelegatingSlot";

    /**
     * The Cannon Boat exposes the same two-cell list through its retained tile; the reverse frame
     * distinguishes the detached delegate from a placed tile or the detached tile of another boat.
     */
    static Leaf cannonBoatLeaf(Entity owner, AbstractContainerMenu menu) throws ReflectiveOperationException {
        String classes = "net.mehvahdjukaar.supplementaries.common.";
        if (!owner.getClass().getName().equals(classes + "entities.CannonBoatEntity")
                || !(owner instanceof ContainerEntity vehicle) || vehicle.getLootTable() != null) return null;
        Object delegate = readMachineMenuField(owner.getClass(), "cannon", owner);
        if (!(delegate instanceof Container cannon)
                || !delegate.getClass().getName().equals(classes + "block.tiles.CannonBlockTile")
                || readMachineMenuField(menu.getClass(), "cannon", menu) != delegate) return null;
        Object frame = readMachineMenuField(delegate.getClass(), "referenceFrame", delegate);
        if (frame == null || !frame.getClass().getName().equals(classes + "block.cannon.BoatReferenceFrame")
                || readMachineMenuField(frame.getClass(), "boat", frame) != owner) return null;

        NonNullList<ItemStack> contents = vehicle.getItemStacks();
        if (contents == null || contents.size() != 2 || cannon.getContainerSize() != 2
                || cannon.getItem(0) != contents.get(0) || cannon.getItem(1) != contents.get(1)) return null;
        return new Leaf(cannon, Kind.CONTAINER, 2, owner, contents);
    }

    public enum Kind { HANDLER, CONTAINER }

    public enum Refusal {
        OWNER_NOT_CURRENT, NO_OWNER_FIELD, INACCESSIBLE_FIELD, UNKNOWN_STORE, INVALID_WINDOW,
        LIMIT, SHARED_LEAF, READ_FAILED
    }

    public record Leaf(Object identity, Kind kind, int size, Object owner, Object contentsIdentity,
                       IntFunction<ItemStack> itemReader) {
        public Leaf(Object identity, Kind kind, int size, Object owner, Object contentsIdentity) {
            this(identity, kind, size, owner, contentsIdentity, null);
        }

        public ItemStack read(int cell) {
            if (itemReader != null) return itemReader.apply(cell);
            return kind == Kind.HANDLER ? ((IItemHandler) identity).getStackInSlot(cell)
                    : ((Container) identity).getItem(cell);
        }
    }

    public record Cell(Leaf leaf, int index) {}

    public record Result(List<Cell> cells, Refusal refusal) {
        public Result {
            cells = List.copyOf(cells);
        }
        public boolean accepted() { return refusal == null; }
    }

    public static Result prove(BlockEntity owner, Object store, Consumer<Throwable> failureReporter) {
        return new Inspection(owner, failureReporter, null, null, Field::get, null, false, false,
                kitchenOwner(owner)).prove(store);
    }

    static String kitchenOwner(BlockEntity owner) {
        if (owner == null) return null;
        return switch (owner.getClass().getName()) {
            case KITCHEN + "block.entity.CounterBlockEntity" -> "Counter";
            case KITCHEN + "block.entity.CabinetBlockEntity" -> "Cabinet";
            case KITCHEN + "block.entity.FridgeBlockEntity" -> "Fridge";
            case KITCHEN + "block.entity.OvenBlockEntity" -> "Oven";
            case KITCHEN + "block.entity.FruitBasketBlockEntity" -> "FruitBasket";
            case KITCHEN + "block.entity.SpiceRackBlockEntity" -> "SpiceRack";
            default -> null;
        };
    }

    static Container kitchenStore(BlockEntity owner) throws ReflectiveOperationException {
        String kitchen = kitchenOwner(owner);
        if (kitchen == null) return null;
        Class<?> declaration = owner.getClass();
        if (kitchen.equals("Cabinet")) declaration = declaration.getSuperclass();
        String expectedDeclaration = kitchen.equals("Cabinet") ? "Counter" : kitchen;
        if (!declaration.getName().equals(KITCHEN + "block.entity." + expectedDeclaration + "BlockEntity")) return null;
        Field field = declaration.getDeclaredField("container");
        if (Modifier.isStatic(field.getModifiers()) || !isBalmContainerClass(field.getType())) return null;
        return (Container) readMachineMenuField(declaration, "container", owner);
    }

    private static boolean isBalmContainerClass(Class<?> type) {
        return type.getName().equals(BALM_CONTAINER + "DefaultContainer");
    }

    /** Clear the process-local authority at a server lifecycle boundary. */
    public static void clear() {
        REGISTRY.clear();
        PACKAGE_PORT_REGISTRY.clear();
        sharedWarning = new RateLimitedDiagnosticGate(60_000);
        limitWarning = new RateLimitedDiagnosticGate(60_000);
        realMillis = OwnedBackingProof::millisSinceStart;
        storeSearch = new RateLimitedDiagnosticGate(SEARCH_PAUSE_MILLIS);
        portSearch = new RateLimitedDiagnosticGate(SEARCH_PAUSE_MILLIS);
        while (COLLECTED_STORES.poll() != null) {
            // Discard registrations from the previous server.
        }
    }

    static Inspection blockProof(BlockEntity owner, Consumer<Throwable> reporter) {
        return blockProof(owner, reporter, Field::get);
    }

    static Inspection blockProof(BlockEntity owner, Consumer<Throwable> reporter, OwnerFieldReader reader) {
        return new Inspection(owner, reporter, null, null, reader, null, false, false);
    }

    static Inspection machineMenuProof(BlockEntity owner, MachineMenuShape shape, Consumer<Throwable> reporter) {
        return machineMenuProof(owner, shape, reporter, false);
    }

    static Inspection machineMenuProof(BlockEntity owner, MachineMenuShape shape, Consumer<Throwable> reporter,
            boolean interfaceMenu) {
        return new Inspection(owner, reporter, null, null, Field::get, shape, false, interfaceMenu);
    }

    static Inspection securityCraftModuleProof(BlockEntity owner, Consumer<Throwable> reporter) {
        return new Inspection(owner, reporter, null, null, Field::get, null, true, false);
    }

    /**
     * The pinned Cucumber leaf used by the pedestal route. Its direct cell methods are inherited and the
     * native contents-change callback captures the tile that constructed the handler.
     */
    public static Leaf cucumberLeaf(BlockEntity owner, Object store, int size) throws ReflectiveOperationException {
        if (!(store instanceof ItemStackHandler handler)) return null;
        Class<?> type = handler.getClass();
        if (!type.getName().equals("com.blakebr0.cucumber.inventory.BaseItemStackHandler")
                || type.getSuperclass() != ItemStackHandler.class
                || type.getMethod("getSlots").getDeclaringClass() != ItemStackHandler.class
                || type.getMethod("getStackInSlot", int.class).getDeclaringClass() != ItemStackHandler.class
                || type.getMethod("setStackInSlot", int.class, ItemStack.class).getDeclaringClass()
                        != ItemStackHandler.class) return null;
        Class<?> ownerType = owner.getClass();
        Field callbackField = type.getDeclaredField("onContentsChanged");
        if (!callbackField.getType().getName().equals("com.blakebr0.cucumber.inventory.OnContentsChangedFunction")
                || !Modifier.isFinal(callbackField.getModifiers()) || Modifier.isStatic(callbackField.getModifiers())
                || !callbackField.trySetAccessible()) return null;
        Object callback = callbackField.get(handler);
        if (callback == null || !callback.getClass().isHidden() || callback.getClass().getNestHost() != ownerType) {
            return null;
        }
        Field[] captures = callback.getClass().getDeclaredFields();
        if (captures.length != 1 || captures[0].getType() != ownerType
                || !Modifier.isFinal(captures[0].getModifiers()) || Modifier.isStatic(captures[0].getModifiers())
                || !captures[0].trySetAccessible() || captures[0].get(callback) != owner) return null;
        Object contents = readMachineMenuField(ItemStackHandler.class, "stacks", handler);
        if (contents == null || contents.getClass() != NonNullList.class || handler.getSlots() != size) return null;
        return new Leaf(handler, Kind.HANDLER, size, owner, contents);
    }

    /** Brandon's handler owns its inherited stack list; validators and prevStack are outside that list. */
    static Leaf draconicMachineLeaf(BlockEntity owner, Object store, int expectedSize)
            throws ReflectiveOperationException {
        if (!(store instanceof ItemStackHandler handler)) return null;
        Class<?> type = handler.getClass();
        if (!type.getName().equals("com.brandon3055.brandonscore.inventory.TileItemStackHandler")
                || type.getSuperclass() != ItemStackHandler.class) return null;
        if (readMachineMenuField(type, "tile", handler) != owner) return null;
        if (type.getMethod("getSlots").getDeclaringClass() != ItemStackHandler.class
                || type.getMethod("getStackInSlot", int.class).getDeclaringClass() != ItemStackHandler.class
                || type.getMethod("setStackInSlot", int.class, ItemStack.class).getDeclaringClass()
                        != ItemStackHandler.class) return null;
        Object contents = readMachineMenuField(ItemStackHandler.class, "stacks", handler);
        if (contents == null || contents.getClass() != NonNullList.class || handler.getSlots() != expectedSize) {
            return null;
        }
        boolean addedHandler = false;
        try {
            addedHandler = register(handler, type, owner, REGISTRY);
            register(contents, type, owner);
        } catch (Rejected refusal) {
            if (addedHandler) REGISTRY.remove(new StoreReference(handler, null));
            return null;
        }
        return new Leaf(handler, Kind.HANDLER, expectedSize, owner, contents);
    }

    /**
     * The store of a machine built from many blocks, which {@link MultiblockMachineStores} has read and named. It is
     * registered to the machine's master, whichever block was clicked, so no second machine can claim the same store.
     */
    static Leaf multiblockLeaf(BlockEntity master, ItemStackHandler handler, int size)
            throws ReflectiveOperationException {
        Object contents = readMachineMenuField(ItemStackHandler.class, "stacks", handler);
        if (!exactList(contents, size)) return null;
        boolean addedHandler = false;
        try {
            addedHandler = register(handler, handler.getClass(), master, REGISTRY);
            register(contents, handler.getClass(), master);
        } catch (Rejected refusal) {
            if (addedHandler) REGISTRY.remove(new StoreReference(handler, null));
            return null;
        }
        return new Leaf(handler, Kind.HANDLER, size, master, contents);
    }

    /**
     * Create exposes the SmartInventory through the menu, but the synchronized handler owns the actual item list.
     * This route names just that field and verifies both paths from the menu wrapper to the native handler.
     */
    static Leaf packagePortLeaf(BlockEntity owner, Object store) throws ReflectiveOperationException {
        if (!(store instanceof IItemHandler menuInventory)
                || !store.getClass().getName().equals("com.simibubi.create.foundation.item.SmartInventory")) return null;
        Class<?> port = owner.getClass().getSuperclass();
        Class<?> smartInventory = store.getClass();
        Class<?> container = smartInventory.getSuperclass();
        if (!port.getName().equals("com.simibubi.create.content.logistics.packagePort.PackagePortBlockEntity")
                || !container.getName().equals("com.simibubi.create.foundation.blockEntity.ItemHandlerContainer")) {
            return null;
        }
        try {
            if (readField(port, "inventory", owner) != store) return null;
            Object wrapped = readField(smartInventory, "wrapped", store);
            if (!(wrapped instanceof ItemStackHandler handler)
                    || !wrapped.getClass().getName().equals(smartInventory.getName() + "$SyncedStackHandler")
                    || wrapped.getClass().getSuperclass() != ItemStackHandler.class
                    || smartInventory.getMethod("getSlots").getDeclaringClass() != smartInventory
                    || smartInventory.getMethod("getStackInSlot", int.class).getDeclaringClass() != smartInventory
                    || wrapped.getClass().getMethod("getSlots").getDeclaringClass() != ItemStackHandler.class
                    || wrapped.getClass().getMethod("getStackInSlot", int.class).getDeclaringClass()
                            != ItemStackHandler.class
                    || readField(container, "inv", store) != wrapped
                    || readField(wrapped.getClass(), "blockEntity", wrapped) != owner
                    || menuInventory.getSlots() != PACKAGE_PORT_CELLS || handler.getSlots() != PACKAGE_PORT_CELLS) {
                return null;
            }
            Object contents = readField(ItemStackHandler.class, "stacks", handler);
            if (contents == null || contents.getClass() != NonNullList.class
                    || ((NonNullList<?>) contents).size() != PACKAGE_PORT_CELLS) return null;
            registerPackagePort(handler, contents, owner);
            return new Leaf(handler, Kind.HANDLER, PACKAGE_PORT_CELLS, owner, contents);
        } catch (Rejected refusal) {
            return null;
        }
    }

    static Leaf scannerLens(BlockEntity scanner, BlockEntity partner, Container store)
            throws ReflectiveOperationException {
        if (!(store instanceof SimpleContainer lens)
                || !store.getClass().getName().equals(SECURITYCRAFT + "inventory.LensContainer")
                || store.getClass().getSuperclass() != SimpleContainer.class
                || !hasInheritedMachineContainerReads(store.getClass())
                || !isScannerOwner(scanner) || !isScannerOwner(partner)
                || readMachineMenuField(scanner.getClass(), "lens", scanner) != lens
                || lens.getContainerSize() != 1 || lens.getMaxStackSize() != 1) return null;

        Object partnerLens = readMachineMenuField(partner.getClass(), "lens", partner);
        if (partnerLens == null || partnerLens == lens || partnerLens.getClass() != lens.getClass()) return null;
        Object contents = readMachineMenuField(SimpleContainer.class, "items", lens);
        if (!exactList(contents, 1) || readMachineMenuField(SimpleContainer.class, "items", partnerLens) == contents) {
            return null;
        }
        try {
            register(lens, lens.getClass(), scanner);
            register(contents, lens.getClass(), scanner);
            return new Leaf(lens, Kind.CONTAINER, 1, scanner, contents);
        } catch (Rejected refusal) {
            return null;
        }
    }

    static Leaf scannerStorage(BlockEntity scanner, BlockEntity partner) throws ReflectiveOperationException {
        if (!(scanner instanceof Container storage) || !isScannerOwner(scanner) || !isScannerOwner(partner)
                || storage.getContainerSize() != SCANNER_INVENTORY_CELLS
                || scanner.getClass().getMethod("getItem", int.class).getDeclaringClass() != scanner.getClass()) {
            return null;
        }
        Object contents = readMachineMenuField(scanner.getClass(), "inventoryContents", scanner);
        if (!exactList(contents, SCANNER_INVENTORY_CELLS)) return null;
        var list = (NonNullList<?>) contents;
        for (int cell = SCANNER_FILTER_CELLS; cell < SCANNER_INVENTORY_CELLS; cell++) {
            if (list.get(cell) != storage.getItem(cell)) return null;
        }

        // Native menu removal can hand this very list to the other live half. Only that proven partner
        // may use its existing registration. Keep the clicked scanner as the leaf's owner and row target.
        BlockEntity registrant = scanner;
        Registration existing = REGISTRY.get(new StoreReference(contents, null));
        if (existing != null && existing.owners.stream().anyMatch(ref -> ref.get() == partner)
                && readMachineMenuField(partner.getClass(), "inventoryContents", partner) == contents) {
            registrant = partner;
        }
        try {
            register(contents, scanner.getClass(), registrant);
            return new Leaf(storage, Kind.CONTAINER, SCANNER_INVENTORY_CELLS, scanner, contents);
        } catch (Rejected refusal) {
            return null;
        }
    }

    private static boolean exactList(Object value, int size) {
        return value != null && value.getClass() == NonNullList.class && ((NonNullList<?>) value).size() == size;
    }

    static boolean isScannerOwner(BlockEntity owner) {
        return owner != null && owner.getClass().getName().equals(SCANNER_OWNER) && isLive(owner);
    }

    /** Proves the Infuser's built handler without sampling through McJtyLib's wrapper. */
    static Result proveMcJtyInfuser(BlockEntity owner, Object store) throws ReflectiveOperationException {
        try {
            if (owner == null || !isLive(owner)) return refused(Refusal.OWNER_NOT_CURRENT);
            Class<?> ownerType = owner.getClass();
            if (!ownerType.getName().equals(MCJTY_INFUSER_OWNER)) return refused(Refusal.UNKNOWN_STORE);
            if (store == null || readField(ownerType, "items", owner) != store) {
                return refused(Refusal.NO_OWNER_FIELD);
            }
            Class<?> wrapperType = store.getClass();
            Class<?> wrapperBase = wrapperType.getSuperclass();
            if (!wrapperType.getName().equals(MCJTY_HANDLER + "$Builder$1")
                    || !wrapperBase.getName().equals(MCJTY_HANDLER)) return refused(Refusal.UNKNOWN_STORE);
            for (Method method : wrapperType.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && HANDLER_ACCESS.contains(method.getName())) {
                    return refused(Refusal.UNKNOWN_STORE);
                }
            }
            if (readField(wrapperBase, "tileEntity", store) != owner) return refused(Refusal.UNKNOWN_STORE);
            Object nativeHandler = readField(wrapperBase, "stacks", store);
            if (nativeHandler == null || nativeHandler.getClass() != ItemStackHandler.class) {
                return refused(Refusal.UNKNOWN_STORE);
            }
            ItemStackHandler handler = (ItemStackHandler) nativeHandler;
            Object contents = readField(ItemStackHandler.class, "stacks", handler);
            if (contents == null || contents.getClass() != NonNullList.class
                    || handler.getSlots() != MCJTY_INFUSER_CELLS) return refused(Refusal.UNKNOWN_STORE);
            register(handler, ItemStackHandler.class, owner);
            register(contents, ItemStackHandler.class, owner);
            Leaf leaf = new Leaf(handler, Kind.HANDLER, MCJTY_INFUSER_CELLS, owner, contents);
            return new Result(List.of(new Cell(leaf, 0), new Cell(leaf, 1)), null);
        } catch (Rejected refusal) {
            return refused(refusal.reason);
        }
    }

    static Inspection entityProof(Object owner, Container container, Consumer<Throwable> reporter) {
        return entityProof(owner, container, null, reporter);
    }

    static Inspection entityProof(Object owner, Container container, Container bodyArmor,
            Consumer<Throwable> reporter) {
        return new Inspection(owner, reporter, container, bodyArmor, Field::get, null, false, false);
    }

    static final int CRATE_CART_CELLS = 27;

    /** The cart route has already resolved this owner in the current world. Its crate is not a placed block. */
    static Result crateCartContents(Entity cart, BlockEntity crate, String crateClass)
            throws ReflectiveOperationException {
        if (!(crate instanceof RandomizableContainerBlockEntity storage)
                || !crate.getClass().getName().equals(crateClass)
                || crate.isRemoved() || storage.getLootTable() != null) {
            return refused(Refusal.UNKNOWN_STORE);
        }
        Object contents = readCrateCartField(crate.getClass(), "inventory", NonNullList.class, crate);
        if (contents == null || contents.getClass() != NonNullList.class
                || ((NonNullList<?>) contents).size() != CRATE_CART_CELLS
                || storage.getContainerSize() != CRATE_CART_CELLS) {
            return refused(Refusal.UNKNOWN_STORE);
        }
        Leaf leaf = new Leaf(crate, Kind.CONTAINER, CRATE_CART_CELLS, cart, contents);
        var cells = new ArrayList<Cell>(CRATE_CART_CELLS);
        for (int index = 0; index < CRATE_CART_CELLS; index++) cells.add(new Cell(leaf, index));
        return new Result(cells, null);
    }

    static Object readCrateCartField(Class<?> owner, String name, Class<?> type, Object instance)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (field.getType() != type || Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) {
            throw new IllegalAccessException(owner.getName() + "." + name);
        }
        return field.get(instance);
    }

    @FunctionalInterface
    interface OwnerFieldReader {
        Object read(Field field, Object owner) throws IllegalAccessException;
    }

    static final class Inspection {
        private final Object owner;
        private final Consumer<Throwable> reporter;
        private final Container entityContainer;
        private final Container bodyArmor;
        private final OwnerFieldReader fieldReader;
        private final MachineMenuShape machineShape;
        private final boolean securityCraftModules;
        private final String kitchen;
        private final boolean interfaceMenu;
        private final Map<Object, Boolean> held = new IdentityHashMap<>();
        private final Map<Object, Result> checked = new IdentityHashMap<>();
        private final Map<Object, List<Cell>> windows = new IdentityHashMap<>();
        private final Map<Object, Object> leavesByContents = new IdentityHashMap<>();
        private boolean initialized;
        private Refusal invalid;

        private Inspection(Object owner, Consumer<Throwable> reporter, Container entityContainer, Container bodyArmor,
                OwnerFieldReader fieldReader, MachineMenuShape machineShape, boolean securityCraftModules,
                boolean interfaceMenu) {
            this(owner, reporter, entityContainer, bodyArmor, fieldReader, machineShape, securityCraftModules,
                    interfaceMenu, null);
        }

        private Inspection(Object owner, Consumer<Throwable> reporter, Container entityContainer, Container bodyArmor,
                OwnerFieldReader fieldReader, MachineMenuShape machineShape, boolean securityCraftModules,
                boolean interfaceMenu, String kitchen) {
            this.owner = owner;
            this.kitchen = kitchen;
            this.reporter = reporter;
            this.entityContainer = entityContainer;
            this.bodyArmor = bodyArmor;
            this.fieldReader = fieldReader;
            this.machineShape = machineShape;
            this.securityCraftModules = securityCraftModules;
            this.interfaceMenu = interfaceMenu;
        }

        Result prove(Object store) {
            if (invalid != null) return refused(invalid);
            if (checked.containsKey(store)) return checked.get(store);
            try {
                if (!initialized) {
                    if (entityContainer == null) {
                        if (!(owner instanceof BlockEntity block) || !isLive(block)) {
                            throw new Rejected(Refusal.OWNER_NOT_CURRENT);
                        }
                        if (kitchen == null) inspectFields(block);
                        else collectHeld(kitchenStore(block), 0);
                    } else {
                        held.put(entityContainer, true);
                        if (bodyArmor != null) held.put(bodyArmor, true);
                    }
                    initialized = true;
                }
                List<Cell> cells = expand(store, 0);
                Result result = new Result(cells, null);
                checked.put(store, result);
                return result;
            } catch (Rejected refusal) {
                Result result = refused(refusal.reason);
                checked.put(store, result);
                return result;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
                invalid = Refusal.READ_FAILED;
                reporter.accept(failure);
                return refused(invalid);
            }
        }

        private void inspectFields(BlockEntity block) throws ReflectiveOperationException, Rejected {
            int fields = 0;
            for (Class<?> at = block.getClass(); at != BlockEntity.class; at = at.getSuperclass()) {
                for (Field field : at.getDeclaredFields()) {
                    Class<?> type = field.getType();
                    if (Modifier.isStatic(field.getModifiers()) || !(IItemHandler.class.isAssignableFrom(type)
                            || Container.class.isAssignableFrom(type))) continue;
                    if (++fields > MAX_FIELDS) throw new Rejected(Refusal.LIMIT);
                    if (!field.trySetAccessible()) throw new Rejected(Refusal.INACCESSIBLE_FIELD);
                    Object value;
                    try {
                        value = fieldReader.read(field, block);
                    } catch (IllegalAccessException inaccessible) {
                        throw new Rejected(Refusal.INACCESSIBLE_FIELD);
                    }
                    collectHeld(value, 0);
                }
            }
            for (ItemStackHandler store : TitaniumMachineStores.of(block)) collectHeld(store, 0);
        }

        private void collectHeld(Object value, int depth) throws ReflectiveOperationException, Rejected {
            if (value == null || held.containsKey(value)) return;
            if (depth >= MAX_WRAPPER_DEPTH || held.size() >= MAX_CELLS) throw new Rejected(Refusal.LIMIT);
            held.put(value, true);
            Class<?> type = value.getClass();
            if (type == InvWrapper.class) {
                collectHeld(((InvWrapper) value).getInv(), depth + 1);
            } else if (type == RangedWrapper.class) {
                collectHeld(readField(type, "compose", value), depth + 1);
            } else if (type == CombinedInvWrapper.class) {
                Object[] parts = (Object[]) readField(type, "itemHandler", value);
                if (parts.length > MAX_CELLS) throw new Rejected(Refusal.LIMIT);
                for (Object part : parts) collectHeld(part, depth + 1);
            }
        }

        private List<Cell> expand(Object value, int depth) throws ReflectiveOperationException, Rejected {
            if (value == null) throw new Rejected(Refusal.UNKNOWN_STORE);
            if (depth >= MAX_WRAPPER_DEPTH || windows.size() >= MAX_CELLS) throw new Rejected(Refusal.LIMIT);
            List<Cell> cached = windows.get(value);
            if (cached != null) return cached;
            Class<?> type = value.getClass();
            List<Cell> cells;
            if (type == InvWrapper.class) {
                cells = expand(((InvWrapper) value).getInv(), depth + 1);
            } else if (type == RangedWrapper.class) {
                int first = (int) readField(type, "minSlot", value);
                int size = ((RangedWrapper) value).getSlots();
                List<Cell> all = expand(readField(type, "compose", value), depth + 1);
                if (first < 0 || size < 1 || first > all.size() || size > all.size() - first) {
                    throw new Rejected(Refusal.INVALID_WINDOW);
                }
                cells = List.copyOf(all.subList(first, first + size));
            } else if (type == CombinedInvWrapper.class) {
                cells = combinedCells((CombinedInvWrapper) value, depth);
            } else {
                Leaf leaf = leaf(value);
                cells = new ArrayList<>(leaf.size());
                for (int index = 0; index < leaf.size(); index++) cells.add(new Cell(leaf, index));
                cells = List.copyOf(cells);
            }
            windows.put(value, cells);
            return cells;
        }

        private List<Cell> combinedCells(CombinedInvWrapper wrapper, int depth)
                throws ReflectiveOperationException, Rejected {
            Object[] parts = (Object[]) readField(CombinedInvWrapper.class, "itemHandler", wrapper);
            int[] ends = (int[]) readField(CombinedInvWrapper.class, "baseIndex", wrapper);
            if (parts.length < 1 || parts.length > MAX_CELLS || parts.length != ends.length) {
                throw new Rejected(Refusal.INVALID_WINDOW);
            }
            List<Cell> cells = new ArrayList<>();
            for (int part = 0; part < parts.length; part++) {
                List<Cell> section = expand(parts[part], depth + 1);
                if (section.size() > MAX_CELLS - cells.size()) throw new Rejected(Refusal.LIMIT);
                cells.addAll(section);
                if (ends[part] != cells.size()) throw new Rejected(Refusal.INVALID_WINDOW);
            }
            if (wrapper.getSlots() != cells.size()) throw new Rejected(Refusal.INVALID_WINDOW);
            return List.copyOf(cells);
        }

        private Leaf leaf(Object value) throws ReflectiveOperationException, Rejected {
            Kind kind;
            int size;
            Object contents;
            boolean moduleStore = securityCraftModules && SecurityCraftOwnedScreens.knownModuleStore(value, owner);
            boolean conduitStore = machineShape == null && EnderIoConduitStore.isKeptBy(value, owner);
            if (!moduleStore && !conduitStore && !held.containsKey(value)) return ownListLeaf(value);
            if (value == bodyArmor) {
                if (!(owner instanceof AbstractHorse horse) || horse.getBodyArmorAccess() != bodyArmor
                        || bodyArmor.getContainerSize() != 1) throw new Rejected(Refusal.UNKNOWN_STORE);
                // This container reads the horse's BODY equipment cell directly.
                return new Leaf(value, Kind.CONTAINER, 1, owner, value);
            }
            if (interfaceMenu && value.getClass().getName().equals(EXPORT_ITEM_VIEW)) {
                var leaf = interfaceExportLeaf((BlockEntity) owner, value);
                registerLeaf(leaf);
                return leaf;
            }
            if (machineShape == null && owner instanceof BlockEntity) {
                var generator = CoalGeneratorStore.leaf(owner, value);
                if (generator != null) {
                    registerLeaf(generator);
                    return generator;
                }
            }
            if (moduleStore) {
                kind = Kind.HANDLER;
                contents = SecurityCraftOwnedScreens.moduleContents(owner);
                if (!(contents instanceof NonNullList<?> modules) || modules.getClass() != NonNullList.class) {
                    throw new Rejected(Refusal.UNKNOWN_STORE);
                }
                size = modules.size();
                if (size < 1 || size > MAX_CELLS) throw new Rejected(Refusal.LIMIT);
                if (((IItemHandler) value).getSlots() != size) throw new Rejected(Refusal.INVALID_WINDOW);
            } else if (kitchen != null) {
                Class<?> type = value.getClass();
                String declaringOwner = kitchen.equals("Cabinet") ? "Counter" : kitchen;
                String nativeLeaf = KITCHEN + "block.entity." + declaringOwner + "BlockEntity$1";
                boolean nativeSubclass = type.getName().equals(nativeLeaf);
                Class<?> base = nativeSubclass ? type.getSuperclass() : type;
                if (!isBalmContainerClass(base)
                        || (nativeSubclass && readField(type, "this$0", value) != owner)
                        || !isPlainLeaf(value, base, CONTAINER_ACCESS, owner)) {
                    throw new Rejected(Refusal.UNKNOWN_STORE);
                }
                kind = Kind.CONTAINER;
                contents = readField(base, "items", value);
                if (contents == null || contents.getClass() != NonNullList.class) {
                    throw new Rejected(Refusal.UNKNOWN_STORE);
                }
                size = ((NonNullList<?>) contents).size();
                boolean validSize = switch (kitchen) {
                    case "Oven" -> size == 20;
                    case "Fridge", "FruitBasket" -> size == 27;
                    case "SpiceRack" -> size == 9;
                    default -> size == 27 || size == 54;
                };
                if (!validSize) throw new Rejected(Refusal.INVALID_WINDOW);
            } else if (value instanceof ItemStackHandler handler
                // The library base alone cannot prove the concrete consumer's field and native slot mapping.
                    && !hasNamedType(handler.getClass(), FORGEENDERTECH_TILE_INVENTORY)
                    && isPlainLeaf(handler, ItemStackHandler.class, HANDLER_ACCESS, owner)) {
                kind = Kind.HANDLER;
                size = handler.getSlots();
                contents = readField(ItemStackHandler.class, "stacks", handler);
            } else if (machineShape == null && owner instanceof BlockEntity block
                    && value instanceof ItemStackHandler named
                    && (conduitStore || NamedMachineStores.KNOWN.namesStore(named, owner)
                            || TitaniumMachineStores.lists(block, named))) {
                kind = Kind.HANDLER;
                size = named.getSlots();
                contents = readField(ItemStackHandler.class, "stacks", named);
            } else if (value instanceof SimpleContainer container
                    && isPlainLeaf(container, SimpleContainer.class, CONTAINER_ACCESS, owner)) {
                kind = Kind.CONTAINER;
                size = container.getContainerSize();
                contents = readField(SimpleContainer.class, "items", container);
            } else if (machineShape != null && owner instanceof BlockEntity
                    && value instanceof SimpleContainer container
                    && machineShape.leaves().contains(value.getClass().getName())
                    && hasInheritedMachineContainerReads(value.getClass())) {
                kind = Kind.CONTAINER;
                size = container.getContainerSize();
                contents = readField(SimpleContainer.class, "items", container);
            } else if (value == entityContainer && value == owner && value instanceof ContainerEntity container) {
                kind = Kind.CONTAINER;
                size = container.getContainerSize();
                contents = container.getItemStacks();
            } else {
                throw new Rejected(Refusal.UNKNOWN_STORE);
            }
            // The plain implementations read this exact list. A subclass can forward to a different inventory.
            if (contents == null || contents.getClass() != NonNullList.class) throw new Rejected(Refusal.UNKNOWN_STORE);
            if (size < 1 || size > MAX_CELLS) throw new Rejected(Refusal.LIMIT);
            var leaf = new Leaf(value, kind, size, owner, contents);
            registerLeaf(leaf);
            return leaf;
        }

        /**
         * NeoForge's own store, laid over a list the block keeps its items in. Some screens make such a store each
         * time they open. The store is then nobody's field, but each of its cells is a cell of the block's own list.
         * Some crafting tables put their list into vanilla's grid instead.
         */
        private Leaf ownListLeaf(Object value) throws ReflectiveOperationException, Rejected {
            boolean grid = NamedMachineStores.isGridOfAKeptList(value, owner);
            if (!grid && value.getClass() != ItemStackHandler.class || entityContainer != null || kitchen != null
                    || machineShape != null || securityCraftModules || !(owner instanceof BlockEntity block)
                    || !((grid ? readField(TransientCraftingContainer.class, "items", value)
                            : readField(ItemStackHandler.class, "stacks", value)) instanceof NonNullList<?> list)
                    || list.getClass() != NonNullList.class || !holdsList(block, list, fieldReader)) {
                throw new Rejected(Refusal.NO_OWNER_FIELD);
            }
            if (list.isEmpty() || list.size() > MAX_CELLS) throw new Rejected(Refusal.LIMIT);
            var leaf = new Leaf(list, Kind.HANDLER, list.size(), owner, list, cell -> (ItemStack) list.get(cell));
            registerLeaf(leaf);
            return leaf;
        }

        private void registerLeaf(Leaf leaf) throws Rejected {
            Object value = leaf.identity();
            Object contents = leaf.contentsIdentity();
            Object previous = leavesByContents.putIfAbsent(contents, value);
            if (previous != null && previous != value) throw new Rejected(Refusal.SHARED_LEAF);
            if (owner instanceof BlockEntity block) {
                register(value, value.getClass(), block);
                if (contents != value) register(contents, value.getClass(), block);
            }
        }
    }

    /** Whether one of the block's own fields is exactly this list. False when they cannot all be read. */
    static boolean keepsList(BlockEntity block, Object list) {
        try {
            return list != null && holdsList(block, list, Field::get);
        } catch (Rejected unreadable) {
            return false;
        }
    }

    private static boolean holdsList(BlockEntity block, Object list, OwnerFieldReader reader) throws Rejected {
        int fields = 0;
        for (Class<?> at = block.getClass(); at != BlockEntity.class; at = at.getSuperclass()) {
            for (Field field : at.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != NonNullList.class) continue;
                if (++fields > MAX_FIELDS) throw new Rejected(Refusal.LIMIT);
                if (!field.trySetAccessible()) throw new Rejected(Refusal.INACCESSIBLE_FIELD);
                try {
                    if (reader.read(field, block) == list) return true;
                } catch (IllegalAccessException inaccessible) {
                    throw new Rejected(Refusal.INACCESSIBLE_FIELD);
                }
            }
        }
        return false;
    }

    private static Leaf interfaceExportLeaf(BlockEntity owner, Object value)
            throws ReflectiveOperationException, Rejected {
        Class<?> ownerType = owner.getClass();
        Class<?> viewType = value.getClass();
        Class<?> adapterType = viewType.getSuperclass();
        if (!ownerType.getName().equals(INTERFACE_OWNER)
                || readField(ownerType, "exportedResourcesAsContainer", owner) != value
                || !adapterType.getName().equals(REFINED_STORAGE + "support.resource.AbstractResourceContainerContainerAdapter")
                || !(value instanceof Container view)) throw new Rejected(Refusal.UNKNOWN_STORE);
        Object exported = readField(ownerType, "exportedResources", owner);
        if (exported == null || !exported.getClass().getName().equals(EXPORTED_RESOURCES)
                || readField(viewType, "this$0", view) != exported
                || readField(adapterType, "container", view) != exported) throw new Rejected(Refusal.UNKNOWN_STORE);
        Class<?> resourceContainer = exported.getClass().getSuperclass();
        if (!resourceContainer.getName().equals(RESOURCE_CONTAINER)
                || !(readField(resourceContainer, "slots", exported) instanceof Object[] slots)
                || slots.length != INTERFACE_EXPORT_CELLS || slots.length != view.getContainerSize()) {
            throw new Rejected(Refusal.UNKNOWN_STORE);
        }
        Class<?> amountType = slots.getClass().getComponentType();
        if (!amountType.getName().equals("com.refinedmods.refinedstorage.api.resource.ResourceAmount")) {
            throw new Rejected(Refusal.UNKNOWN_STORE);
        }
        Method resource = amountType.getMethod("resource");
        Method amount = amountType.getMethod("amount");
        return new Leaf(view, Kind.CONTAINER, slots.length, owner, slots,
                index -> readInterfaceExportItem(slots[index], resource, amount));
    }

    private static ItemStack readInterfaceExportItem(Object entry, Method resource, Method amount) {
        if (entry == null) return ItemStack.EMPTY;
        try {
            Object key = resource.invoke(entry);
            // The native view's ItemStack is a mutable cache. Project only a stored ItemResource and its amount.
            if (key == null || !key.getClass().getName().equals(ITEM_RESOURCE)) return ItemStack.EMPTY;
            long count = (long) amount.invoke(entry);
            if (count < 1 || count > Integer.MAX_VALUE) {
                throw new IllegalStateException("Interface item amount is outside the ItemStack range");
            }
            return (ItemStack) key.getClass().getMethod("toItemStack", long.class).invoke(key, count);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not read the Interface item cell", failure);
        }
    }

    static boolean hasInheritedMachineContainerReads(Class<?> type) {
        for (Class<?> at = type; at != SimpleContainer.class; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && MACHINE_CONTAINER_READS.contains(method.getName())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isPlainLeaf(Object leaf, Class<?> base, Set<String> access, Object owner)
            throws ReflectiveOperationException, Rejected {
        int fields = 0;
        for (Class<?> at = leaf.getClass(); at != base; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && access.contains(method.getName())) return false;
            }
            for (Field field : at.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (++fields > MAX_FIELDS) throw new Rejected(Refusal.LIMIT);
                if (field.getType().isPrimitive()) continue;
                if (!field.trySetAccessible()) throw new Rejected(Refusal.INACCESSIBLE_FIELD);
                Object held = field.get(leaf);
                if (held != null && held != owner && !plainValue(held)) return false;
            }
        }
        return true;
    }

    private static boolean plainValue(Object value) {
        return value instanceof String || value instanceof Boolean || value instanceof Character
                || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof Float || value instanceof Double || value instanceof Enum<?>;
    }

    private static Object readField(Class<?> type, String name, Object target)
            throws ReflectiveOperationException, Rejected {
        Field field = type.getDeclaredField(name);
        if (!field.trySetAccessible()) throw new Rejected(Refusal.INACCESSIBLE_FIELD);
        return field.get(target);
    }

    static Object readMachineMenuField(Class<?> type, String name, Object target)
            throws ReflectiveOperationException {
        try {
            return readField(type, name, target);
        } catch (Rejected inaccessible) {
            throw new IllegalAccessException(type.getName() + "." + name);
        }
    }

    /** Whether a proven screen reads a block's own list through a store that was made for the screen. */
    public static boolean readsOwnList(MenuPhysicalBacking backing) {
        return backing.slots().stream().anyMatch(slot -> slot.access()
                .filter(access -> access.backingIdentity() instanceof NonNullList).isPresent());
    }

    static boolean isLive(BlockEntity owner) {
        Level level = owner.getLevel();
        return level != null && !owner.isRemoved() && level.hasChunkAt(owner.getBlockPos())
                && level.getBlockEntity(owner.getBlockPos()) == owner;
    }

    private static void registerPackagePort(ItemStackHandler handler, Object contents, BlockEntity owner)
            throws Rejected {
        boolean addedHandler = register(handler, handler.getClass(), owner, PACKAGE_PORT_REGISTRY);
        try {
            register(contents, handler.getClass(), owner, PACKAGE_PORT_REGISTRY);
        } catch (Rejected refusal) {
            if (addedHandler) PACKAGE_PORT_REGISTRY.remove(new StoreReference(handler, null));
            throw refusal;
        }
    }

    private static void register(Object store, Class<?> leafClass, BlockEntity owner) throws Rejected {
        register(store, leafClass, owner, REGISTRY);
    }

    private static boolean register(Object store, Class<?> leafClass, BlockEntity owner,
            Map<StoreReference, Registration> registry) throws Rejected {
        StoreReference collected;
        while ((collected = (StoreReference) COLLECTED_STORES.poll()) != null) {
            REGISTRY.remove(collected);
            PACKAGE_PORT_REGISTRY.remove(collected);
        }
        StoreReference lookup = new StoreReference(store, null);
        Registration registration = registry.get(lookup);
        if (registration != null) {
            requireExclusiveOwner(registration, leafClass, owner);
            return false;
        }
        // Both allowances share a single identity check. A cell list can alias even when the handlers differ.
        var otherRegistry = registry == REGISTRY ? PACKAGE_PORT_REGISTRY : REGISTRY;
        Registration other = otherRegistry.get(lookup);
        if (other != null) {
            if (!other.expired()) {
                requireExclusiveOwner(other, leafClass, owner);
                return false;
            }
            otherRegistry.remove(lookup);
        }
        if (registry.size() >= MAX_REGISTERED) {
            var search = registry == REGISTRY ? storeSearch : portSearch;
            if (search.acquire(realMillis.getAsLong()).isPresent()) {
                registry.values().removeIf(Registration::expired);
            }
            if (registry.size() >= MAX_REGISTERED) {
                limitWarning.acquire().ifPresent(permit -> LOGGER.warn(
                        "All {} places for the inventories of modded blocks are taken; items moved in the block at {}"
                                + " can have no entry until some of those blocks unload ({} warnings suppressed)",
                        MAX_REGISTERED, owner.getBlockPos(), permit.suppressedSinceLastEmission()));
                throw new Rejected(Refusal.LIMIT);
            }
        }
        registry.put(new StoreReference(store, COLLECTED_STORES), new Registration(owner));
        return true;
    }

    private static void requireExclusiveOwner(Registration registration, Class<?> leafClass, BlockEntity owner)
            throws Rejected {
        registration.owners.removeIf(reference -> {
            BlockEntity previous = reference.get();
            return previous == null || !isLive(previous);
        });
        if (registration.saturated) throw new Rejected(Refusal.SHARED_LEAF);
        boolean knownOwner = registration.owners.stream().anyMatch(reference -> reference.get() == owner);
        if (!knownOwner && registration.owners.size() < MAX_OWNERS_PER_STORE) {
            registration.owners.add(new WeakReference<>(owner));
        } else if (!knownOwner) {
            registration.saturated = true;
        }
        if (!registration.saturated && registration.owners.size() == 1) return;
        BlockEntity first = registration.owners.stream().map(WeakReference::get)
                .filter(other -> other != null && other != owner).findFirst().orElse(null);
        if (first != null) {
            sharedWarning.acquire().ifPresent(permit -> LOGGER.warn(
                    "Shared inventory leaf {} at {} and {}; refusing custody ({} warnings suppressed)",
                    leafClass.getName(), first.getBlockPos(), owner.getBlockPos(), permit.suppressedSinceLastEmission()));
        }
        throw new Rejected(Refusal.SHARED_LEAF);
    }

    private static long millisSinceStart() { return (System.nanoTime() - STARTED) / 1_000_000L; }

    static int registeredCount() { return REGISTRY.size(); }

    /** The places that no other store can have now, for stores and for Create's package ports, and the limit. */
    public record PlacesTaken(int stores, int packagePorts, int limit) {}

    /**
     * For the status command, on the server thread. It only counts; a place is freed only when one is needed. Null when a
     * block can't be looked up.
     */
    public static PlacesTaken placesTaken() {
        try {
            return new PlacesTaken(taken(REGISTRY), taken(PACKAGE_PORT_REGISTRY), MAX_REGISTERED);
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /** Not those of a store that is gone, or whose blocks are. A store that too many blocks share keeps its place. */
    private static int taken(Map<StoreReference, Registration> registry) {
        return (int) registry.entrySet().stream()
                .filter(entry -> entry.getKey().get() != null && !entry.getValue().expired()).count();
    }

    private static Result refused(Refusal refusal) { return new Result(List.of(), refusal); }

    private static final class Registration {
        final List<WeakReference<BlockEntity>> owners = new ArrayList<>(1);
        boolean saturated;

        Registration(BlockEntity owner) { owners.add(new WeakReference<>(owner)); }

        boolean expired() {
            return !saturated && owners.stream().noneMatch(reference -> {
                BlockEntity owner = reference.get();
                return owner != null && isLive(owner);
            });
        }
    }

    private static final class StoreReference extends WeakReference<Object> {
        private final int hash;

        StoreReference(Object store, ReferenceQueue<Object> queue) {
            super(store, queue);
            hash = System.identityHashCode(store);
        }

        @Override
        public int hashCode() { return hash; }

        @Override
        public boolean equals(Object other) {
            Object store = get();
            return this == other || store != null && other instanceof StoreReference reference
                    && reference.get() == store;
        }
    }

    private static final class Rejected extends Exception {
        final Refusal reason;

        Rejected(Refusal reason) {
            super(reason.name(), null, false, false);
            this.reason = reason;
        }
    }
}
