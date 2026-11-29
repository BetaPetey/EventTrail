package io.github.betapetey.eventtrail.inventory.adapters.bumblezone;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;

/** Exact Crystalline Flower menu over the two stored stacks at the bottom of its pillar. */
public final class BumblezoneMenuAdapter implements MenuTransactionAdapter {
    // F1-F5: exact server menu, its input container, and its three custom slot classes.
    private static final String MENU_CLASS = "com.telepathicgrunt.the_bumblezone.menus.CrystallineFlowerMenu";
    private static final String INPUT_CONTAINER_CLASS = MENU_CLASS + "$1";
    private static final String CONSUME_SLOT_CLASS = MENU_CLASS + "$2";
    private static final String BOOK_SLOT_CLASS = MENU_CLASS + "$3";
    private static final String RESULT_SLOT_CLASS = MENU_CLASS + "$4";
    // F6-F7: the store's block entity and the block that opens its menu.
    private static final String BLOCK_ENTITY_CLASS =
            "com.telepathicgrunt.the_bumblezone.blocks.blockentities.CrystallineFlowerBlockEntity";
    private static final String BLOCK_CLASS = "com.telepathicgrunt.the_bumblezone.blocks.CrystallineFlower";
    // F1: the menu's four declared fields.
    private static final String BLOCK_ENTITY_FIELD = "crystallineFlowerBlockEntity";
    private static final String CONSUME_FIELD = "consumeSlot";
    private static final String BOOK_FIELD = "bookSlot";
    private static final String RESULT_FIELD = "enchantedSlot";
    // F6: the two no-argument getters expose the block entity's own stored stacks.
    private static final String CONSUME_GETTER = "getConsumeSlotItems";
    private static final String BOOK_GETTER = "getBookSlotItems";
    private static final String GETTER_DESCRIPTOR = "()Lnet/minecraft/world/item/ItemStack;";
    // F1 constructor: three menu cells, followed by the main inventory and the hotbar.
    private static final int CONSUME_CELL = 0;
    private static final int BOOK_CELL = 1;
    private static final int RESULT_CELL = 2;
    private static final int INPUT_CELLS = 3;
    private static final int PLAYER_FIRST = 3;
    private static final int HOTBAR_FIRST = 30;
    private static final int TOTAL_SLOTS = 39;
    private static final int MAIN_INVENTORY_FIRST = 9;
    // F6: only consume and book are stored; vanilla Inventory includes armor and offhand.
    private static final int STORE_CELLS = 2;
    private static final int PLAYER_INVENTORY_SIZE = 41;
    // Pinned mod id and the adapter's row and backing identities.
    private static final String MOD_NAMESPACE = "the_bumblezone";
    private static final String ADAPTER_ID = "the_bumblezone-7.17.3-crystalline-flower";
    private static final String BACKING_KEY_PREFIX = "bumblezone:crystalline_flower:";
    private static final String SITE = "adapter:BumblezoneMenuAdapter.";
    private static final String DESCRIBE_SITE = SITE + "describePhysicalBacking";
    private static final String RESOLVE_SITE = SITE + "resolveMenuBackingTarget";

    public BumblezoneMenuAdapter() {
    }

    @Override public String adapterId() { return ADAPTER_ID; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        Class<?> actual = context.menu().getClass();
        if (MENU_CLASS.equals(actual.getName())) return AdapterMatch.SUPPORTED;
        for (Class<?> parent = actual.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            if (MENU_CLASS.equals(parent.getName())) return AdapterMatch.AMBIGUOUS;
        }
        return AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return withProof(context, RESOLVE_SITE, (proof, target) -> target);
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return withProof(context, SITE + "resolveContainerAccessTarget",
                (proof, target) -> new MenuAccessTarget(target, proof.blockId()));
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        return withProof(context, DESCRIBE_SITE, (proof, target) -> proof.describe());
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (context == null || context.player() == null || context.menu() == null || slot == null
                || !MENU_CLASS.equals(context.menu().getClass().getName())) return InventorySlotRole.UNKNOWN;
        try {
            if (slot.getClass() == Slot.class && slot.container == context.player().getInventory()) {
                return InventorySlotRole.PLAYER;
            }
            AbstractContainerMenu menu = context.menu();
            Slot consume = readSlot(menu, CONSUME_FIELD);
            Slot book = readSlot(menu, BOOK_FIELD);
            Slot result = readSlot(menu, RESULT_FIELD);
            if (slot == consume || slot == book) return InventorySlotRole.STORAGE;
            return slot == result ? InventorySlotRole.CRAFTING_OUTPUT : InventorySlotRole.UNKNOWN;
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.THE_BUMBLEZONE, SITE + "classifySlot", failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    private static <T> Optional<T> withProof(MenuAdapterContext context, String site,
            BiFunction<Proof, ContainerTarget, T> read) {
        try {
            // The tracker resolves the target before describing the backing.
            Proof proof = prove(context, DESCRIBE_SITE.equals(site) || RESOLVE_SITE.equals(site));
            return proof == null ? Optional.empty() : Optional.of(read.apply(proof, proof.target()));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.THE_BUMBLEZONE, site, failure);
            return Optional.empty();
        }
    }

    private static Proof prove(MenuAdapterContext context, boolean warnOnLayout) throws ReflectiveOperationException {
        if (context == null || context.menu() == null || context.player() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || !MENU_CLASS.equals(menu.getClass().getName())
                || CommandPresence.inCommand()) return null;

        Inventory inventory = player.getInventory();
        if (menu.slots.size() != TOTAL_SLOTS || inventory == null
                || inventory.getContainerSize() != PLAYER_INVENTORY_SIZE) return null;

        Object owner = readField(menu, BLOCK_ENTITY_FIELD, BLOCK_ENTITY_CLASS);
        Slot consume = readSlot(menu, CONSUME_FIELD);
        Slot book = readSlot(menu, BOOK_FIELD);
        Slot result = readSlot(menu, RESULT_FIELD);
        if (!(owner instanceof BlockEntity blockEntity) || !BLOCK_ENTITY_CLASS.equals(owner.getClass().getName())
                || !matchesDeviceSlot(menu, consume, CONSUME_CELL, CONSUME_SLOT_CLASS)
                || !matchesDeviceSlot(menu, book, BOOK_CELL, BOOK_SLOT_CLASS)
                || !matchesDeviceSlot(menu, result, RESULT_CELL, RESULT_SLOT_CLASS)
                || !(consume.container instanceof SimpleContainer input)
                || !INPUT_CONTAINER_CLASS.equals(input.getClass().getName())
                || input.getContainerSize() != INPUT_CELLS || consume.container == inventory
                || book.container != input || result.container != input
                || !matchesPlayerSlots(menu, inventory)) {
            if (warnOnLayout) RecordingGaps.bindingShapeFailed(AdapterKey.THE_BUMBLEZONE, DESCRIBE_SITE);
            return null;
        }

        Level level = player.level();
        BlockPos position = blockEntity.getBlockPos().immutable();
        if (level == null || !level.hasChunkAt(position) || blockEntity.getLevel() != level
                || blockEntity.isRemoved() || level.getBlockEntity(position) != blockEntity) return null;
        Block block = blockEntity.getBlockState().getBlock();
        if (!BLOCK_CLASS.equals(block.getClass().getName()) || level.getBlockState(position).getBlock() != block
                || MenuPhysicalBlockTarget.fromBlockEntity(blockEntity, level, level.dimension()).isEmpty()
                || !Container.stillValidBlockEntity(blockEntity, player)) return null;
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(block);
        if (blockId == null || !MOD_NAMESPACE.equals(blockId.getNamespace())) return null;

        Method consumeGetter = stackGetter(blockEntity.getClass(), CONSUME_GETTER);
        Method bookGetter = stackGetter(blockEntity.getClass(), BOOK_GETTER);
        // Both click boundaries must prove that the menu copy agrees with its live owner.
        if (!sameStack(invokeStack(consumeGetter, blockEntity), consume.getItem())
                || !sameStack(invokeStack(bookGetter, blockEntity), book.getItem())) return null;

        return new Proof(player, menu, blockEntity, consume, book, result, position, block, blockId.toString(),
                consumeGetter, bookGetter);
    }

    private static boolean matchesDeviceSlot(AbstractContainerMenu menu, Slot slot, int cell, String className) {
        return slot != null && menu.slots.get(cell) == slot && className.equals(slot.getClass().getName())
                && slot.index == cell && slot.getContainerSlot() == cell;
    }

    private static boolean matchesPlayerSlots(AbstractContainerMenu menu, Inventory inventory) {
        for (int index = PLAYER_FIRST; index < TOTAL_SLOTS; index++) {
            Slot slot = menu.slots.get(index);
            int cell = index < HOTBAR_FIRST ? index - PLAYER_FIRST + MAIN_INVENTORY_FIRST : index - HOTBAR_FIRST;
            if (slot == null || slot.getClass() != Slot.class || slot.index != index || slot.container != inventory
                    || slot.getContainerSlot() != cell) return false;
        }
        return true;
    }

    private static boolean sameStack(ItemStack stored, ItemStack shown) {
        return stored != null && shown != null
                && (stored == shown || (stored.isEmpty() && shown.isEmpty()) || ItemStack.matches(stored, shown));
    }

    private static Slot readSlot(AbstractContainerMenu menu, String name) {
        return (Slot) readField(menu, name, Slot.class.getName());
    }

    private static Object readField(AbstractContainerMenu menu, String name, String expectedType) {
        Class<?> owner = menu.getClass();
        try {
            Field field = owner.getDeclaredField(name);
            if (Modifier.isStatic(field.getModifiers()) || !expectedType.equals(field.getType().getName())) {
                throw MissingAdapterMemberException.inaccessible(owner.getName(), name, "", null);
            }
            field.setAccessible(true);
            return field.get(menu);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, "", failure);
        } catch (ReflectiveOperationException | InaccessibleObjectException | SecurityException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, "", failure);
        }
    }

    private static Method stackGetter(Class<?> owner, String name) {
        try {
            Method method = owner.getDeclaredMethod(name);
            if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != ItemStack.class) {
                throw MissingAdapterMemberException.inaccessible(owner.getName(), name, GETTER_DESCRIPTOR, null);
            }
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException | InaccessibleObjectException | SecurityException failure) {
            if (failure instanceof NoSuchMethodException) {
                throw MissingAdapterMemberException.missing(owner.getName(), name, GETTER_DESCRIPTOR, failure);
            }
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, GETTER_DESCRIPTOR, failure);
        }
    }

    private static ItemStack invokeStack(Method getter, BlockEntity blockEntity) throws ReflectiveOperationException {
        return (ItemStack) getter.invoke(blockEntity);
    }

    /** The ownership and mirror proof is rebuilt for each call. */
    private record Proof(ServerPlayer player, AbstractContainerMenu menu, BlockEntity blockEntity,
            Slot consume, Slot book, Slot result, BlockPos position, Block block, String blockId,
            Method consumeGetter, Method bookGetter) {
        ContainerTarget target() {
            String dimension = player.level().dimension().location().toString();
            String key = BACKING_KEY_PREFIX + dimension + ":" + position.getX() + "," + position.getY()
                    + "," + position.getZ();
            return ContainerTarget.block(dimension, position, DisplayNameResolver.blockDisplayName(block),
                    BackingContextKind.WORLD_BLOCK, key);
        }

        MenuPhysicalBacking.Description describe() {
            List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(TOTAL_SLOTS);
            slots.add(storageSlot(CONSUME_CELL, consume));
            slots.add(storageSlot(BOOK_CELL, book));
            slots.add(new MenuPhysicalBacking.DeclaredSlot(RESULT_CELL, result, InventorySlotRole.CRAFTING_OUTPUT,
                    Optional.empty()));
            for (int index = PLAYER_FIRST; index < TOTAL_SLOTS; index++) {
                slots.add(new MenuPhysicalBacking.DeclaredSlot(index, menu.slots.get(index), InventorySlotRole.PLAYER,
                        Optional.empty()));
            }
            return new MenuPhysicalBacking.Description(blockEntity,
                    List.of(new MenuPhysicalBacking.Backing(blockEntity, STORE_CELLS, this::readCell)),
                    slots, true, List.of(blockEntity));
        }

        private MenuPhysicalBacking.DeclaredSlot storageSlot(int cell, Slot slot) {
            return new MenuPhysicalBacking.DeclaredSlot(cell, slot, InventorySlotRole.STORAGE,
                    Optional.of(new MenuSlotAccess(blockEntity, cell, () -> readCell(cell))));
        }

        private ItemStack readCell(int cell) {
            Method getter = switch (cell) {
                case CONSUME_CELL -> consumeGetter;
                case BOOK_CELL -> bookGetter;
                default -> throw new IllegalArgumentException("Unknown Crystalline Flower storage cell");
            };
            try {
                return Objects.requireNonNull(invokeStack(getter, blockEntity), "Crystalline Flower stored stack");
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot read the Crystalline Flower stored stack", failure);
            }
        }
    }
}
