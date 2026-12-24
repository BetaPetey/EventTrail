package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.adapters.StandardPhysicalMenuAdapter;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.mixin.CompoundContainerAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.CrafterMenu;
import net.minecraft.world.inventory.HorseInventoryMenu;
import net.minecraft.world.inventory.NonInteractiveResultSlot;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

import java.lang.reflect.Modifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Resolves one physical inventory from the complete bounded menu instead of
 * guessing from its first non-player slot.
 *
 * <p>Every device slot must name the same backing container. The clicked block
 * must be one of that container's live block-entity members. Empty, mixed,
 * conflicting, inaccessible, or partially described backing state is rejected.
 * Compound members are sorted before their context key is built so either half
 * of a double chest resolves to one immutable backing identity. Only the exact
 * vanilla crafter screen skips its preview slot.</p>
 */
public final class WholeMenuPhysicalTargetResolver {
    private static final Comparator<BlockPos> POSITION_ORDER =
            Comparator.comparingInt((BlockPos position) -> position.getX())
                    .thenComparingInt(position -> position.getY())
                    .thenComparingInt(position -> position.getZ());

    static final Set<String> SLOT_ACCESS = Set.of("getItemHandler", "getSlotIndex", "getItem",
            "set", "setByPlayer", "remove", "safeInsert", "safeTake", "tryRemove");

    private static final String MANTLE_WRAPPER_SLOT = "slimeknights.mantle.inventory.WrapperSlot";
    private static final String CREATE_PACKAGE_PORT = "com.simibubi.create.content.logistics.packagePort.";
    /** Create's Postbox is one block per dye color. */
    private static final Set<String> CREATE_POSTBOXES = Arrays.stream(DyeColor.values())
            .map(color -> "create:" + color.getName() + "_postbox").collect(Collectors.toUnmodifiableSet());
    private static final String FORGEENDERTECH_CONTAINER =
            "com.endertech.minecraft.forge.tiles.TileInventory$AbstractContainer";
    private static final int PACKAGE_PORT_PLAYER_SLOTS = 36;
    private static final int MCJTY_PLAYER_SLOTS = 36;
    private static final String MCJTY_INFUSER_BLOCK = "rftoolsbase:machine_infuser";
    private static final String COOKING_POT = "vectorwing.farmersdelight.common.block.entity.CookingPotBlockEntity";
    private static final String COOKING_POT_MENU =
            "vectorwing.farmersdelight.common.block.entity.container.CookingPotMenu";
    private static final String COOKING_POT_SLOT_PACKAGE = "vectorwing.farmersdelight.common.block.entity.container.";
    private static final int COOKING_POT_DISPLAY = 6;
    private static final int COOKING_POT_BOWL = 7;
    private static final int COOKING_POT_RESULT = 8;
    private static final int COOKING_POT_FIRST_PLAYER_SLOT = 9;
    private static final String CATACLYSM_MINISTROSITY_ENTITY =
            "com.github.L_Ender.cataclysm.entity.Pet.Netherite_Ministrosity_Entity";
    private static final String CATACLYSM_MINISTROSITY_MENU = "com.github.L_Ender.cataclysm.inventory.MinistrostiyMenu";
    private static final String CATACLYSM_MINISTROSITY_SLOT = "com.github.L_Ender.cataclysm.inventory.MinistrositySlot";
    private static final ResourceLocation CATACLYSM_MINISTROSITY_ID =
            ResourceLocation.fromNamespaceAndPath("cataclysm", "netherite_ministrosity");
    private static final int MINISTROSITY_FIRST_CELL = 2;
    private static final int MINISTROSITY_VISIBLE_CELLS = 15;

    private static final String SCANNER_INVENTORY = OwnedBackingProof.SECURITYCRAFT + "inventory.";
    private static final String SCANNER_MENU = SCANNER_INVENTORY + "InventoryScannerMenu";

    private static final String MCJTY_MENU = "mcjty.lib.container.GenericContainer";
    private static final String XNET_MODULE = "mcjty.xnet.modules.controller.ControllerModule";
    private static final int XNET_PLAYER_SLOTS = 36;
    private static final String POWERED_SAW_MENU = "xfacthd.framedblocks.common.menu.PoweredFramingSawMenu";
    private static final String POWERED_SAW_OWNER =
            "xfacthd.framedblocks.common.blockentity.special.PoweredFramingSawBlockEntity";
    private static final String POWERED_SAW_HANDLER =
            "xfacthd.framedblocks.common.capability.RecipeInputItemStackHandler";
    private static final int POWERED_SAW_CELLS = 5;
    private static final int POWERED_SAW_OUTPUT = 4;
    private static final int PLAYER_MAIN_SLOTS = 36;
    private static final int PLAYER_HOTBAR_SLOTS = 9;

    private static final String IMMERSIVE_ENGINEERING = "blusunrize.immersiveengineering.common.";
    static final CrateCartShape IMMERSIVE_ENGINEERING_CRATE_CART = new CrateCartShape(
            IMMERSIVE_ENGINEERING + "entities.CrateMinecartEntity",
            IMMERSIVE_ENGINEERING + "entities.ReinforcedCrateMinecartEntity",
            IMMERSIVE_ENGINEERING + "entities.IEMinecartEntity",
            IMMERSIVE_ENGINEERING + "blocks.wooden.WoodenCrateBlockEntity",
            IMMERSIVE_ENGINEERING + "gui.CrateEntityContainer");
    private static final int CRATE_CART_PLAYER_SLOTS = 36;

    record CrateCartShape(String cart, String reinforcedCart, String cartBase, String crate, String menu) {
        boolean namesCart(Class<?> type) {
            return type.getName().equals(cart) || type.getName().equals(reinforcedCart);
        }

        Class<?> backingFieldOwner(Class<?> type) {
            if (type.getName().equals(reinforcedCart)) {
                type = type.getSuperclass();
                if (!type.getName().equals(cart)) return null;
            }
            Class<?> base = type.getSuperclass();
            return base.getName().equals(cartBase) ? base : null;
        }
    }
    private static final int KITCHEN_PLAYER_SLOTS = 36;
    private static final int FRIDGE_CELLS = 27;
    private static final String KITCHEN = OwnedBackingProof.KITCHEN;

    private static final String RS_SUPPORT = "com.refinedmods.refinedstorage.common.support.";
    private static final int INTERFACE_UPGRADE = 2 * OwnedBackingProof.INTERFACE_EXPORT_CELLS;
    private static final int INTERFACE_PLAYER_START = INTERFACE_UPGRADE + 1;
    private static final int MAIN_INVENTORY_SIZE = 36;

    private WholeMenuPhysicalTargetResolver() {}

    /** The shared GenericContainer class carries no authority without XNet's registered menu type. */
    public static boolean isXnetControllerMenu(AbstractContainerMenu menu) {
        if (menu == null || !MCJTY_MENU.equals(menu.getClass().getName())) return false;
        try {
            Class<?> module = Class.forName(XNET_MODULE, false, menu.getClass().getClassLoader());
            Object registration = module.getField("CONTAINER_CONTROLLER").get(null);
            return registration instanceof Supplier<?> type && type.get() == menu.getType();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    public static boolean isCreatePackagePortMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(CREATE_PACKAGE_PORT + "PackagePortMenu");
    }

    public static boolean isMcJtyInfuserMenu(AbstractContainerMenu menu, Object owner) {
        return menu != null && menu.getClass().getName().equals(StandardPhysicalMenuAdapter.MCJTY_GENERIC_CONTAINER)
                && owner instanceof BlockEntity && owner.getClass().getName().equals(OwnedBackingProof.MCJTY_INFUSER_OWNER);
    }

    public static boolean isRefinedStorageInterfaceMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(OwnedBackingProof.INTERFACE_MENU);
    }

    public static boolean isCookingPotMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(COOKING_POT_MENU);
    }

    public static boolean isCataclysmMinistrosityMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(CATACLYSM_MINISTROSITY_MENU);
    }

    public static boolean isSecurityCraftScannerMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(SCANNER_MENU);
    }

    public static boolean isCookingForBlockheadsMenu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        return switch (menu.getClass().getName()) {
            case KITCHEN + "menu.CounterMenu", KITCHEN + "menu.FridgeMenu", KITCHEN + "menu.OvenMenu",
                    KITCHEN + "menu.FruitBasketMenu", KITCHEN + "menu.SpiceRackMenu" -> true;
            default -> false;
        };
    }

    public static Optional<ResolvedTarget> resolve(
            AbstractContainerMenu menu,
            Inventory playerInventory,
            Level level,
            BlockPos interactedPosition,
            int maximumSlots) {
        return resolveLegacy(menu, playerInventory, level, interactedPosition, maximumSlots)
                .or(() -> resolveOwnedBlock(menu, playerInventory, level, interactedPosition, maximumSlots, failure -> {}));
    }

    /** The original container/compound route, also used for exact adapter matching. */
    public static Optional<ResolvedTarget> resolveLegacy(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, BlockPos interactedPosition, int maximumSlots) {
        return resolve(menu, playerInventory, level, interactedPosition, maximumSlots,
                WholeMenuPhysicalTargetResolver::compoundMembers);
    }

    /**
     * Proves that the menu's one device store is a live block entity or a compound of two live block entities
     * in this level. The location comes from the store's identity when no click proves it. The tracker uses
     * this route only after the click proof did not pass.
     */
    public static Optional<ResolvedTarget> resolveByBacking(
            AbstractContainerMenu menu, Inventory playerInventory, Level level, int maximumSlots) {
        return resolveByBacking(menu, playerInventory, level, maximumSlots,
                WholeMenuPhysicalTargetResolver::compoundMembers);
    }

    static Optional<ResolvedTarget> resolveByBacking(
            AbstractContainerMenu menu, Inventory playerInventory, Level level, int maximumSlots,
            CompoundMemberResolver compoundMemberResolver) {
        try {
            if (menu == null || playerInventory == null || level == null) return Optional.empty();
            Optional<Container> selected = selectDeviceBacking(menu, playerInventory, maximumSlots);
            if (selected.isEmpty()) return Optional.empty();
            List<BlockEntity> members = members(selected.orElseThrow(), compoundMemberResolver);
            if (members.isEmpty()) return Optional.empty();

            BlockPos access = null;
            for (BlockEntity member : members) {
                if (member == null) return Optional.empty();
                BlockPos position = member.getBlockPos();
                if (position == null || !level.hasChunkAt(position)) return Optional.empty();
                if (access == null || POSITION_ORDER.compare(position, access) < 0) {
                    access = position.immutable();
                }
            }
            return resolve(menu, playerInventory, level, access, maximumSlots, compoundMemberResolver);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            return Optional.empty();
        }
    }

    static Optional<ResolvedTarget> resolve(
            AbstractContainerMenu menu,
            Inventory playerInventory,
            Level level,
            BlockPos interactedPosition,
            int maximumSlots,
            CompoundMemberResolver compoundMemberResolver) {
        if (menu == null || playerInventory == null || level == null
                || interactedPosition == null || maximumSlots < 1
                || menu.slots.size() > maximumSlots
                || menu.slots.size() > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) {
            return Optional.empty();
        }

        Optional<Container> selected = selectDeviceBacking(menu, playerInventory, maximumSlots);
        if (selected.isEmpty()) return Optional.empty();
        Container backing = selected.orElseThrow();
        List<BlockEntity> members = members(backing, compoundMemberResolver);
        if (members.isEmpty()) return Optional.empty();

        List<BlockPos> positions = new ArrayList<>(members.size());
        BlockEntity interacted = level.getBlockEntity(interactedPosition);
        boolean containsInteraction = false;
        for (BlockEntity member : members) {
            if (member == null) return Optional.empty();
            BlockPos position = member.getBlockPos().immutable();
            if (!isCurrentMember(member, level, position, level.getBlockEntity(position))) {
                return Optional.empty();
            }
            if (positions.contains(position)) return Optional.empty();
            positions.add(position);
            containsInteraction |= member == interacted && position.equals(interactedPosition);
        }
        if (!containsInteraction) return Optional.empty();
        positions.sort(POSITION_ORDER);

        ResourceKey<Level> dimension = level.dimension();
        StringBuilder key = new StringBuilder(dimension.location().toString());
        for (BlockPos position : positions) {
            key.append('|').append(position.getX())
                    .append(',').append(position.getY())
                    .append(',').append(position.getZ());
        }
        return Optional.of(new ResolvedTarget(
                backing,
                List.copyOf(members),
                List.copyOf(positions),
                interactedPosition.immutable(),
                key.toString(),
                positions.size() == 1
                        ? BackingContextKind.WORLD_BLOCK
                        : BackingContextKind.COMPOUND_BLOCK));
    }

    /** Proves the standard fallback only after exact adapters have declined the menu. */
    public static Optional<ResolvedTarget> resolveOwnedBlock(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, BlockPos position, int maximumSlots, Consumer<Throwable> failureReporter) {
        return resolveOwnedBlock(menu, playerInventory, level, position, maximumSlots, failureReporter,
                OwnedBackingProof.REFINED_STORAGE_MACHINE_MENUS);
    }

    static Optional<ResolvedTarget> resolveOwnedBlock(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, BlockPos position, int maximumSlots, Consumer<Throwable> failureReporter,
            OwnedBackingProof.MachineMenuShape shape) {
        if (!boundedMenu(menu, playerInventory, maximumSlots) || level == null || position == null) {
            return Optional.empty();
        }
        BlockEntity owner;
        try {
            if (!level.hasChunkAt(position)) return Optional.empty();
            owner = level.getBlockEntity(position);
            if (!isCurrentMember(owner, level, position, owner)) return Optional.empty();
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            // No owner reached the proof. The original declined-menu path still owns this lookup failure.
            return Optional.empty();
        }
        try {
            // A consumer-specific proof must bind this library menu's inventory and slots to the live tile.
            if (OwnedBackingProof.hasNamedType(menu.getClass(), FORGEENDERTECH_CONTAINER)) {
                return Optional.empty();
            }
            BlockEntity keeper = MultiblockMachineStores.keeper(owner, level);
            if (keeper == null) return Optional.empty();
            if (keeper != owner) {
                BlockPos at = position.immutable();
                return describeOwned(menu, playerInventory, keeper, OwnedBackingProof.blockProof(keeper, failureReporter),
                        null, null, null, false, false, false)
                        .map(owned -> new ResolvedTarget(null, List.of(owner), List.of(at), at,
                                blockKey(level, keeper.getBlockPos()), BackingContextKind.WORLD_BLOCK, owned));
            }
            Optional<OwnedMenu> described;
            if (isCookingForBlockheadsMenu(menu)) {
                return resolveKitchen(menu, playerInventory, level, position, owner, failureReporter);
            }
            boolean controllerMenu = isXnetControllerMenu(menu);
            boolean controllerOwner = OwnedBackingProof.XNET_CONTROLLER.equals(owner.getClass().getName());
            if (controllerMenu || controllerOwner) {
                if (!controllerMenu || !controllerOwner) return Optional.empty();
                described = describeXnetController(menu, playerInventory, owner);
            } else if (isCreatePackagePortMenu(menu)) {
                described = describePackagePort(menu, playerInventory, owner, level, position);
            } else if (StandardPhysicalMenuAdapter.isCreateSchematicMenu(menu)) {
                if (!isOwnedCreateSchematic(menu, playerInventory, owner, level, position)) return Optional.empty();
                described = describeOwned(menu, playerInventory, owner, OwnedBackingProof.blockProof(owner, failureReporter),
                        null, null, null, false, false, false);
            } else if (MultiblockMachineStores.isListedMenu(menu)) {
                // The row stands at the clicked block, but every block of the machine names the same store.
                BlockPos at = position.immutable();
                return MultiblockMachineStores.describe(menu, playerInventory, owner, level)
                        .map(machine -> new ResolvedTarget(null, List.of(owner), List.of(at), at,
                                blockKey(level, machine.master()), BackingContextKind.WORLD_BLOCK, machine.menu()));
            } else if (DraconicOwnedMachines.isListedMenu(menu)) {
                if (owner.getBlockState().getBlock() != level.getBlockState(position).getBlock()) {
                    return Optional.empty();
                }
                described = DraconicOwnedMachines.describe(menu, playerInventory, owner);
            } else if (isSecurityCraftScannerMenu(menu)) {
                described = describeScanner(menu, playerInventory, owner, level, position);
            } else if (isMcJtyInfuserMenu(menu, owner)) {
                described = describeMcJtyInfuser(menu, playerInventory, owner, level, position);
            } else if (RefinedStorageAutocrafterManager.isMenu(menu)) {
                described = RefinedStorageAutocrafterManager.describe(menu, playerInventory, owner);
            } else if (TackleBoxScreen.isMenu(menu)) {
                described = TackleBoxScreen.describe(menu, playerInventory, owner);
            } else if (FramingTableScreen.isMenu(menu)) {
                described = FramingTableScreen.describe(menu, playerInventory, owner);
            } else if (DrawerScreen.isMenu(menu)) {
                described = DrawerScreen.describe(menu, playerInventory, owner);
            } else if (SecurityCraftDeviceScreens.isMenu(menu)) {
                described = SecurityCraftDeviceScreens.describe(menu, playerInventory, owner);
            } else {
            boolean poweredFramingSaw = menu.getClass().getName().equals(POWERED_SAW_MENU);
            if (poweredFramingSaw && (level.isClientSide()
                    || !hasPoweredFramingSawWindow(menu, playerInventory, owner))) return Optional.empty();
                boolean cookingPot = isCookingPotMenu(menu);
                if (cookingPot && !isOwnedCookingPot(menu, playerInventory, owner)) return Optional.empty();
                boolean namedMachineMenu = OwnedBackingProof.namesMenu(shape, menu.getClass());
                boolean interfaceMenu = isRefinedStorageInterfaceMenu(menu);
                if (interfaceMenu && (!namedMachineMenu || !isOwnedRefinedStorageInterface(menu, playerInventory, owner))) {
                    return Optional.empty();
                }
                boolean modules = SecurityCraftOwnedScreens.isModuleMenu(menu);
                var proof = modules ? OwnedBackingProof.securityCraftModuleProof(owner, failureReporter)
                        : namedMachineMenu ? OwnedBackingProof.machineMenuProof(owner, shape, failureReporter, interfaceMenu)
                        : OwnedBackingProof.blockProof(owner, failureReporter);
                boolean securityCraft = SecurityCraftOwnedScreens.isNativeRoute(menu);
                described = describeOwned(menu, playerInventory, owner, proof, null, null,
                        namedMachineMenu ? shape : null, cookingPot, securityCraft, poweredFramingSaw);
            }
            return described.map(owned -> new ResolvedTarget(null, List.of(owner), List.of(position.immutable()),
                    position, blockKey(level, position), BackingContextKind.WORLD_BLOCK, owned));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            failureReporter.accept(failure);
            return Optional.empty();
        }
    }

    private static Optional<OwnedMenu> describeScanner(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner, Level level, BlockPos pos) throws ReflectiveOperationException {
        if (!OwnedBackingProof.isScannerOwner(owner) || inventory.player.containerMenu != menu
                || inventory.player.level() != level || inventory.player.getInventory() != inventory
                || OwnedBackingProof.readMachineMenuField(menu.getClass(), "be", menu) != owner
                || !(OwnedBackingProof.readMachineMenuField(menu.getClass(), "worldPosCallable", menu)
                        instanceof ContainerLevelAccess access)
                || !access.evaluate((world, site) -> world == level && pos.equals(site), false)) {
            return Optional.empty();
        }
        BlockEntity partner = scannerPartner(owner, level, pos);
        if (partner == null) return Optional.empty();

        int lensIndex = menu.slots.size() - 37;
        if (lensIndex != OwnedBackingProof.SCANNER_FILTER_CELLS
                && lensIndex != OwnedBackingProof.SCANNER_INVENTORY_CELLS) return Optional.empty();
        boolean offersStorage = lensIndex == OwnedBackingProof.SCANNER_INVENTORY_CELLS;
        Class<?> ownerClass = owner.getClass();
        boolean isOwner = Boolean.TRUE.equals(ownerClass.getMethod("isOwnedBy", Entity.class)
                .invoke(owner, inventory.player));
        if (offersStorage != (isOwner && scannerStorageEnabled(owner))) return Optional.empty();

        Slot lensSlot = menu.slots.get(lensIndex);
        if (lensSlot == null || !lensSlot.getClass().getName().equals(SCANNER_MENU + "$1")
                || !lensSlot.getClass().getSuperclass().getName().equals(SCANNER_INVENTORY + "LensSlot")
                || lensSlot.getClass().getSuperclass().getSuperclass() != Slot.class
                || OwnedBackingProof.readMachineMenuField(lensSlot.getClass(), "this$0", lensSlot) != menu
                || !nativeSlotAccess(lensSlot, false) || lensSlot.getMaxStackSize() != 1) return Optional.empty();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return Optional.empty();
            if (i < OwnedBackingProof.SCANNER_FILTER_CELLS) {
                if (!scannerGhost(slot, menu, owner, i)) return Optional.empty();
            } else if (i < lensIndex) {
                if (slot.getClass() != Slot.class || slot.container != owner || slot.getSlotIndex() != i) {
                    return Optional.empty();
                }
            } else if (i == lensIndex) {
                if (slot.getSlotIndex() != 0) return Optional.empty();
            } else {
                int playerCell = (i - lensIndex - 1 + 9) % 36;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != playerCell) {
                    return Optional.empty();
                }
            }
        }

        var lens = OwnedBackingProof.scannerLens(owner, partner, lensSlot.container);
        if (lens == null) return Optional.empty();
        ItemStack dye = lens.read(0);
        if (!dye.isEmpty() && (dye.getCount() != 1 || !lensSlot.mayPlace(dye))) return Optional.empty();
        var storage = offersStorage ? OwnedBackingProof.scannerStorage(owner, partner) : null;
        if (offersStorage && storage == null) return Optional.empty();

        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var backings = new ArrayList<MenuPhysicalBacking.Backing>(2);
        var cells = new ArrayList<OwnedBackingProof.Cell>();
        for (int i = 0; i < OwnedBackingProof.SCANNER_FILTER_CELLS; i++) {
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i),
                    InventorySlotRole.GHOST_FILTER, Optional.empty()));
        }
        if (storage != null) {
            int first = OwnedBackingProof.SCANNER_FILTER_CELLS;
            for (int i = first; i < lensIndex; i++) {
                int cell = i;
                cells.add(new OwnedBackingProof.Cell(storage, cell));
                declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(storage.identity(), cell - first, () -> storage.read(cell)))));
            }
            backings.add(new MenuPhysicalBacking.Backing(storage.identity(), lensIndex - first,
                    projected -> storage.read(first + projected)));
        }
        cells.add(new OwnedBackingProof.Cell(lens, 0));
        declared.add(new MenuPhysicalBacking.DeclaredSlot(lensIndex, lensSlot, InventorySlotRole.REAL_UPGRADE,
                Optional.of(new MenuSlotAccess(lens.identity(), 0, () -> lens.read(0)))));
        backings.add(new MenuPhysicalBacking.Backing(lens.identity(), 1, lens::read));
        for (int i = lensIndex + 1; i < menu.slots.size(); i++) {
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.PLAYER,
                    Optional.empty()));
        }
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(owner, backings, declared, true),
                cells, partner, false, false));
    }

    private static boolean scannerGhost(Slot slot, AbstractContainerMenu menu, BlockEntity owner, int cell)
            throws ReflectiveOperationException {
        Class<?> type = slot.getClass();
        return type.getName().equals(SCANNER_INVENTORY + "OwnerRestrictedSlot")
                && type.getSuperclass() == Slot.class && slot.container == owner && slot.getSlotIndex() == cell
                && OwnedBackingProof.readMachineMenuField(type, "ownable", slot) == owner
                && OwnedBackingProof.readMachineMenuField(type, "menu", slot) == menu
                && Boolean.TRUE.equals(OwnedBackingProof.readMachineMenuField(type, "isGhostSlot", slot));
    }

    private static boolean scannerStorageEnabled(BlockEntity owner) throws ReflectiveOperationException {
        Class<?> moduleType = Class.forName(OwnedBackingProof.SECURITYCRAFT + "misc.ModuleType", false,
                owner.getClass().getClassLoader());
        return moduleType.isEnum() && Boolean.TRUE.equals(owner.getClass().getMethod("isModuleEnabled", moduleType)
                .invoke(owner, moduleType.getField("STORAGE").get(null)));
    }

    private static BlockEntity scannerPartner(BlockEntity owner, Level level, BlockPos pos)
            throws ReflectiveOperationException {
        int range = scannerRange(owner);
        BlockPos other = loadedScannerEnd(level, pos, range);
        if (other == null || !pos.equals(loadedScannerEnd(level, other, range))) return null;
        BlockEntity candidate = level.getBlockEntity(other);
        if (!OwnedBackingProof.isScannerOwner(candidate) || candidate.getLevel() != level
                || candidate.getClass() != owner.getClass() || owner.getLevel() != level
                || owner.getBlockState().getBlock() != level.getBlockState(pos).getBlock()
                || candidate.getBlockState().getBlock() != level.getBlockState(other).getBlock()) return null;
        var disabled = owner.getClass().getMethod("isDisabled");
        if (!Boolean.FALSE.equals(disabled.invoke(owner)) || !Boolean.FALSE.equals(disabled.invoke(candidate))) {
            return null;
        }
        // The preflight bounds both native scans to loaded positions. Native lookup still decides its configured range.
        Class<?> blockType = Class.forName(OwnedBackingProof.SECURITYCRAFT + "blocks.InventoryScannerBlock", false,
                owner.getClass().getClassLoader());
        var connected = blockType.getMethod("getConnectedInventoryScanner", Level.class, BlockPos.class);
        return Modifier.isStatic(connected.getModifiers()) && connected.getReturnType() == owner.getClass()
                && connected.invoke(null, level, pos) == candidate && connected.invoke(null, level, other) == owner
                ? candidate : null;
    }

    private static int scannerRange(BlockEntity owner) throws ReflectiveOperationException {
        Class<?> config = Class.forName(OwnedBackingProof.SECURITYCRAFT + "ConfigHandler", false,
                owner.getClass().getClassLoader());
        Object server = config.getField("SERVER").get(null);
        if (server == null) return 0;
        Object option = server.getClass().getField("inventoryScannerRange").get(server);
        return option instanceof java.util.function.Supplier<?> value && value.get() instanceof Integer range
                ? Math.min(range, 2 * Level.MAX_LEVEL_SIZE) : 0;
    }

    private static BlockPos loadedScannerEnd(Level level, BlockPos start, int range) {
        var source = level.getBlockState(start);
        var property = BlockStateProperties.HORIZONTAL_FACING;
        if (!source.hasProperty(property)) return null;
        var direction = source.getValue(property);
        // The corridor ends at the configured range, world edge, first unloaded position or first obstruction.
        for (int distance = 1; distance <= range; distance++) {
            BlockPos pos = start.relative(direction, distance);
            if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos)) return null;
            var state = level.getBlockState(pos);
            if (state.getBlock() == source.getBlock()) {
                if (state.getValue(property) == direction.getOpposite()) return pos;
            } else if (!state.isAir() && !state.canBeReplaced() && !state.getBlock().getClass().getName()
                    .equals(OwnedBackingProof.SECURITYCRAFT + "blocks.InventoryScannerFieldBlock")) {
                return null;
            }
        }
        return null;
    }

    /** Checks the Create menu binding before the generic proof projects its current owner-held cells. */
    private static boolean isOwnedCreateSchematic(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner, Level level, BlockPos pos) throws ReflectiveOperationException {
        String menuName = menu.getClass().getName();
        boolean cannon = StandardPhysicalMenuAdapter.CREATE_SCHEMATICANNON_MENU.equals(menuName);
        int deviceCells = cannon ? 5 : 2;
        int playerCells = 36;
        String blockPath = cannon ? "schematicannon" : "schematic_table";
        var expectedId = ResourceLocation.fromNamespaceAndPath("create", blockPath);
        String typeName = menuName.substring(0, menuName.length() - "Menu".length());
        String ownerName = typeName + "BlockEntity";
        var liveBlock = level.getBlockState(pos).getBlock();
        if (menu.slots.size() != deviceCells + playerCells || inventory.player.containerMenu != menu
                || !owner.getClass().getName().equals(ownerName) || owner.getBlockState().getBlock() != liveBlock
                || !expectedId.equals(BuiltInRegistries.BLOCK.getKey(liveBlock))
                || !expectedId.equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(owner.getType()))) return false;

        Class<?> menuBase = menu.getClass().getSuperclass();
        if (!menuBase.getName().equals("com.simibubi.create.foundation.gui.menu.MenuBase")
                || OwnedBackingProof.readMachineMenuField(menuBase, "contentHolder", menu) != owner
                || OwnedBackingProof.readMachineMenuField(menuBase, "player", menu) != inventory.player
                || OwnedBackingProof.readMachineMenuField(menuBase, "playerInventory", menu) != inventory) return false;

        Object store = OwnedBackingProof.readMachineMenuField(owner.getClass(), "inventory", owner);
        String handlerName = cannon ? typeName + "Inventory" : ownerName + "$SchematicTableInventory";
        if (!(store instanceof ItemStackHandler handler) || !store.getClass().getName().equals(handlerName)
                || store.getClass().getSuperclass() != ItemStackHandler.class
                || OwnedBackingProof.readMachineMenuField(store.getClass(), cannon ? "blockEntity" : "this$0", store)
                        != owner) return false;

        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return false;
            if (i < deviceCells) {
                if (!(slot instanceof SlotItemHandler itemSlot)
                        || (cannon ? slot.getClass() != SlotItemHandler.class
                                : !slot.getClass().getName().equals(menuName + "$" + (i + 1))
                                        || slot.getClass().getSuperclass() != SlotItemHandler.class)
                        || !nativeSlotAccess(slot, false) || itemSlot.getItemHandler() != handler
                        || slot.getSlotIndex() != i) return false;
            } else {
                int playerCell = (i - deviceCells + 9) % playerCells;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != playerCell) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Optional<ResolvedTarget> resolveKitchen(AbstractContainerMenu menu, Inventory inventory,
            Level level, BlockPos pos, BlockEntity owner, Consumer<Throwable> failureReporter)
            throws ReflectiveOperationException {
        String kitchen = OwnedBackingProof.kitchenOwner(owner);
        if (kitchen == null || !isKitchenBlock(owner, level, pos, kitchen)) return Optional.empty();
        String menuKind = kitchen.equals("Cabinet") ? "Counter" : kitchen;
        Class<?> menuType = menu.getClass();
        if (!menuType.getName().equals(KITCHEN + "menu." + menuKind + "Menu")) return Optional.empty();
        String ownerField = switch (menuKind) {
            case "Counter" -> "tileCounter";
            case "Fridge" -> "tileFridge";
            case "Oven" -> "oven";
            case "FruitBasket" -> "fruitBasket";
            case "SpiceRack" -> "spiceRack";
            default -> throw new IllegalStateException(menuKind);
        };
        if (OwnedBackingProof.readMachineMenuField(menuType, ownerField, menu) != owner) return Optional.empty();
        boolean oven = menuKind.equals("Oven");
        if (oven && OwnedBackingProof.readMachineMenuField(menuType, "player", menu) != inventory.player) {
            return Optional.empty();
        }

        // The native FridgeMenu holds one CombinedContainer, whose first window belongs to the upper half.
        // Verify its cached offsets and children against the live pair before projecting either leaf.
        Slot first = menu.slots.getFirst();
        if (first == null || first.container == null) return Optional.empty();
        Container slotStore = first.container;
        List<BlockEntity> members = List.of(owner);
        List<OwnedBackingProof.Cell> cells;
        if (menuKind.equals("Fridge")) {
            members = fridgeMembers(level, pos, owner);
            if (members.isEmpty()) return Optional.empty();
        }
        if (members.size() == 2) {
            if (slotStore == null || !slotStore.getClass().getName()
                    .equals(OwnedBackingProof.BALM_CONTAINER + "CombinedContainer")) return Optional.empty();
            var upper = OwnedBackingProof.kitchenStore(members.get(1));
            var lower = OwnedBackingProof.kitchenStore(members.getFirst());
            Class<?> combined = slotStore.getClass();
            var parts = (Container[]) OwnedBackingProof.readMachineMenuField(combined, "containers", slotStore);
            var ends = (int[]) OwnedBackingProof.readMachineMenuField(combined, "baseIndex", slotStore);
            if (upper == null || lower == null || upper == lower
                    || parts == null || parts.length != 2 || parts[0] != upper || parts[1] != lower
                    || ends == null || ends.length != 2 || ends[0] != FRIDGE_CELLS || ends[1] != 2 * FRIDGE_CELLS
                    || (int) OwnedBackingProof.readMachineMenuField(combined, "totalSlots", slotStore)
                        != 2 * FRIDGE_CELLS) return Optional.empty();
            var upperProof = OwnedBackingProof.prove(members.get(1), upper, failureReporter);
            var lowerProof = OwnedBackingProof.prove(members.getFirst(), lower, failureReporter);
            if (!upperProof.accepted() || !lowerProof.accepted()
                    || upperProof.cells().getFirst().leaf().contentsIdentity()
                        == lowerProof.cells().getFirst().leaf().contentsIdentity()) return Optional.empty();
            cells = new ArrayList<>(2 * FRIDGE_CELLS);
            cells.addAll(upperProof.cells());
            cells.addAll(lowerProof.cells());
        } else {
            var proof = OwnedBackingProof.prove(owner, slotStore, failureReporter);
            if (!proof.accepted()) return Optional.empty();
            cells = proof.cells();
        }

        if (menu.slots.size() != cells.size() + KITCHEN_PLAYER_SLOTS) return Optional.empty();
        var slots = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        var backings = new ArrayList<MenuPhysicalBacking.Backing>(members.size());
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return Optional.empty();
            if (i >= cells.size()) {
                int playerCell = (i - cells.size() + 9) % KITCHEN_PLAYER_SLOTS;
                if (slot.getClass() != Slot.class || slot.container != inventory
                        || slot.getSlotIndex() != playerCell) return Optional.empty();
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            if (slot.container != slotStore || !isKitchenSlot(slot, i, oven, owner, inventory)
                    || slot.getSlotIndex() != i) return Optional.empty();
            var cell = cells.get(i);
            var leaf = cell.leaf();
            if (cell.index() == 0) {
                backings.add(new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read));
            }
            var access = new MenuSlotAccess(leaf.identity(), cell.index(), () -> leaf.read(cell.index()));
            slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, kitchenRole(i, oven), Optional.of(access)));
        }
        var owned = new OwnedMenu(new MenuPhysicalBacking.Description(owner, backings, slots, true,
                List.copyOf(members)), cells);
        List<BlockPos> positions = members.stream().map(member -> member.getBlockPos().immutable()).toList();
        String key = blockKey(level, positions.getFirst());
        if (members.size() == 2) {
            BlockPos upperPos = positions.get(1);
            key += "|" + upperPos.getX() + "," + upperPos.getY() + "," + upperPos.getZ();
        }
        return Optional.of(new ResolvedTarget(null, members, positions, pos, key, members.size() == 2
                ? BackingContextKind.COMPOUND_BLOCK : BackingContextKind.WORLD_BLOCK, owned));
    }

    private static boolean isKitchenBlock(BlockEntity owner, Level level, BlockPos pos, String kitchen) {
        var block = owner.getBlockState().getBlock();
        return block == level.getBlockState(pos).getBlock()
                && block.getClass().getName().equals(KITCHEN + "block." + kitchen + "Block");
    }

    private static List<BlockEntity> fridgeMembers(Level level, BlockPos pos, BlockEntity clicked) {
        var block = clicked.getBlockState().getBlock();
        boolean below = level.getBlockState(pos.below()).getBlock() == block;
        boolean above = level.getBlockState(pos.above()).getBlock() == block;
        if (!below && !above) return List.of(clicked);
        if (below && above) return List.of();

        BlockPos otherPos = below ? pos.below() : pos.above();
        if (!level.hasChunkAt(otherPos)) return List.of();
        BlockEntity other = level.getBlockEntity(otherPos);
        if (!isCurrentMember(other, level, otherPos, other) || other.getClass() != clicked.getClass()
                || other.getBlockState().getBlock() != block
                || level.getBlockState(below ? otherPos.below() : otherPos.above()).getBlock() == block) return List.of();
        return below ? List.of(other, clicked) : List.of(clicked, other);
    }

    private static boolean isKitchenSlot(Slot slot, int index, boolean oven, BlockEntity owner, Inventory inventory)
            throws ReflectiveOperationException {
        if (!oven || index < 3) return slot.getClass() == Slot.class;
        String expected = index == 3 ? "SlotOvenFuel"
                : index < 7 ? "OvenResultSlot" : index < 16 ? "SlotOven" : "SlotOvenTool";
        Class<?> type = slot.getClass();
        if (type.getSuperclass() != Slot.class || !type.getName().equals(KITCHEN + "menu.slot." + expected)) {
            return false;
        }
        if (index < 4 || index >= 7) return nativeSlotAccess(slot, false);
        // The native result slot's remove(int) counts the take then delegates to Slot.remove on this same cell.
        for (var method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) && SLOT_ACCESS.contains(method.getName())
                    && !(method.getName().equals("remove") && method.getReturnType() == ItemStack.class
                        && method.getParameterCount() == 1 && method.getParameterTypes()[0] == int.class)) return false;
        }
        return OwnedBackingProof.readMachineMenuField(type, "tileEntity", slot) == owner
                && OwnedBackingProof.readMachineMenuField(type, "player", slot) == inventory.player;
    }

    private static InventorySlotRole kitchenRole(int index, boolean oven) {
        if (!oven) return InventorySlotRole.STORAGE;
        if (index < 3) return InventorySlotRole.MACHINE_INPUT;
        if (index == 3) return InventorySlotRole.MACHINE_FUEL;
        if (index < 7) return InventorySlotRole.MACHINE_OUTPUT;
        if (index < 16) return InventorySlotRole.MACHINE_BUFFER;
        return InventorySlotRole.REAL_TOOL;
    }

    private static boolean isOwnedRefinedStorageInterface(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner) throws ReflectiveOperationException {
        Class<?> ownerType = owner.getClass();
        Class<?> menuBase = menu.getClass().getSuperclass();
        if (!ownerType.getName().equals(OwnedBackingProof.INTERFACE_OWNER)
                || menu.slots.size() != INTERFACE_PLAYER_START + MAIN_INVENTORY_SIZE
                || !menuBase.getName().equals(RS_SUPPORT + "containermenu.AbstractResourceContainerMenu")
                || OwnedBackingProof.readMachineMenuField(menuBase, "player", menu) != inventory.player) return false;

        Object filters = OwnedBackingProof.readMachineMenuField(ownerType, "filter", owner);
        if (filters == null || !filters.getClass().getName().equals(RS_SUPPORT + "FilterWithFuzzyMode")) return false;
        Object filterCells = OwnedBackingProof.readMachineMenuField(filters.getClass(), "filterContainer", filters);
        Object exportCells = OwnedBackingProof.readMachineMenuField(ownerType, "exportedResources", owner);
        Object itemView = OwnedBackingProof.readMachineMenuField(ownerType, "exportedResourcesAsContainer", owner);
        Object upgrades = OwnedBackingProof.readMachineMenuField(ownerType, "upgradeContainer", owner);
        if (filterCells == null || exportCells == null || itemView == null || upgrades == null) return false;
        for (int i = 0; i < OwnedBackingProof.INTERFACE_EXPORT_CELLS; i++) {
            Slot filter = menu.slots.get(i);
            Slot export = menu.slots.get(i + OwnedBackingProof.INTERFACE_EXPORT_CELLS);
            if (!isInterfaceResourceSlot(filter, filterCells, i, "FILTER_WITH_AMOUNT")
                    || !isInterfaceResourceSlot(export, exportCells, i, "CONTAINER")
                    || export.container != itemView) return false;
        }
        Slot upgrade = menu.slots.get(INTERFACE_UPGRADE);
        if (upgrade == null || upgrade.container != upgrades || upgrade.getContainerSlot() != 0
                || !upgrade.getClass().getName().equals("com.refinedmods.refinedstorage.common.upgrade.UpgradeSlot")) {
            return false;
        }
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            Slot slot = menu.slots.get(INTERFACE_PLAYER_START + i);
            if (slot == null || slot.container != inventory
                    || !slot.getClass().getName().equals(RS_SUPPORT + "PlayerInventorySlot")
                    || slot.getContainerSlot() != (i + 9) % MAIN_INVENTORY_SIZE) return false;
        }
        return true;
    }

    private static boolean isInterfaceResourceSlot(Slot slot, Object resourceCells, int cell, String type)
            throws ReflectiveOperationException {
        var shape = OwnedBackingProof.REFINED_STORAGE_MACHINE_MENUS;
        if (slot == null || !slot.getClass().getName().equals(shape.ghostSlot()) || slot.getContainerSlot() != cell
                || OwnedBackingProof.readMachineMenuField(slot.getClass(), "resourceContainer", slot) != resourceCells) {
            return false;
        }
        Object actualType = OwnedBackingProof.readMachineMenuField(slot.getClass(), shape.ghostTypeField(), slot);
        return actualType instanceof Enum<?> slotType && slotType.name().equals(type);
    }

    private static Optional<OwnedMenu> describePackagePort(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner, Level level, BlockPos pos) throws ReflectiveOperationException {
        int deviceCells = OwnedBackingProof.PACKAGE_PORT_CELLS;
        if (menu.slots.size() != deviceCells + PACKAGE_PORT_PLAYER_SLOTS
                || !isPackagePortOwner(owner, level, pos)) return Optional.empty();
        Class<?> menuBase = menu.getClass().getSuperclass();
        if (!menuBase.getName().equals("com.simibubi.create.foundation.gui.menu.MenuBase")
                || OwnedBackingProof.readMachineMenuField(menuBase, "contentHolder", menu) != owner
                || OwnedBackingProof.readMachineMenuField(menuBase, "player", menu) != inventory.player
                || OwnedBackingProof.readMachineMenuField(menuBase, "playerInventory", menu) != inventory
                || inventory.player.containerMenu != menu) return Optional.empty();

        Slot first = menu.slots.getFirst();
        if (first == null || first.getClass() != SlotItemHandler.class) return Optional.empty();
        IItemHandler store = ((SlotItemHandler) first).getItemHandler();
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        // The native layout has the device cells first, then the player grid and then the hotbar.
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return Optional.empty();
            if (i < deviceCells) {
                if (slot.getClass() != SlotItemHandler.class || ((SlotItemHandler) slot).getItemHandler() != store
                        || slot.getSlotIndex() != i) return Optional.empty();
            } else {
                int playerCell = (i - deviceCells + 9) % PACKAGE_PORT_PLAYER_SLOTS;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != playerCell) {
                    return Optional.empty();
                }
            }
        }
        var leaf = OwnedBackingProof.packagePortLeaf(owner, store);
        if (leaf == null) return Optional.empty();
        var cells = new ArrayList<OwnedBackingProof.Cell>(deviceCells);
        for (int i = 0; i < deviceCells; i++) {
            int cell = i;
            cells.add(new OwnedBackingProof.Cell(leaf, cell));
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
        }
        for (int i = deviceCells; i < menu.slots.size(); i++) {
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.PLAYER,
                    Optional.empty()));
        }
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read);
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(
                owner, List.of(backing), declared, true), cells));
    }

    private static Optional<OwnedMenu> describeMcJtyInfuser(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner, Level level, BlockPos pos) throws ReflectiveOperationException {
        int deviceCells = OwnedBackingProof.MCJTY_INFUSER_CELLS;
        Class<?> menuType = menu.getClass();
        var block = level.getBlockState(pos).getBlock();
        if (inventory.player == null || menu.slots.size() != deviceCells + MCJTY_PLAYER_SLOTS
                || owner.getBlockState().getBlock() != block
                || !MCJTY_INFUSER_BLOCK.equals(BuiltInRegistries.BLOCK.getKey(block).toString())
                || OwnedBackingProof.readMachineMenuField(menuType, "be", menu) != owner
                || OwnedBackingProof.readMachineMenuField(menuType, "player", menu) != inventory.player
                || inventory.player.containerMenu != menu) return Optional.empty();

        Slot first = menu.slots.getFirst();
        if (!StandardPhysicalMenuAdapter.isMcJtySpecificItemSlot(menu, first)
                || !nativeSlotAccess(first, false)) return Optional.empty();
        IItemHandler store = ((SlotItemHandler) first).getItemHandler();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return Optional.empty();
            if (i < deviceCells) {
                if (!StandardPhysicalMenuAdapter.isMcJtySpecificItemSlot(menu, slot) || !nativeSlotAccess(slot, false)
                        || ((SlotItemHandler) slot).getItemHandler() != store || slot.getSlotIndex() != i) {
                    return Optional.empty();
                }
            } else {
                int playerCell = (i - deviceCells + 9) % MCJTY_PLAYER_SLOTS;
                if (!OpeningPlayerSlots.isCurrentInfuserPlayerSlot(slot, inventory)
                        || slot.getSlotIndex() != playerCell) return Optional.empty();
            }
        }
        var proof = OwnedBackingProof.proveMcJtyInfuser(owner, store);
        if (!proof.accepted()) return Optional.empty();
        var leaf = proof.cells().getFirst().leaf();
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (i < deviceCells) {
                int cell = proof.cells().get(i).index();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(i, slot,
                        StandardPhysicalMenuAdapter.classifyOwnedSlot(menu, slot, true),
                        Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
            } else {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.PLAYER, Optional.empty()));
            }
        }
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read);
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(
                owner, List.of(backing), declared, true), proof.cells()));
    }

    private static boolean isPackagePortOwner(BlockEntity owner, Level level, BlockPos pos) {
        var block = level.getBlockState(pos).getBlock();
        if (owner.getBlockState().getBlock() != block) return false;
        var typeKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(owner.getType());
        if (typeKey == null) return false;
        String blockId = BuiltInRegistries.BLOCK.getKey(block).toString();
        String ownerName = owner.getClass().getName();
        if (CREATE_POSTBOXES.contains(blockId)) {
            return typeKey.toString().equals("create:package_postbox")
                    && ownerName.equals(CREATE_PACKAGE_PORT + "postbox.PostboxBlockEntity");
        }
        return blockId.equals("create:package_frogport") && typeKey.toString().equals("create:package_frogport")
                && ownerName.equals(CREATE_PACKAGE_PORT + "frogport.FrogportBlockEntity");
    }

    /** The interacted object or its vanilla inventory capability must be the owner of every real slot. */
    public static Optional<ResolvedTarget> resolveOwnedEntity(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, Entity entity, int maximumSlots, Consumer<Throwable> failureReporter) {
        return resolveOwnedEntity(menu, playerInventory, level, entity, maximumSlots, failureReporter,
                owner -> owner.getCapability(Capabilities.ItemHandler.ENTITY));
    }

    static Optional<ResolvedTarget> resolveOwnedEntity(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, Entity entity, int maximumSlots, Consumer<Throwable> failureReporter,
            Function<Entity, IItemHandler> capability) {
        return resolveOwnedEntity(menu, playerInventory, level, entity, maximumSlots, failureReporter, capability,
                IMMERSIVE_ENGINEERING_CRATE_CART);
    }

    static Optional<ResolvedTarget> resolveOwnedEntity(AbstractContainerMenu menu, Inventory playerInventory,
            Level level, Entity entity, int maximumSlots, Consumer<Throwable> failureReporter,
            Function<Entity, IItemHandler> capability, CrateCartShape crateCart) {
        if (isSecurityCraftScannerMenu(menu) || !boundedMenu(menu, playerInventory, maximumSlots) || !(level instanceof ServerLevel serverLevel)
                || entity == null) return Optional.empty();
        try {
            var uuid = entity.getUUID();
            BlockPos position = entity.blockPosition().immutable();
            if (uuid == null || entity.level() != level || entity.isRemoved() || !entity.isAlive()
                    || !level.hasChunkAt(position) || serverLevel.getEntity(uuid) != entity) return Optional.empty();
            if (isCataclysmMinistrosityMenu(menu)
                    || entity.getClass().getName().equals(CATACLYSM_MINISTROSITY_ENTITY)) {
                return describeCataclysmMinistrosity(menu, playerInventory, entity, failureReporter)
                        .map(owned -> new ResolvedTarget(null, List.of(), List.of(position), position,
                                ContainerTarget.entityKey(uuid), BackingContextKind.ENTITY_BOUND, owned));
            }
            if (crateCart.namesCart(entity.getClass()) || menu.getClass().getName().equals(crateCart.menu())) {
                return describeCrateCart(menu, playerInventory, entity, crateCart)
                        .map(owned -> new ResolvedTarget(null, List.of(), List.of(position), position,
                                ContainerTarget.entityKey(uuid), BackingContextKind.ENTITY_BOUND, owned));
            }
            if (isSupplementariesCannonMenu(menu)) {
                return describeCannonBoat(menu, playerInventory, entity)
                        .map(owned -> new ResolvedTarget(null, List.of(), List.of(position), position,
                                ContainerTarget.entityKey(uuid), BackingContextKind.ENTITY_BOUND, owned));
            }
            Container store;
            if (entity instanceof ContainerEntity container) {
                // Reading a vehicle's pending loot can generate its inventory.
                if (container.getLootTable() != null) return Optional.empty();
                store = container;
            } else {
                IItemHandler handler = capability.apply(entity);
                if (handler == null || handler.getClass() != InvWrapper.class) return Optional.empty();
                store = ((InvWrapper) handler).getInv();
                if (!(store instanceof SimpleContainer)) return Optional.empty();
            }
            Container horseInventory = null;
            Container bodyArmor = null;
            if (menu.getClass() == HorseInventoryMenu.class && entity instanceof AbstractHorse horse) {
                if (store != horse.getInventory()) return Optional.empty();
                horseInventory = store;
                bodyArmor = horse.getBodyArmorAccess();
                if (bodyArmor == null || bodyArmor == store) return Optional.empty();
            }
            return describeOwned(menu, playerInventory, entity,
                    OwnedBackingProof.entityProof(entity, store, bodyArmor, failureReporter),
                    horseInventory, bodyArmor, null, false, false, false)
                    .map(owned -> new ResolvedTarget(null, List.of(), List.of(position), position,
                            ContainerTarget.entityKey(uuid), BackingContextKind.ENTITY_BOUND, owned));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            failureReporter.accept(failure);
            return Optional.empty();
        }
    }

    /** Still this player's own pet with the same screen and store. Only the screen's reach question now says no. */
    public static boolean isMinistrosityOutOfReach(AbstractContainerMenu menu, ServerPlayer player, Object owner) {
        try {
            return owner instanceof Entity entity && ministrosityStore(menu, player.getInventory(), entity).isPresent()
                    && !menu.stillValid(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /** The pet's own store, if this is its owner's open screen over it. */
    private static Optional<SimpleContainer> ministrosityStore(AbstractContainerMenu menu, Inventory inventory,
            Entity entity) throws ReflectiveOperationException {
        Class<?> menuType = menu.getClass();
        Class<?> entityType = entity.getClass();
        if (!isCataclysmMinistrosityMenu(menu) || menuType.getSuperclass() != AbstractContainerMenu.class
                || !entityType.getName().equals(CATACLYSM_MINISTROSITY_ENTITY)
                || !CATACLYSM_MINISTROSITY_ID.equals(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()))
                || !(entity instanceof TamableAnimal pet) || !(inventory.player instanceof ServerPlayer player)
                || player.getInventory() != inventory || player.containerMenu != menu || player.level() != pet.level()
                || !pet.isTame() || !player.getUUID().equals(pet.getOwnerUUID())
                || menu.slots.size() != MINISTROSITY_VISIBLE_CELLS + 36
                || OwnedBackingProof.readMachineMenuField(menuType, "horse", menu) != pet) {
            return Optional.empty();
        }
        Object store = OwnedBackingProof.readMachineMenuField(entityType, "miniInventory", pet);
        if (!(store instanceof SimpleContainer inventoryStore) || store.getClass() != SimpleContainer.class
                || OwnedBackingProof.readMachineMenuField(menuType, "horseContainer", menu) != store) {
            return Optional.empty();
        }
        return Optional.of(inventoryStore);
    }

    private static Optional<OwnedMenu> describeCataclysmMinistrosity(AbstractContainerMenu menu,
            Inventory inventory, Entity pet, Consumer<Throwable> failureReporter) throws ReflectiveOperationException {
        SimpleContainer store = ministrosityStore(menu, inventory, pet).orElse(null);
        if (store == null || !menu.stillValid(inventory.player)) return Optional.empty();

        Slot first = menu.slots.getFirst();
        if (first == null || !first.getClass().getName().equals(CATACLYSM_MINISTROSITY_SLOT)
                || first.getClass().getSuperclass() != Slot.class || !nativeSlotAccess(first, false)) return Optional.empty();
        Class<?> petSlotType = first.getClass();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || slot.index != i) return Optional.empty();
            if (i < MINISTROSITY_VISIBLE_CELLS) {
                if (slot.getClass() != petSlotType || slot.container != store
                        || slot.getSlotIndex() != i + MINISTROSITY_FIRST_CELL) return Optional.empty();
            } else {
                int playerCell = (i - MINISTROSITY_VISIBLE_CELLS + 9) % 36;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != playerCell) {
                    return Optional.empty();
                }
            }
        }

        var proof = OwnedBackingProof.entityProof(pet, store, failureReporter).prove(store);
        if (!proof.accepted() || proof.cells().size() != MINISTROSITY_VISIBLE_CELLS + MINISTROSITY_FIRST_CELL) {
            return Optional.empty();
        }
        // The native menu never exposes the first two cells. Keep their contents out of menu custody snapshots.
        var cells = proof.cells().subList(MINISTROSITY_FIRST_CELL, proof.cells().size());
        var leaf = cells.getFirst().leaf();
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), cells.size(),
                index -> leaf.read(cells.get(index).index()));
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int i = 0; i < cells.size(); i++) {
            var cell = cells.get(i);
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(leaf.identity(), i, () -> leaf.read(cell.index())))));
        }
        for (int i = cells.size(); i < menu.slots.size(); i++) {
            declared.add(new MenuPhysicalBacking.DeclaredSlot(i, menu.slots.get(i), InventorySlotRole.PLAYER,
                    Optional.empty()));
        }
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(
                pet, List.of(backing), declared, true), cells));
    }

    private static Optional<OwnedMenu> describeCrateCart(AbstractContainerMenu menu, Inventory inventory, Entity cart,
            CrateCartShape shape) throws ReflectiveOperationException {
        if (!shape.namesCart(cart.getClass()) || !menu.getClass().getName().equals(shape.menu())
                || menu.slots.size() != OwnedBackingProof.CRATE_CART_CELLS + CRATE_CART_PLAYER_SLOTS) {
            return Optional.empty();
        }
        Class<?> fieldOwner = shape.backingFieldOwner(cart.getClass());
        if (fieldOwner == null
                || OwnedBackingProof.readCrateCartField(menu.getClass(), "wrappingEntity", Entity.class, menu) != cart) {
            return Optional.empty();
        }
        BlockEntity crate = (BlockEntity) OwnedBackingProof.readCrateCartField(
                fieldOwner, "containedBlockEntity", BlockEntity.class, cart);
        var proof = OwnedBackingProof.crateCartContents(cart, crate, shape.crate());
        if (!proof.accepted()) return Optional.empty();

        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || slot.index != index) return Optional.empty();
            if (index < OwnedBackingProof.CRATE_CART_CELLS) {
                if (slot.container != crate || slot.getSlotIndex() != index || slot instanceof SlotItemHandler
                        || !nativeSlotAccess(slot, false)) return Optional.empty();
                var cell = proof.cells().get(index);
                var access = new MenuSlotAccess(crate, index, () -> cell.leaf().read(cell.index()));
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                        Optional.of(access)));
            } else {
                int playerCell = (index - OwnedBackingProof.CRATE_CART_CELLS + 9) % CRATE_CART_PLAYER_SLOTS;
                if (slot.getClass() != Slot.class || slot.container != inventory || slot.getSlotIndex() != playerCell) {
                    return Optional.empty();
                }
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                        Optional.empty()));
            }
        }
        var leaf = proof.cells().getFirst().leaf();
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read);
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(
                cart, List.of(backing), declared, true), proof.cells(), null, false, true));
    }

    public static boolean isSupplementariesCannonMenu(AbstractContainerMenu menu) {
        return menu.getClass().getName().equals(OwnedBackingProof.SUPPLEMENTARIES_CANNON_MENU);
    }

    private static Optional<OwnedMenu> describeCannonBoat(AbstractContainerMenu menu, Inventory inventory,
            Entity boat) throws ReflectiveOperationException {
        if (!(inventory.player instanceof ServerPlayer opener) || opener.isSpectator()
                || opener.containerMenu != menu || menu.slots.size() != 38) return Optional.empty();
        var leaf = OwnedBackingProof.cannonBoatLeaf(boat, menu);
        if (leaf == null) return Optional.empty();

        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || slot.index != index) return Optional.empty();
            if (index < 2) {
                if (!slot.getClass().getName().equals(OwnedBackingProof.SUPPLEMENTARIES_CANNON_SLOT)
                        || slot.container != leaf.identity() || slot.getContainerSlot() != index
                        || !nativeSlotAccess(slot, false)) return Optional.empty();
                int cell = index;
                var role = index == 0 ? InventorySlotRole.MACHINE_FUEL : InventorySlotRole.MACHINE_INPUT;
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, role,
                        Optional.of(new MenuSlotAccess(leaf.identity(), cell, () -> leaf.read(cell)))));
            } else {
                int playerCell = (index - 2 + 9) % 36;
                if (slot.getClass() != Slot.class || slot.container != inventory
                        || slot.getContainerSlot() != playerCell) return Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                        Optional.empty()));
            }
        }
        var backing = new MenuPhysicalBacking.Backing(leaf.identity(), leaf.size(), leaf::read);
        return Optional.of(new OwnedMenu(new MenuPhysicalBacking.Description(boat, List.of(backing), declared, true),
                List.of(new OwnedBackingProof.Cell(leaf, 0), new OwnedBackingProof.Cell(leaf, 1))));
    }

    private static boolean boundedMenu(AbstractContainerMenu menu, Inventory inventory, int maximumSlots) {
        return menu != null && inventory != null && maximumSlots > 0 && !menu.slots.isEmpty()
                && menu.slots.size() <= maximumSlots && menu.slots.size() <= MenuInventoryLimits.MAX_MENU_DESCRIPTORS;
    }

    /** The key of one placed block, the same for every way its items are moved, so its rows stand together in a lookup. */
    public static String blockKey(Level level, BlockPos pos) {
        return level.dimension().location() + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    /** A native Controller menu that names a different owner or opener cannot use the access fallback. */
    public static boolean xnetControllerAccessConflicts(AbstractContainerMenu menu, BlockEntity owner,
            Inventory inventory) throws ReflectiveOperationException {
        return isXnetControllerMenu(menu) && !matchesXnetControllerAccess(menu, owner, inventory);
    }

    private static boolean matchesXnetControllerAccess(AbstractContainerMenu menu, BlockEntity owner,
            Inventory inventory) throws ReflectiveOperationException {
        Class<?> type = menu.getClass();
        return OwnedBackingProof.readMachineMenuField(type, "be", menu) == owner
                && owner.getBlockPos().equals(OwnedBackingProof.readMachineMenuField(type, "pos", menu))
                && OwnedBackingProof.readMachineMenuField(type, "player", menu) == inventory.player;
    }

    private static Optional<OwnedMenu> describeXnetController(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner) throws ReflectiveOperationException {
        int bays = OwnedBackingProof.XNET_BAYS;
        Class<?> menuClass = menu.getClass();
        if (menu.slots.size() != bays + XNET_PLAYER_SLOTS || !matchesXnetControllerAccess(menu, owner, inventory)
                || !(OwnedBackingProof.readMachineMenuField(menuClass, "inventories", menu) instanceof Map<?, ?> stores)
                || !(stores.get("player") instanceof InvWrapper bank) || bank.getClass() != InvWrapper.class
                || bank.getInv() != inventory) return Optional.empty();

        Object handler = stores.get("container");
        var proof = OwnedBackingProof.xnetControllerBays(owner, handler,
                OwnedBackingProof.readMachineMenuField(menuClass, "factory", menu));
        if (!proof.accepted()) return Optional.empty();

        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot menuSlot = menu.slots.get(index);
            if (!(menuSlot instanceof SlotItemHandler slot) || menuSlot.index != index) {
                return Optional.empty();
            }
            if (index < bays) {
                if (!slot.getClass().getName().equals(MCJTY_MENU + "$3") || !nativeSlotAccess(slot, false)
                        || slot.getItemHandler() != handler || slot.getSlotIndex() != index) return Optional.empty();
                var cell = proof.cells().get(index);
                ItemStack stack = cell.leaf().read(cell.index());
                if (!stack.isEmpty() && !slot.mayPlace(stack)) return Optional.empty();
                var access = new MenuSlotAccess(handler, index, () -> cell.leaf().read(cell.index()));
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.STORAGE,
                        Optional.of(access)));
            } else {
                // ContainerFactory.playerSlots emits main inventory 9..35, then hotbar 0..8.
                int playerIndex = (index - bays + 9) % XNET_PLAYER_SLOTS;
                if (OpeningPlayerSlots.xnetPlayerSlotOwner(slot) != owner || slot.getItemHandler() != bank
                        || slot.getSlotIndex() != playerIndex) return Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER,
                        Optional.empty()));
            }
        }
        var leaf = proof.cells().getFirst().leaf();
        var backing = new MenuPhysicalBacking.Backing(handler, bays, leaf::read);
        var description = new MenuPhysicalBacking.Description(owner, List.of(backing), declared, true);
        return Optional.of(new OwnedMenu(description, proof.cells()));
    }

    // FramedBlocks 10.6.3: the server menu aliases the live block entity and all five cells of its one handler.
    // This selects roles only. The normal owner-field, native leaf and complete-coverage checks still follow.
    private static boolean hasPoweredFramingSawWindow(AbstractContainerMenu menu, Inventory inventory,
            BlockEntity owner) throws ReflectiveOperationException {
        Class<?> ownerType = owner.getClass();
        Class<?> menuType = menu.getClass();
        if (!ownerType.getName().equals(POWERED_SAW_OWNER)
                || menu.slots.size() != POWERED_SAW_CELLS + PLAYER_MAIN_SLOTS
                || OwnedBackingProof.readMachineMenuField(menuType, "blockEntity", menu) != owner) {
            return false;
        }
        Object handler = OwnedBackingProof.readMachineMenuField(ownerType, "itemHandler", owner);
        if (!(handler instanceof ItemStackHandler)
                || !handler.getClass().getName().equals(POWERED_SAW_OWNER + "$1")
                || handler.getClass().getEnclosingClass() != ownerType
                || !handler.getClass().getSuperclass().getName().equals(POWERED_SAW_HANDLER)
                || OwnedBackingProof.readMachineMenuField(menuType, "itemHandler", menu) != handler) {
            return false;
        }
        for (int index = 0; index < POWERED_SAW_CELLS; index++) {
            Slot slot = menu.slots.get(index);
            if (!(slot instanceof SlotItemHandler itemSlot)) return false;
            Class<?> slotType = slot.getClass();
            boolean plain = index == 0 || index == POWERED_SAW_OUTPUT;
            boolean expectedType = plain ? slotType == SlotItemHandler.class
                    : slotType.getName().equals(POWERED_SAW_MENU + "$AdditiveSlot")
                            && slotType.getEnclosingClass() == menuType
                            && slotType.getSuperclass() == SlotItemHandler.class;
            if (!expectedType || !nativeSlotAccess(slot, false) || slot.index != index
                    || itemSlot.getItemHandler() != handler || itemSlot.getSlotIndex() != index) return false;
        }
        for (int index = POWERED_SAW_CELLS; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            // The three inventory rows precede the hotbar in FramedUtils.addPlayerInvSlots.
            int nativeIndex = (index - POWERED_SAW_CELLS + PLAYER_HOTBAR_SLOTS) % PLAYER_MAIN_SLOTS;
            if (slot == null || slot.getClass() != Slot.class || slot.container != inventory
                    || slot.index != index || slot.getContainerSlot() != nativeIndex) return false;
        }
        return true;
    }

    private static Optional<OwnedMenu> describeOwned(AbstractContainerMenu menu, Inventory inventory, Object owner,
            OwnedBackingProof.Inspection proof, Container horseInventory, Container bodyArmor,
            OwnedBackingProof.MachineMenuShape shape, boolean cookingPot, boolean securityCraft, boolean poweredFramingSaw)
            throws ReflectiveOperationException {
        boolean modules = securityCraft && SecurityCraftOwnedScreens.isModuleMenu(menu);
        int playerCells = SecurityCraftOwnedScreens.PLAYER_CELLS;
        int lensCells = 0;
        if (securityCraft && !modules) {
            lensCells = SecurityCraftOwnedScreens.lensCells(menu);
            if (menu.slots.size() != playerCells + lensCells
                    || !SecurityCraftOwnedScreens.matchesLensOwner(menu, owner)) return Optional.empty();
        }
        boolean horseEquipment = bodyArmor != null;
        boolean interfaceMenu = shape != null && isRefinedStorageInterfaceMenu(menu);
        if (horseEquipment && (menu.slots.size() < 2
                || !isVanillaHorseSaddleSlot(menu.slots.get(0), horseInventory)
                || !isVanillaHorseArmorSlot(menu.slots.get(1), menu, bodyArmor))) {
            return Optional.empty();
        }
        var declared = new ArrayList<MenuPhysicalBacking.DeclaredSlot>();
        var backings = new ArrayList<ProjectedBacking>();
        var byLeaf = new IdentityHashMap<Object, ProjectedBacking>();
        var windows = new IdentityHashMap<Object, Boolean>();
        var originalCells = new ArrayList<OwnedBackingProof.Cell>();
        var actualSlots = new IdentityHashMap<Slot, Boolean>();
        int projectedCells = 0;
        int examinedCells = 0;
        // Only describeMcJtyInfuser can pass a proven GenericContainer slot to the menu-aware classifier.
        AbstractContainerMenu roleMenu = owner instanceof BlockEntity
                && !menu.getClass().getName().equals(StandardPhysicalMenuAdapter.MCJTY_GENERIC_CONTAINER) ? menu : null;
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || slot.container == null || actualSlots.put(slot, true) != null) return Optional.empty();
            // Mantle delegates item access to its parent. Keep the wrapper as the observed menu row.
            boolean mantleWrapper = owner instanceof BlockEntity && shape == null
                    && MANTLE_WRAPPER_SLOT.equals(slot.getClass().getName());
            Slot custodySlot = mantleWrapper ? mantleParent(slot) : slot;
            if (custodySlot == null) return Optional.empty();
            boolean playerSlot = slot.container == inventory || OpeningPlayerSlots.isOpeningPlayerSlot(slot, inventory);
            if (securityCraft && playerSlot != (modules ? index < playerCells : index >= lensCells)) {
                return Optional.empty();
            }
            if (playerSlot) {
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, InventorySlotRole.PLAYER, Optional.empty()));
                continue;
            }
            boolean armorSlot = horseEquipment && index == 1;
            boolean cookingPotResult = cookingPot && index == COOKING_POT_RESULT;
            boolean moduleSlot = modules && SecurityCraftOwnedScreens.knownModuleSlot(menu, slot);
            InventorySlotRole namedRole = owner instanceof BlockEntity && shape == null && !securityCraft
                    && !cookingPot && !mantleWrapper ? NamedMachineStores.KNOWN.role(slot) : null;
            if (slot.container instanceof Inventory || (!armorSlot
                    && (slot.container == bodyArmor
                    || (!mantleWrapper && !moduleSlot && namedRole == null
                            && !nativeSlotAccess(slot, cookingPotResult))))) {
                return Optional.empty();
            }
            Object store = custodySlot instanceof SlotItemHandler itemSlot
                    ? itemSlot.getItemHandler() : custodySlot.container;
            var result = proof.prove(store);
            boolean namedGhost = shape != null && slot.getClass().getName().equals(shape.ghostSlot());
            if (!result.accepted()) {
                if (securityCraft || result.refusal() != OwnedBackingProof.Refusal.NO_OWNER_FIELD) return Optional.empty();
                if (namedRole != null && !namedRole.isRealDeviceCustody()) {
                    declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, namedRole, Optional.empty()));
                    continue;
                }
                boolean ghost = namedGhost ? isMachineFilterSlot(slot, shape)
                        : StandardPhysicalMenuAdapter.classifyOwnedSlot(slot, false) == InventorySlotRole.GHOST_FILTER;
                if (!ghost) return Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(
                        index, slot, InventorySlotRole.GHOST_FILTER, Optional.empty()));
                continue;
            }
            boolean interfaceExport = interfaceMenu && namedGhost && index >= OwnedBackingProof.INTERFACE_EXPORT_CELLS
                    && index < INTERFACE_UPGRADE;
            if ((namedGhost && !interfaceExport)
                    || (cookingPot && result.cells().size() != COOKING_POT_FIRST_PLAYER_SLOT)) {
                return Optional.empty();
            }
            if (windows.put(store, true) == null) {
                examinedCells += result.cells().size();
                if (examinedCells > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) return Optional.empty();
                for (var cell : result.cells()) {
                    var backing = byLeaf.get(cell.leaf().identity());
                    if (backing == null) {
                        if (byLeaf.size() >= MenuInventoryLimits.MAX_BACKING_OBJECTS) return Optional.empty();
                        backing = new ProjectedBacking(cell.leaf());
                        byLeaf.put(cell.leaf().identity(), backing);
                        backings.add(backing);
                    }
                    if (backing.add(cell.index()) && ++projectedCells > MenuInventoryLimits.MAX_DEVICE_CUSTODY_CELLS) {
                        return Optional.empty();
                    }
                }
            }
            int nativeIndex = custodySlot.getSlotIndex();
            if (nativeIndex < 0 || nativeIndex >= result.cells().size()) return Optional.empty();
            InventorySlotRole securityCraftRole = null;
            if (securityCraft) {
                if (nativeIndex != (modules ? index - playerCells : index)
                        || result.cells().size() != (modules ? menu.slots.size() - playerCells : lensCells)) {
                    return Optional.empty();
                }
                securityCraftRole = SecurityCraftOwnedScreens.role(menu, slot).orElse(null);
                if (securityCraftRole == null) return Optional.empty();
            }
            var cell = result.cells().get(nativeIndex);
            var backing = byLeaf.get(cell.leaf().identity());
            int projected = backing.indices.get(cell.index());
            var role = poweredFramingSaw
                    ? (nativeIndex == POWERED_SAW_OUTPUT ? InventorySlotRole.MACHINE_OUTPUT : InventorySlotRole.STORAGE)
            : cookingPot ? cookingPotRole(index) : namedRole != null ? namedRole
                    : interfaceExport ? InventorySlotRole.STORAGE
                    : shape == null ? securityCraftRole : shape.slotRoles().get(slot.getClass().getName());
            if (role == null) {
                role = horseEquipment && index < 2
                        ? InventorySlotRole.STORAGE
                        : StandardPhysicalMenuAdapter.classifyOwnedSlot(roleMenu, slot, true);
            }
            var previous = backing.represented.putIfAbsent(projected, new RepresentedCell(role, mantleWrapper));
            if (previous != null && (previous.role() != role || previous.wrapped() || mantleWrapper)) {
                return Optional.empty();
            }
            declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot, role, Optional.of(
                    new MenuSlotAccess(cell.leaf().identity(), projected, () -> cell.leaf().read(cell.index())))));
            originalCells.add(cell);
        }
        if (backings.isEmpty() || backings.stream().anyMatch(
                backing -> backing.represented.size() != backing.nativeCells.size())) return Optional.empty();
        var description = new MenuPhysicalBacking.Description(owner,
                backings.stream().map(ProjectedBacking::describe).toList(), declared, true);
        return Optional.of(new OwnedMenu(description, originalCells, null, poweredFramingSaw, false));
    }

    private static Slot mantleParent(Slot wrapper) throws ReflectiveOperationException {
        Class<?> type = wrapper.getClass();
        if (type.getSuperclass() != Slot.class) return null;
        var field = type.getDeclaredField("parent");
        int modifiers = field.getModifiers();
        if (field.getType() != Slot.class || !Modifier.isPublic(modifiers) || !Modifier.isFinal(modifiers)
                || Modifier.isStatic(modifiers) || !field.trySetAccessible()) return null;
        Slot parent = (Slot) field.get(wrapper);
        if (parent == null || MANTLE_WRAPPER_SLOT.equals(parent.getClass().getName())
                || parent.container != wrapper.container || !nativeSlotAccess(parent, false)
                || parent.getSlotIndex() != wrapper.getSlotIndex()) return null;
        return parent;
    }

    private static boolean isMachineFilterSlot(Slot slot, OwnedBackingProof.MachineMenuShape shape)
            throws ReflectiveOperationException {
        if (slot.container.getClass() != SimpleContainer.class) return false;
        Object type = OwnedBackingProof.readMachineMenuField(slot.getClass(), shape.ghostTypeField(), slot);
        return type instanceof Enum<?> slotType && shape.ghostTypes().contains(slotType.name());
    }

    private static boolean isVanillaHorseSaddleSlot(Slot slot, Container store) {
        return slot != null && slot.container == store && slot.index == 0 && slot.getContainerSlot() == 0
                && slot.getClass().getSuperclass() == Slot.class && isAnonymousHorseMenuSlot(slot.getClass());
    }

    static boolean isVanillaHorseArmorSlot(Slot slot, AbstractContainerMenu menu, Container access) {
        if (slot == null || access == null || menu == null || menu.getClass() != HorseInventoryMenu.class
                || slot.container != access || slot.index != 1 || slot.getContainerSlot() != 0
                || menu.slots.size() < 2 || menu.slots.get(1) != slot) return false;
        Class<?> type = slot.getClass();
        Class<?> superclass = type.getSuperclass();
        // Vanilla's body equipment slot delegates its actual cell access to its backing container.
        // Defence in depth, on purpose: the superclass name, the direct Slot parent and the declared-method checks
        // back each other (and the anonymous-class check) up, so in vanilla no single one of them is testable alone.
        if (!isAnonymousHorseMenuSlot(type) || superclass.getSuperclass() != Slot.class
                || !superclass.getName().equals("net.minecraft.world.inventory.ArmorSlot")) return false;
        for (var method : type.getDeclaredMethods()) {
            if (SLOT_ACCESS.contains(method.getName())) return false;
        }
        return true;
    }

    private static boolean isAnonymousHorseMenuSlot(Class<?> type) {
        return type.isAnonymousClass() && type.getEnclosingClass() == HorseInventoryMenu.class;
    }

    private static boolean isOwnedCookingPot(AbstractContainerMenu menu, Inventory playerInventory, BlockEntity owner)
            throws ReflectiveOperationException {
        Class<?> ownerType = owner.getClass();
        Class<?> menuType = menu.getClass();
        if (!ownerType.getName().equals(COOKING_POT) || menu.slots.size() != 45
                || OwnedBackingProof.readMachineMenuField(menuType, "blockEntity", menu) != owner) return false;

        Object inventory = OwnedBackingProof.readMachineMenuField(ownerType, "inventory", owner);
        if (!(inventory instanceof ItemStackHandler handler)
                || !handler.getClass().getName().equals(COOKING_POT + "$1")
                || OwnedBackingProof.readMachineMenuField(menuType, "inventory", menu) != handler) return false;

        for (int index = 0; index < COOKING_POT_FIRST_PLAYER_SLOT; index++) {
            Slot slot = menu.slots.get(index);
            if (!(slot instanceof SlotItemHandler itemSlot) || slot.index != index
                    || !isCookingPotSlotClass(slot.getClass(), index)
                    || itemSlot.getItemHandler() != handler || itemSlot.getSlotIndex() != index) return false;
        }
        Slot result = menu.slots.get(COOKING_POT_RESULT);
        if (OwnedBackingProof.readMachineMenuField(result.getClass(), "cookingPot", result) != owner
                || OwnedBackingProof.readMachineMenuField(result.getClass(), "player", result)
                        != playerInventory.player) return false;

        for (int index = COOKING_POT_FIRST_PLAYER_SLOT; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            int playerCell = index < 36 ? index : index - 36;
            if (slot == null || slot.getClass() != Slot.class || slot.index != index
                    || slot.container != playerInventory || slot.getSlotIndex() != playerCell) return false;
        }
        return true;
    }

    private static boolean isCookingPotSlotClass(Class<?> type, int index) {
        return switch (index) {
            case COOKING_POT_DISPLAY -> type.getName().equals(COOKING_POT_SLOT_PACKAGE + "CookingPotMealSlot");
            case COOKING_POT_BOWL -> type.getName().equals(COOKING_POT_MENU + "$1");
            case COOKING_POT_RESULT -> type.getName().equals(COOKING_POT_SLOT_PACKAGE + "CookingPotResultSlot")
                    && type.getSuperclass() == SlotItemHandler.class;
            default -> type == SlotItemHandler.class;
        };
    }

    private static InventorySlotRole cookingPotRole(int index) {
        return switch (index) {
            case COOKING_POT_DISPLAY -> InventorySlotRole.DISPLAY_ONLY;
            case COOKING_POT_RESULT -> InventorySlotRole.MACHINE_OUTPUT;
            default -> InventorySlotRole.MACHINE_INPUT;
        };
    }

    static boolean nativeSlotAccess(Slot slot, boolean cookingPotResult) {
        Class<?> base = slot instanceof SlotItemHandler ? SlotItemHandler.class : Slot.class;
        for (Class<?> at = slot.getClass(); at != base; at = at.getSuperclass()) {
            for (var method : at.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || !SLOT_ACCESS.contains(method.getName())) continue;
                // The pinned result counts crafted items and then calls SlotItemHandler.remove(int).
                if (cookingPotResult && method.getName().equals("remove") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == int.class && method.getReturnType() == ItemStack.class) {
                    continue;
                }
                return false;
            }
        }
        return true;
    }

    private record RepresentedCell(InventorySlotRole role, boolean wrapped) {}

    private static final class ProjectedBacking {
        private final OwnedBackingProof.Leaf leaf;
        private final Map<Integer, Integer> indices = new HashMap<>();
        private final Map<Integer, RepresentedCell> represented = new HashMap<>();
        private final List<Integer> nativeCells = new ArrayList<>();

        ProjectedBacking(OwnedBackingProof.Leaf leaf) { this.leaf = leaf; }

        boolean add(int cell) {
            if (indices.putIfAbsent(cell, nativeCells.size()) != null) return false;
            nativeCells.add(cell);
            return true;
        }

        MenuPhysicalBacking.Backing describe() {
            var cells = List.copyOf(nativeCells);
            return new MenuPhysicalBacking.Backing(leaf.identity(), cells.size(), index -> leaf.read(cells.get(index)));
        }
    }

    public record OwnedMenu(MenuPhysicalBacking.Description description, List<OwnedBackingProof.Cell> nativeCells,
            BlockEntity scannerPartner,
            boolean poweredFramingSaw,
            boolean crateCart) {
        public OwnedMenu(MenuPhysicalBacking.Description description, List<OwnedBackingProof.Cell> nativeCells) {
            this(description, nativeCells, null, false, false);
        }

        public OwnedMenu {
            nativeCells = List.copyOf(nativeCells);
        }

        public boolean sameNativeCells(OwnedMenu next) {
            if (description.ownerIdentity() != next.description.ownerIdentity()
                    || scannerPartner != next.scannerPartner
                    || poweredFramingSaw != next.poweredFramingSaw
                    || crateCart != next.crateCart
                    || nativeCells.size() != next.nativeCells.size()) return false;
            for (int index = 0; index < nativeCells.size(); index++) {
                var a = nativeCells.get(index);
                var b = next.nativeCells.get(index);
                if (a.index() != b.index() || a.leaf().identity() != b.leaf().identity()
                        || a.leaf().contentsIdentity() != b.leaf().contentsIdentity()
                        || a.leaf().size() != b.leaf().size()) return false;
            }
            return true;
        }
    }

    static boolean isCurrentMember(
            BlockEntity describedMember,
            Level expectedLevel,
            BlockPos describedPosition,
            BlockEntity liveMember) {
        return describedMember != null
                && describedPosition != null
                && !describedMember.isRemoved()
                && describedMember.getLevel() == expectedLevel
                && describedMember.getBlockPos().equals(describedPosition)
                && liveMember == describedMember;
    }

    static Optional<Container> selectDeviceBacking(
            AbstractContainerMenu menu, Container playerInventory, int maximumSlots) {
        // A malformed exact layout cannot gain custody through the single-container fallback.
        if (menu == null || isSecurityCraftScannerMenu(menu) || DraconicOwnedMachines.isChestMenu(menu)
                || isXnetControllerMenu(menu)
                || playerInventory == null || maximumSlots < 1
                || menu.slots.size() > maximumSlots
                || menu.slots.size() > MenuInventoryLimits.MAX_MENU_DESCRIPTORS) {
            return Optional.empty();
        }
        Map<Container, Boolean> deviceContainers = new IdentityHashMap<>();
        for (Slot slot : menu.slots) {
            if (slot == null) return Optional.empty();
            Container candidate = slot.container;
            if (candidate == null) return Optional.empty();
            if (candidate == playerInventory || candidate instanceof Inventory
                    || OpeningPlayerSlots.isOpeningPlayerSlot(slot, playerInventory)) continue;
            if (isCrafterPreviewSlot(menu, slot)) continue;
            deviceContainers.put(candidate, Boolean.TRUE);
            if (deviceContainers.size() > 1) return Optional.empty();
        }
        if (deviceContainers.size() != 1) return Optional.empty();
        Container only = deviceContainers.keySet().iterator().next();
        if (menu.getClass() == CrafterMenu.class && only.getClass() != CrafterBlockEntity.class) return Optional.empty();
        return Optional.of(only);
    }

    /** The exact vanilla crafter screen's preview slot (index 45 of 46, exact classes): it holds no stored item. */
    static boolean isCrafterPreviewSlot(AbstractContainerMenu menu, Slot slot) {
        return menu.getClass() == CrafterMenu.class && menu.slots.size() == 46 && menu.slots.get(45) == slot
                && slot.getClass() == NonInteractiveResultSlot.class
                && slot.container != null && slot.container.getClass() == ResultContainer.class;
    }

    private static List<BlockEntity> members(
            Container container, CompoundMemberResolver compoundMemberResolver) {
        if (container instanceof BlockEntity blockEntity) return List.of(blockEntity);
        if (container instanceof CompoundContainer compound) {
            List<Container> parts;
            try {
                parts = compoundMemberResolver.members(compound);
            } catch (RuntimeException | LinkageError failure) {
                return List.of();
            }
            if (parts == null || parts.size() != 2 || parts.get(0) == parts.get(1)) {
                return List.of();
            }
            List<BlockEntity> blockEntities = new ArrayList<>(2);
            for (Container part : parts) {
                if (!(part instanceof BlockEntity blockEntity)) return List.of();
                blockEntities.add(blockEntity);
            }
            return List.copyOf(blockEntities);
        }
        return List.of();
    }

    private static List<Container> compoundMembers(CompoundContainer compound) {
        CompoundContainerAccessor accessor = (CompoundContainerAccessor) (Object) compound;
        return List.of(accessor.eventtrail$firstContainer(), accessor.eventtrail$secondContainer());
    }

    @FunctionalInterface
    interface CompoundMemberResolver {
        List<Container> members(CompoundContainer compound);
    }

    public record ResolvedTarget(
            Container backingContainer,
            List<BlockEntity> ownershipMembers,
            List<BlockPos> canonicalBackingPositions,
            BlockPos accessPosition,
            String stableContextKey,
            BackingContextKind backingContextKind,
            OwnedMenu ownedMenu) {
        public ResolvedTarget(Container backingContainer, List<BlockEntity> ownershipMembers,
                List<BlockPos> canonicalBackingPositions, BlockPos accessPosition, String stableContextKey,
                BackingContextKind backingContextKind) {
            this(backingContainer, ownershipMembers, canonicalBackingPositions, accessPosition,
                    stableContextKey, backingContextKind, null);
        }

        public ResolvedTarget {
            if (ownedMenu == null) Objects.requireNonNull(backingContainer, "backingContainer");
            ownershipMembers = List.copyOf(ownershipMembers);
            canonicalBackingPositions = List.copyOf(canonicalBackingPositions);
            if (canonicalBackingPositions.isEmpty()) {
                throw new IllegalArgumentException("canonicalBackingPositions must not be empty");
            }
            accessPosition = Objects.requireNonNull(accessPosition, "accessPosition").immutable();
            if (stableContextKey == null || stableContextKey.isBlank()) {
                throw new IllegalArgumentException("stableContextKey must not be blank");
            }
            backingContextKind = Objects.requireNonNull(backingContextKind, "backingContextKind");
        }
    }
}
