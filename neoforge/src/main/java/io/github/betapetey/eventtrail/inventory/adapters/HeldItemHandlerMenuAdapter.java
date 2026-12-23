package io.github.betapetey.eventtrail.inventory.adapters;

import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismHeldChest;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.neoforge.items.ComponentItemHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerCopySlot;
import net.neoforged.neoforge.items.SlotItemHandler;
import org.apache.logging.log4j.LogManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

/**
 * Proves that every storage slot reaches one native backing (a component store or an item container)
 * on a stack in the opener's own inventory.
 * The registry gives mod-specific adapters precedence over this route.
 */
public final class HeldItemHandlerMenuAdapter implements MenuTransactionAdapter {
    private static final int LAST_HELD_SLOT = 40;
    private static final int PLAYER_CELL = -1;
    private static final int GHOST_CELL = -2;
    private static final String ROUTERS = "me.desht.modularrouters.";
    private static final String MODULE_MENU = ROUTERS + "container.ModuleMenu";
    private static final String AUGMENT_HANDLER = ROUTERS + "container.handler.AugmentHandler";
    private static final String FILTER_HANDLER = ROUTERS + "container.handler.BaseModuleHandler$ModuleFilterHandler";
    private static final String LOCATOR = ROUTERS + "util.MFLocator";
    private static final ResourceLocation AUGMENTS = ResourceLocation.fromNamespaceAndPath("modularrouters", "augments");
    private static final int FILTER_COUNT = 9;
    private static final int AUGMENT_COUNT = 4;
    private static final int PLAYER_START = FILTER_COUNT + AUGMENT_COUNT;
    private static final int HOTBAR_START = PLAYER_START + 27;
    private static final int MODULE_MENU_SIZE = HOTBAR_START + 9;
    private static final String IE_GUI = "blusunrize.immersiveengineering.common.gui.";
    private static final String SC_INVENTORY = "net.geforcemods.securitycraft.inventory.";
    private static final int PLAYER_INVENTORY_CELLS = 36;
    private static final String BELT_MENU = "reliquary.common.gui.MobCharmBeltMenu";
    private static final String BELT_SLOT = "reliquary.common.gui.SlotMobCharm";
    private static final ResourceLocation BELT_ITEM = ResourceLocation.fromNamespaceAndPath("reliquary", "mob_charm_belt");
    private static final int PLAYER_MENU_SLOTS = 36;
    private static final int HOTBAR_SLOTS = 9;
    private static final Set<String> SLOT_ACCESS = Set.of("getItemHandler", "getSlotIndex", "getItem",
            "set", "setByPlayer", "remove", "safeInsert", "safeTake", "tryRemove", "getStackCopy", "setStackCopy");
    private static final Set<String> HANDLER_ACCESS = Set.of("getSlots", "getStackInSlot", "setStackInSlot",
            "insertItem", "extractItem", "getContents", "getStackFromContents", "updateContents");
    private static final Field PARENT = declaredField(ComponentItemHandler.class, "parent");
    private static final Field INNER_SLOT = declaredField(ItemHandlerCopySlot.class, "slotItemHandler");
    private static final AtomicBoolean WARNED = new AtomicBoolean();
    private static final ClassValue<Optional<ModuleFields>> MODULE_FIELDS = new ClassValue<>() {
        @Override
        protected Optional<ModuleFields> computeValue(Class<?> menuType) {
            try {
                return Optional.of(ModuleFields.read(menuType));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                warnOnce(failure.getClass().getSimpleName());
                return Optional.empty();
            }
        }
    };

    // The close path refreshes the target without a click token. Keep the opening identities available there,
    // using weak references because a slot can reach its inventory, opener and menu.
    private final Map<AbstractContainerMenu, ModuleBinding> moduleBindings =
            Collections.synchronizedMap(new WeakHashMap<>());

    record HeldMenuShape(Set<String> accessMenus, Set<String> prefixMenus, String itemNamespace) {}

    static final HeldMenuShape IMMERSIVE_ENGINEERING_HELD_MENUS = new HeldMenuShape(
            Set.of("blusunrize.immersiveengineering.common.gui.ToolboxMenu",
                    "blusunrize.immersiveengineering.common.gui.RevolverContainer"),
            Set.of("blusunrize.immersiveengineering.common.gui.RevolverContainer"), "immersiveengineering");

    private final HeldMenuShape shape;

    public HeldItemHandlerMenuAdapter() {
        this(IMMERSIVE_ENGINEERING_HELD_MENUS);
    }

    HeldItemHandlerMenuAdapter(HeldMenuShape shape) {
        this.shape = Objects.requireNonNull(shape);
    }

    @Override public String adapterId() { return "eventtrail-held-item-handler-1"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        return prove(context, true) == null ? AdapterMatch.NO_MATCH : AdapterMatch.SUPPORTED;
    }

    @Override
    public Optional<BooleanSupplier> captureActionGuard(MenuAdapterContext context) {
        if (context == null || !isModuleMenu(context.menu())) return Optional.empty();
        long commandMark = CommandEntryCount.count();
        return Optional.of(() -> !CommandPresence.inCommand() && CommandEntryCount.count() == commandMark
                && prove(context) != null);
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        try {
            Proof proof = prove(context);
            if (proof == null) return Optional.empty();

            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(proof.slots().length);
            for (int index = 0; index < proof.slots().length; index++) {
                Slot slot = proof.slots()[index];
                int cell = proof.cells()[index];
                if (cell < 0) {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, roleOf(cell), Optional.empty()));
                } else {
                    MenuSlotAccess access = new MenuSlotAccess(proof.backing(), cell, () -> proof.reader().apply(cell));
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                            Optional.of(access)));
                }
            }
            return Optional.of(new MenuPhysicalBacking.Description(proof.backing(),
                    List.of(new MenuPhysicalBacking.Backing(proof.backing(), proof.size(), proof.reader())),
                    declared, accessItemId(context.menu(), proof.stack()) != null, proof.ownershipMembers()));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        try {
            if (context != null && isModuleMenu(context.menu()) && CommandPresence.inCommand()) return Optional.empty();
            Proof proof = prove(context);
            if (proof == null) return Optional.empty();

            return Optional.of(heldTarget(context.player(), proof));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Captures portable access for every proven screen of an item in either hand. The native Immersive Engineering
     * routes and Reliquary's Mob Charm Belt also have to match their named item, slots and cell count.
     * The transaction backing separately retains the exact store, stack and slot bindings for both access boundaries.
     */
    public Optional<HeldAccess> captureHeldAccess(MenuAdapterContext context) {
        try {
            NativeAccess route = switch (context.menu().getClass().getName()) {
                case IE_GUI + "ToolboxMenu" -> NativeAccess.TOOLBOX;
                case IE_GUI + "RevolverContainer" -> NativeAccess.SPEEDLOADER;
                default -> null;
            };
            boolean belt = isReliquaryBeltMenu(context.menu());

            Proof proof = prove(context);
            if (proof == null) return Optional.empty();
            ItemStack stack = proof.stack();
            String itemId = BuiltInRegistries.ITEM.getResourceKey(stack.getItem())
                    .map(ResourceKey::location).map(Object::toString).orElse(null);
            if (itemId == null) return Optional.empty();
            if (belt) {
                if (!BELT_ITEM.toString().equals(itemId)) return Optional.empty();
            } else if (route != null) {
                if (route == NativeAccess.SPEEDLOADER && NativeAccess.REVOLVER.itemId().equals(itemId)) {
                    route = NativeAccess.REVOLVER;
                }
                if (!route.itemId().equals(itemId) || !route.covers(proof)) return Optional.empty();
                for (int i = 0; i < proof.slots().length; i++) {
                    if (proof.cells()[i] != PLAYER_CELL
                            && !route.slotClass().equals(proof.slots()[i].getClass().getName())) return Optional.empty();
                }
            }

            ServerPlayer player = context.player();
            Inventory inventory = player.getInventory();
            int heldSlot = proof.heldSlot();
            BooleanSupplier guard = () -> (heldSlot == inventory.selected || heldSlot == LAST_HELD_SLOT)
                    && inventory.getItem(heldSlot) == stack && context.menu().stillValid(player);
            if (!guard.getAsBoolean()) return Optional.empty();

            return Optional.of(new HeldAccess(new MenuAccessTarget(heldTarget(player, proof), itemId, true), guard, proof));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static ContainerTarget heldTarget(ServerPlayer player, Proof proof) {
        BlockPos position = player.blockPosition();
        return new ContainerTarget(player.level().dimension().location().toString(),
                position.getX(), position.getY(), position.getZ(),
                DisplayNameResolver.itemContainerLabel(proof.stack()), AccessKind.PORTABLE_MENU,
                BackingContextKind.ITEM_BOUND, "eventtrail:held-item:" + player.getUUID() + ":" + proof.heldSlot());
    }

    /**
     * One visit to the screen of an item in a hand. The visit can also end because the item used itself up, as Force
     * Craft's Spoils Bag does on the tick after its last item was taken: at the last look it was there with every shown
     * cell empty, and now it is gone. A click that lifts or throws the item empties the opened stack too, so the look
     * after each click finds it gone and that visit is not such a one.
     */
    public static final class HeldAccess {
        private final MenuAccessTarget target;
        private final BooleanSupplier nativeGuard;
        private final Proof proof;
        private boolean spent;
        /** The emptied item as the last look found it. Read only once it has used itself up. */
        private InventoryItemIdentity spentItem;
        private int spentCount;

        private HeldAccess(MenuAccessTarget target, BooleanSupplier nativeGuard, Proof proof) {
            this.target = target;
            this.nativeGuard = nativeGuard;
            this.proof = proof;
            look();
        }

        public MenuAccessTarget target() { return target; }
        public BooleanSupplier nativeGuard() { return nativeGuard; }

        /** Called at the opening and after each of the opener's clicks. */
        public void look() {
            spent = false;
            try {
                if (proof.stack().isEmpty()) return;
                for (int cell = 0; cell < proof.size(); cell++) {
                    if (!proof.reader().apply(cell).isEmpty()) return;
                }
                spentItem = InventoryItemIdentity.of(proof.stack());
                spentCount = proof.stack().getCount();
                spent = true;
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                warnOnce(failure.getClass().getSimpleName());
            }
        }

        public boolean usedItselfUp() { return spent && proof.stack().isEmpty(); }

        /** What the player's inventory held at the last click, less the item that has used itself up since. */
        public Map<InventoryItemIdentity, Long> withoutTheUsedUpItem(Map<InventoryItemIdentity, Long> totals) {
            var rest = new HashMap<>(totals);
            rest.merge(spentItem, (long) -spentCount, Long::sum);
            return rest;
        }
    }

    /** The Revolver's store has 21 cells (javap, pinned Immersive Engineering 12.4.2-194); its menu shows a leading part. */
    private static final int REVOLVER_STORE_CELLS = 21;

    /** {@code cells} is the exact number of shown cells, or -1 for a leading part (at least one) of the Revolver's store. */
    private record NativeAccess(String itemId, String slotClass, int cells) {
        private static final NativeAccess TOOLBOX =
                new NativeAccess("immersiveengineering:toolbox", IE_GUI + "IESlot$ContainerCallback", 23);
        private static final NativeAccess SPEEDLOADER =
                new NativeAccess("immersiveengineering:speedloader", IE_GUI + "IESlot$Bullet", 8);
        private static final NativeAccess REVOLVER =
                new NativeAccess("immersiveengineering:revolver", IE_GUI + "IESlot$Bullet", -1);

        private boolean covers(Proof proof) {
            if (!(proof.backing() instanceof ComponentItemHandler handler)) return false;
            if (cells >= 0) return proof.size() == cells && handler.getSlots() == cells;
            return proof.size() >= 1 && proof.size() < REVOLVER_STORE_CELLS
                    && handler.getSlots() == REVOLVER_STORE_CELLS;
        }
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        // Access-point key (holder and slot, not the item), declared durable because ACTION_SCOPED admits only durable.
        try {
            Proof proof = prove(context);
            if (proof == null) return Optional.empty();

            ResourceLocation itemId = accessItemId(context.menu(), proof.stack());
            if (itemId == null) return Optional.empty();
            return Optional.of(new MenuAccessTarget(heldTarget(context.player(), proof), itemId.toString()));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private ResourceLocation accessItemId(AbstractContainerMenu menu, ItemStack stack) {
        if (isReliquaryBeltMenu(menu)) {
            return BELT_ITEM.equals(BuiltInRegistries.ITEM.getKey(stack.getItem())) ? BELT_ITEM : null;
        }
        if (!isNamed(menu, shape.accessMenus())) return null;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return isInItemNamespace(id) ? id : null;
    }

    private boolean isInItemNamespace(ResourceLocation id) {
        return shape.itemNamespace().equals(id.getNamespace());
    }

    public static boolean isReliquaryBeltMenu(AbstractContainerMenu menu) {
        return BELT_MENU.equals(menu.getClass().getName());
    }

    private static boolean isNamed(AbstractContainerMenu menu, Set<String> names) {
        return names.contains(menu.getClass().getName());
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        if (context == null || context.player() == null || slot == null) return InventorySlotRole.UNKNOWN;
        try {
            Inventory inventory = context.player().getInventory();
            if (!isModuleMenu(context.menu()) && inventory != null && slot.container == inventory) {
                return InventorySlotRole.PLAYER;
            }
            Proof proof = prove(context);
            if (proof != null && index >= 0 && index < proof.slots().length && proof.slots()[index] == slot) {
                return roleOf(proof.cells()[index]);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
        }
        return InventorySlotRole.UNKNOWN;
    }

    private static InventorySlotRole roleOf(int cell) {
        return switch (cell) {
            case PLAYER_CELL -> InventorySlotRole.PLAYER;
            case GHOST_CELL -> InventorySlotRole.GHOST_FILTER;
            default -> InventorySlotRole.STORAGE;
        };
    }

    private Proof prove(MenuAdapterContext context) {
        return prove(context, false);
    }

    private Proof prove(MenuAdapterContext context, boolean opening) {
        try {
            if (context == null || context.player() == null || context.menu() == null) return null;
            ServerPlayer player = context.player();
            AbstractContainerMenu menu = context.menu();
            if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                    || player.containerMenu != menu) return null;

            Inventory inventory = player.getInventory();
            int menuSize = menu.slots.size();
            if (inventory == null || inventory.getClass() != Inventory.class
                    || menuSize < 1 || menuSize > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) return null;

            Slot[] slots = menu.slots.toArray(new Slot[menuSize]);
            if (isModuleMenu(menu)) return proveModule(player, inventory, menu, slots, opening);
            SecurityCraftMenu nativeMenu = securityCraftMenu(menu);
            if (nativeMenu != null) return nativeMenu.prove(menu, player, inventory, slots);
            if (isReliquaryBeltMenu(menu)) return proveBelt(player, menu, inventory, slots);
            if (isMekanismChestMenu(menu)) return proveMekanismChest(player, menu, slots);
            if (PARENT == null || INNER_SLOT == null) {
                warnOnce(PARENT == null ? "ComponentItemHandler.parent" : "ItemHandlerCopySlot.slotItemHandler");
                return null;
            }

            int[] cells = new int[slots.length];
            ComponentItemHandler handler = null;
            boolean[] represented = null;
            int representedCount = 0;
            for (int index = 0; index < slots.length; index++) {
                Slot slot = slots[index];
                if (slot == null) return null;
                if (slot.container == inventory) {
                    cells[index] = PLAYER_CELL;
                    continue;
                }

                SlotItemHandler inner = nativeHandlerSlot(slot);
                if (inner == null || !(inner.getItemHandler() instanceof ComponentItemHandler candidate)) return null;
                if (handler == null) {
                    if (!nativeAccess(candidate.getClass(), ComponentItemHandler.class, HANDLER_ACCESS)) return null;
                    int size = candidate.getSlots();
                    if (size < 1 || size > menuSize) return null;
                    handler = candidate;
                    represented = new boolean[size];
                } else if (handler != candidate) {
                    return null;
                }

                int cell = inner.getSlotIndex();
                if (cell < 0 || cell >= represented.length || represented[cell]) return null;
                represented[cell] = true;
                representedCount++;
                cells[index] = cell;
            }

            if (handler == null || !(PARENT.get(handler) instanceof ItemStack stack) || stack.isEmpty()) return null;
            int heldSlot = uniqueInventorySlot(inventory, stack);
            if (heldSlot == PLAYER_CELL) return null;
            if (representedCount != represented.length && !coversNamedPrefix(menu, stack, represented, representedCount)) {
                return null;
            }
            return new Proof(handler, stack, heldSlot, slots, cells, representedCount,
                    handler::getStackInSlot, List.of(handler, stack));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Reliquary 2.0.81.1579: MobCharmBeltMenu holds the opened stack. Its leading SlotMobCharm cells each
     * point to that same stack and route their indices into its CONTAINER component. The handler is
     * recreated as packed contents grow or compact, so the stack anchors the store across both captures.
     */
    private static Proof proveBelt(ServerPlayer player, AbstractContainerMenu menu, Inventory inventory, Slot[] slots)
            throws IllegalAccessException {
        int storage = slots.length - PLAYER_MENU_SLOTS;
        if (storage < 1 || player.serverLevel().getEntity(player.getUUID()) != player) return null;
        Field menuBelt = declaredField(menu.getClass(), "belt");
        if (menuBelt == null || !(menuBelt.get(menu) instanceof ItemStack belt) || belt.isEmpty()
                || !BELT_ITEM.equals(BuiltInRegistries.ITEM.getKey(belt.getItem()))) return null;
        int heldSlot = uniqueInventorySlot(inventory, belt);
        if (heldSlot == PLAYER_CELL || (heldSlot != inventory.selected && heldSlot != LAST_HELD_SLOT)) return null;
        if (beltContents(belt).getSlots() > storage) return null;

        Slot first = slots[0];
        if (first == null || !BELT_SLOT.equals(first.getClass().getName())) return null;
        Class<?> slotType = first.getClass();
        Field slotBelt = declaredField(slotType, "belt");
        Field dummyField = declaredField(slotType, "emptyInventory");
        if (slotBelt == null || dummyField == null
                || !(dummyField.get(null) instanceof SimpleContainer dummy) || dummy.getContainerSize() != 0) return null;

        int[] cells = new int[slots.length];
        for (int index = 0; index < slots.length; index++) {
            Slot slot = slots[index];
            if (slot == null || slot.index != index) return null;
            if (index < storage) {
                if (slot.getClass() != slotType || slot.container != dummy
                        || slot.getSlotIndex() != index || slotBelt.get(slot) != belt) return null;
                cells[index] = index;
            } else {
                int playerCell = (index - storage + HOTBAR_SLOTS) % PLAYER_MENU_SLOTS;
                if (slot.getClass() != Slot.class || slot.container != inventory
                        || slot.getSlotIndex() != playerCell) return null;
                cells[index] = PLAYER_CELL;
            }
        }

        return new Proof(belt, belt, heldSlot, slots, cells, storage, cell -> {
            ItemContainerContents contents = beltContents(belt);
            return cell < contents.getSlots() ? contents.getStackInSlot(cell) : ItemStack.EMPTY;
        }, List.of(belt));
    }

    /** Mekanism's Personal Chest or Personal Barrel in either hand: the item's own store holds every cell in the screen. */
    public static boolean isMekanismChestMenu(AbstractContainerMenu menu) {
        return MekanismHeldChest.MENU.equals(menu.getClass().getName());
    }

    private static Proof proveMekanismChest(ServerPlayer player, AbstractContainerMenu menu, Slot[] slots) {
        MekanismHeldChest.Store store = MekanismHeldChest.read(player, menu);
        if (store == null) return null;
        return new Proof(store.inventory(), store.item(),
                store.offhand() ? LAST_HELD_SLOT : player.getInventory().selected, slots, store.cellsBySlot(),
                store.cells().size(), store::stack, List.of(store.inventory(), store.item()));
    }

    private static ItemContainerContents beltContents(ItemStack belt) {
        return belt.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
    }

    private static int uniqueInventorySlot(Inventory inventory, ItemStack stack) {
        int heldSlot = PLAYER_CELL;
        for (int index = 0; index <= LAST_HELD_SLOT; index++) {
            if (inventory.getItem(index) != stack) continue;
            if (heldSlot != PLAYER_CELL) return PLAYER_CELL;
            heldSlot = index;
        }
        return heldSlot;
    }

    public static boolean isSecurityCraftHeldMenu(AbstractContainerMenu menu) {
        return securityCraftMenu(menu) != null;
    }

    public static boolean savesHeldContentsOnClose(AbstractContainerMenu menu) {
        return securityCraftMenu(menu) == SecurityCraftMenu.DISGUISE_MODULE;
    }

    private static SecurityCraftMenu securityCraftMenu(AbstractContainerMenu menu) {
        return switch (menu.getClass().getName()) {
            case SC_INVENTORY + "BriefcaseMenu" -> SecurityCraftMenu.BRIEFCASE;
            case SC_INVENTORY + "KeycardHolderMenu" -> SecurityCraftMenu.KEYCARD_HOLDER;
            case SC_INVENTORY + "DisguiseModuleMenu" -> SecurityCraftMenu.DISGUISE_MODULE;
            default -> null;
        };
    }

    /** SecurityCraft 1.10.2.1 uses a leading range of ordinary Container-backed slots. */
    private enum SecurityCraftMenu {
        BRIEFCASE("briefcaseInventory", "ItemContainer", "containerStack", "inventory", "$1", "briefcase", 12),
        KEYCARD_HOLDER("keycardHolderInv", "ItemContainer", "containerStack", "inventory", "$1", "keycard_holder", 5),
        DISGUISE_MODULE("inventory", "ModuleItemContainer", "module", "moduleInventory", "$AddonSlot",
                "disguise_module", 1);

        private final String menuField;
        private final String containerClass;
        private final String stackField;
        private final String listField;
        private final String slotSuffix;
        private final ResourceLocation itemId;
        private final int storageCells;

        SecurityCraftMenu(String menuField, String containerClass, String stackField, String listField,
                          String slotSuffix, String itemPath, int storageCells) {
            this.menuField = menuField;
            this.containerClass = SC_INVENTORY + containerClass;
            this.stackField = stackField;
            this.listField = listField;
            this.slotSuffix = slotSuffix;
            this.itemId = ResourceLocation.fromNamespaceAndPath("securitycraft", itemPath);
            this.storageCells = storageCells;
        }

        private Proof prove(AbstractContainerMenu menu, ServerPlayer player, Inventory inventory, Slot[] slots)
                throws IllegalAccessException {
            if (slots.length != storageCells + PLAYER_INVENTORY_CELLS) return null;
            Field backingField = declaredField(menu.getClass(), menuField);
            if (backingField == null || !backingField.getType().getName().equals(containerClass)
                    || !(backingField.get(menu) instanceof Container backing)
                    || backing.getClass() != backingField.getType()
                    || backing.getContainerSize() != storageCells) return null;

            Field parent = declaredField(backing.getClass(), stackField);
            Field items = declaredField(backing.getClass(), listField);
            if (parent == null || parent.getType() != ItemStack.class
                    || !(parent.get(backing) instanceof ItemStack stack) || stack.isEmpty()
                    || !itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()))
                    || items == null || items.getType() != NonNullList.class
                    || !(items.get(backing) instanceof NonNullList<?> contents)
                    || contents.size() != storageCells) return null;

            int heldSlot = uniqueInventorySlot(inventory, stack);
            if ((heldSlot != inventory.selected && heldSlot != LAST_HELD_SLOT) || heldSlot == PLAYER_CELL
                    || !menu.stillValid(player)) return null;

            if (this == DISGUISE_MODULE) {
                Field ownerMenu = declaredField(backing.getClass(), "menu");
                if (ownerMenu == null || ownerMenu.getType() != menu.getClass()
                        || ownerMenu.get(backing) != menu) return null;
            }

            String storageSlotClass = menu.getClass().getName() + slotSuffix;
            int[] cells = new int[slots.length];
            for (int index = 0; index < slots.length; index++) {
                Slot slot = slots[index];
                if (slot == null) return null;
                if (index < storageCells) {
                    if (slot.container != backing || !storageSlotClass.equals(slot.getClass().getName())
                            || slot.getClass().getSuperclass() != Slot.class
                            || slot.getSlotIndex() != index) return null;
                    cells[index] = index;
                } else {
                    // All three constructors add the 27 main inventory slots, followed by the nine hotbar slots.
                    int playerCell = (index - storageCells + 9) % PLAYER_INVENTORY_CELLS;
                    if (slot.container != inventory || slot.getClass() != Slot.class
                            || slot.getSlotIndex() != playerCell) return null;
                    cells[index] = PLAYER_CELL;
                }
            }

            // The live cells are authoritative even before DisguiseModuleMenu saves its component on close.
            return new Proof(backing, stack, heldSlot, slots, cells, storageCells,
                    cell -> (ItemStack) contents.get(cell), List.of(backing, stack, contents));
        }
    }

    private boolean coversNamedPrefix(AbstractContainerMenu menu, ItemStack stack,
                                      boolean[] represented, int representedCount) {
        if (representedCount < 1 || !isNamed(menu, shape.prefixMenus())
                || !isInItemNamespace(BuiltInRegistries.ITEM.getKey(stack.getItem()))) return false;
        for (int cell = 0; cell < representedCount; cell++) {
            if (!represented[cell]) return false;
        }
        return true;
    }

    private static boolean isModuleMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(MODULE_MENU);
    }

    private Proof proveModule(ServerPlayer player, Inventory inventory, AbstractContainerMenu menu, Slot[] slots,
            boolean opening) throws ReflectiveOperationException {
        if (inventory.player != player || slots.length != MODULE_MENU_SIZE) return null;
        Class<?> menuType = menu.getClass();
        ModuleFields fields = MODULE_FIELDS.get(menuType).orElse(null);
        if (fields == null) return null;

        Object locator = fields.locator().get(menu);
        if (!isExactMember(locator, fields.locator())) return null;
        if (!(fields.hand().get(locator) instanceof InteractionHand hand)
                || fields.routerPos().get(locator) != null || fields.routerSlot().getInt(locator) != -1
                || fields.filterSlot().getInt(locator) != -1
                || !(fields.itemType().get(locator) instanceof Enum<?> itemType)
                || !"MODULE".equals(itemType.name())) return null;
        int heldSlot = switch (hand) {
            case MAIN_HAND -> inventory.selected;
            case OFF_HAND -> LAST_HELD_SLOT;
        };
        if (hand == InteractionHand.MAIN_HAND && (heldSlot < 0 || heldSlot >= 9)) return null;
        ItemStack module = inventory.getItem(heldSlot);
        if (module.isEmpty() || module.getCount() != 1 || fields.moduleStack().invoke(locator, player) != module
                || player.getItemInHand(hand) != module) return null;
        for (int index = 0; index <= LAST_HELD_SLOT; index++) {
            if (index != heldSlot && inventory.getItem(index) == module) return null;
        }

        Object augments = fields.augments().get(menu);
        Object filters = fields.filters().get(menu);
        if (!isExactMember(augments, fields.augments()) || !isExactMember(filters, fields.filters())
                || !(augments instanceof IItemHandler handler) || handler.getSlots() != AUGMENT_COUNT
                || !(filters instanceof IItemHandler filter) || filter.getSlots() != FILTER_COUNT
                || fields.augmentHolder().get(augments) != module || fields.filterHolder().get(filters) != module
                || !hasCommittedAugments(module, handler, menuType.getClassLoader())) return null;

        int[] cells = new int[slots.length];
        for (int index = 0; index < slots.length; index++) {
            Slot slot = slots[index];
            if (slot == null || slot.index != index) return null;
            if (index < FILTER_COUNT) {
                if (!moduleSlot(slot, ROUTERS + "container.FilterSlot", filter, index, menuType)) return null;
                cells[index] = GHOST_CELL;
            } else if (index < PLAYER_START) {
                int cell = index - FILTER_COUNT;
                if (!moduleSlot(slot, MODULE_MENU + "$InstalledAugmentSlot", handler, cell, menuType)) return null;
                cells[index] = cell;
            } else {
                int cell = index < HOTBAR_START ? index - PLAYER_START + 9 : index - HOTBAR_START;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != cell) return null;
                cells[index] = PLAYER_CELL;
            }
        }

        ModuleBinding binding = moduleBindings.get(menu);
        if (binding == null && opening) {
            var captured = new ModuleBinding(new WeakReference<>(player), new WeakReference<>(locator),
                    new WeakReference<>(module), new WeakReference<>(handler), heldSlot,
                    Arrays.stream(slots).map(WeakReference::new).toList());
            binding = moduleBindings.putIfAbsent(menu, captured);
            if (binding == null) binding = captured;
        }
        return binding != null && binding.matches(player, locator, module, handler, heldSlot, slots)
                ? new Proof(handler, module, heldSlot, slots, cells, AUGMENT_COUNT,
                        handler::getStackInSlot, List.of(handler, module)) : null;
    }

    private static boolean hasCommittedAugments(ItemStack module, IItemHandler handler, ClassLoader loader) {
        var component = BuiltInRegistries.DATA_COMPONENT_TYPE.get(AUGMENTS);
        if (component == null) return false;
        Object value = module.get(component);
        if (value != null && !(value instanceof ItemContainerContents)) return false;
        var contents = value instanceof ItemContainerContents stored
                ? stored.stream().limit(AUGMENT_COUNT + 1L).toList() : List.<ItemStack>of();
        if (contents.size() > AUGMENT_COUNT) return false;
        for (int cell = 0; cell < AUGMENT_COUNT; cell++) {
            ItemStack installed = handler.getStackInSlot(cell);
            ItemStack stored = cell < contents.size() ? contents.get(cell) : ItemStack.EMPTY;
            if (!ItemStack.matches(installed, stored)
                    || !stored.isEmpty() && !isAugment(stored.getItem().getClass(), loader)) return false;
        }
        return true;
    }

    private static boolean isAugment(Class<?> itemType, ClassLoader loader) {
        for (Class<?> type = itemType; type != null; type = type.getSuperclass()) {
            if (type.getClassLoader() == loader && type.getName().equals(ROUTERS + "item.augment.AugmentItem")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExactMember(Object value, Field field) {
        return value != null && value.getClass() == field.getType();
    }

    private static boolean moduleSlot(Slot slot, String className, IItemHandler handler, int cell, Class<?> menuType) {
        return slot instanceof SlotItemHandler nativeSlot && slot.getClass().getName().equals(className)
                && slot.getClass().getClassLoader() == menuType.getClassLoader()
                && nativeSlot.getItemHandler() == handler && nativeSlot.getSlotIndex() == cell;
    }

    private static SlotItemHandler nativeHandlerSlot(Slot slot) throws IllegalAccessException {
        if (slot instanceof ItemHandlerCopySlot) {
            if (!nativeAccess(slot.getClass(), ItemHandlerCopySlot.class, SLOT_ACCESS)) return null;
            // The copy slot's own index is zero. The inner slot supplies the actual handler cell.
            slot = (SlotItemHandler) INNER_SLOT.get(slot);
        }
        return slot instanceof SlotItemHandler inner && nativeAccess(inner.getClass(), SlotItemHandler.class, SLOT_ACCESS)
                ? inner : null;
    }

    private static boolean nativeAccess(Class<?> type, Class<?> nativeType, Set<String> methods) {
        for (Class<?> current = type; current != nativeType; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) && methods.contains(method.getName())) return false;
            }
        }
        return true;
    }

    private static Field declaredField(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            return field.trySetAccessible() ? field : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            return null;
        }
    }

    private static void warnOnce(String detail) {
        if (!WARNED.compareAndSet(false, true)) return;
        try {
            LogManager.getLogger("eventtrail").warn(
                    "EventTrail cannot read NeoForge's held-item storage ({}); menus opened from held items are not logged",
                    detail);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) { }
    }

    private record Proof(Object backing, ItemStack stack, int heldSlot, Slot[] slots, int[] cells, int size,
                         IntFunction<ItemStack> reader, List<Object> ownershipMembers) {}


    private record ModuleBinding(WeakReference<ServerPlayer> opener, WeakReference<Object> locator,
                                 WeakReference<ItemStack> module, WeakReference<IItemHandler> handler, int heldSlot,
                                 List<WeakReference<Slot>> slots) {
        boolean matches(ServerPlayer player, Object currentLocator, ItemStack currentModule, IItemHandler currentHandler,
                int currentHeldSlot, Slot[] currentSlots) {
            if (opener.get() != player || locator.get() != currentLocator || module.get() != currentModule
                    || handler.get() != currentHandler || heldSlot != currentHeldSlot) return false;
            for (int index = 0; index < currentSlots.length; index++) {
                if (slots.get(index).get() != currentSlots[index]) return false;
            }
            return true;
        }
    }

    private record ModuleFields(Field locator, Field hand, Field routerPos, Field routerSlot, Field filterSlot,
                                Field itemType, Method moduleStack, Field augments, Field augmentHolder,
                                Field filters, Field filterHolder) {
        static ModuleFields read(Class<?> menuType) throws ReflectiveOperationException {
            Field locator = checkedField(menuType, "locator", LOCATOR);
            Class<?> locatorType = locator.getType();
            Method moduleStack = locatorType.getDeclaredMethod("getModuleStack", Player.class);
            if (moduleStack.getReturnType() != ItemStack.class || Modifier.isStatic(moduleStack.getModifiers())
                    || !moduleStack.trySetAccessible()) throw new NoSuchMethodException("getModuleStack");
            Field augments = checkedField(menuType, "augmentHandler", AUGMENT_HANDLER);
            Field filters = checkedField(menuType, "filterHandler", FILTER_HANDLER);
            Class<?> filterBase = filters.getType().getSuperclass();
            if (!filterBase.getName().equals(ROUTERS + "container.handler.BaseModuleHandler")
                    || !filterBase.getSuperclass().getName().equals(ROUTERS + "container.handler.GhostItemHandler")) {
                throw new NoSuchFieldException("module filter backing");
            }
            return new ModuleFields(locator, checkedField(locatorType, "hand", InteractionHand.class.getName()),
                    checkedField(locatorType, "routerPos", BlockPos.class.getName()),
                    checkedField(locatorType, "routerSlot", "int"), checkedField(locatorType, "filterSlot", "int"),
                    checkedField(locatorType, "itemType", LOCATOR + "$ItemType"), moduleStack,
                    augments, checkedField(augments.getType(), "holderStack", ItemStack.class.getName()),
                    filters, checkedField(filterBase, "holderStack", ItemStack.class.getName()));
        }

        private static Field checkedField(Class<?> owner, String name, String type) throws NoSuchFieldException {
            Field field = declaredField(owner, name);
            if (field == null || !field.getType().getName().equals(type) || !Modifier.isFinal(field.getModifiers())
                    || Modifier.isStatic(field.getModifiers())) throw new NoSuchFieldException(name);
            return field;
        }
    }
}
