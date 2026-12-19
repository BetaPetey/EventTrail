package io.github.betapetey.eventtrail.inventory.adapters;

import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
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
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.neoforge.items.ComponentItemHandler;
import net.neoforged.neoforge.items.ItemHandlerCopySlot;
import net.neoforged.neoforge.items.SlotItemHandler;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
        return prove(context) == null ? AdapterMatch.NO_MATCH : AdapterMatch.SUPPORTED;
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
                if (cell == PLAYER_CELL) {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                            Optional.empty()));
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
            Proof proof = prove(context);
            if (proof == null) return Optional.empty();

            return Optional.of(heldTarget(context.player(), proof));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Captures portable access for the native Immersive Engineering routes and Reliquary's Mob Charm Belt.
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
            if (route == null && !belt) return Optional.empty();

            Proof proof = prove(context);
            if (proof == null) return Optional.empty();
            ItemStack stack = proof.stack();
            String itemId = BuiltInRegistries.ITEM.getResourceKey(stack.getItem())
                    .map(ResourceKey::location).map(Object::toString).orElse(null);
            if (belt) {
                if (!BELT_ITEM.toString().equals(itemId)) return Optional.empty();
            } else {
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

            return Optional.of(new HeldAccess(new MenuAccessTarget(heldTarget(player, proof), itemId, true), guard));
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

    public record HeldAccess(MenuAccessTarget target, BooleanSupplier nativeGuard) {}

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
            if (inventory != null && slot.container == inventory) return InventorySlotRole.PLAYER;
            Proof proof = prove(context);
            if (proof != null && index >= 0 && index < proof.slots().length
                    && proof.slots()[index] == slot && proof.cells()[index] != PLAYER_CELL) {
                return InventorySlotRole.STORAGE;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            warnOnce(failure.getClass().getSimpleName());
        }
        return InventorySlotRole.UNKNOWN;
    }

    private Proof prove(MenuAdapterContext context) {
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
            SecurityCraftMenu nativeMenu = securityCraftMenu(menu);
            if (nativeMenu != null) return nativeMenu.prove(menu, player, inventory, slots);
            if (isReliquaryBeltMenu(menu)) return proveBelt(player, menu, inventory, slots);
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
        } catch (IllegalAccessException | RuntimeException | LinkageError | StackOverflowError failure) {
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
}
