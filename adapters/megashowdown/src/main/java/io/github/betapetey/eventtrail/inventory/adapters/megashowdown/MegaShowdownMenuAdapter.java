package io.github.betapetey.eventtrail.inventory.adapters.megashowdown;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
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

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Exact item-bound storage for Mega Showdown's Tera Pouch and Zygarde Cube screens. */
public final class MegaShowdownMenuAdapter implements MenuTransactionAdapter {
    private static final String CARRIER_NAMESPACE = "mega_showdown";
    private static final String KEY_PREFIX = "megashowdown:";
    private static final String SITE_PREFIX = "adapter:MegaShowdownMenuAdapter.";
    private static final String DESCRIBE_SITE = SITE_PREFIX + "describePhysicalBacking";
    private static final String RESOLVE_SITE = SITE_PREFIX + "resolveMenuBackingTarget";
    private static final int PLAYER_INVENTORY_SIZE = 41;
    private static final int PLAYER_MAIN_FIRST = 9;

    // F1 addStorageInventory offsets 6-111: 19 storage slots before any player slot.
    private static final int TERA_STORE_CELLS = 19;
    private static final int TERA_PLAYER_FIRST = TERA_STORE_CELLS;
    // F1 addPlayerInventory offsets 15-47 and addPlayerHotbar offsets 8-28: 27 main slots, then 9 hotbar slots.
    private static final int TERA_HOTBAR_FIRST = 46;
    private static final int TERA_TOTAL_SLOTS = 55;

    // F2 constructor offsets 89-141: 2 storage slots, then 27 main slots and 9 hotbar slots.
    private static final int ZYGARDE_STORE_CELLS = 2;
    private static final int ZYGARDE_PLAYER_FIRST = ZYGARDE_STORE_CELLS;
    private static final int ZYGARDE_HOTBAR_FIRST = 29;
    private static final int ZYGARDE_TOTAL_SLOTS = 38;

    private enum Variant {
        TERA("com.github.yajatkaul.mega_showdown.screen.custom.handler.TeraPouchScreenHandler",
                "com.github.yajatkaul.mega_showdown.screen.custom.slot.TeraShardSlots", "pouch",
                TERA_STORE_CELLS, TERA_TOTAL_SLOTS, TERA_PLAYER_FIRST, TERA_HOTBAR_FIRST,
                "Tera Pouch", "tera_pouch"),
        ZYGARDE("com.github.yajatkaul.mega_showdown.screen.custom.handler.ZygardeCubesScreenHandler",
                "com.github.yajatkaul.mega_showdown.screen.custom.slot.ZygardeSlots", "cube",
                ZYGARDE_STORE_CELLS, ZYGARDE_TOTAL_SLOTS, ZYGARDE_PLAYER_FIRST, ZYGARDE_HOTBAR_FIRST,
                "Zygarde Cube", "zygarde_cube");

        final String menuClass;
        final String slotClass;
        final String carrierField;
        final int storeCells;
        final int totalSlots;
        final int playerFirst;
        final int hotbarFirst;
        final String label;
        final String keyKind;

        Variant(String menuClass, String slotClass, String carrierField, int storeCells, int totalSlots,
                int playerFirst, int hotbarFirst, String label, String keyKind) {
            this.menuClass = menuClass;
            this.slotClass = slotClass;
            this.carrierField = carrierField;
            this.storeCells = storeCells;
            this.totalSlots = totalSlots;
            this.playerFirst = playerFirst;
            this.hotbarFirst = hotbarFirst;
            this.label = label;
            this.keyKind = keyKind;
        }

        static Variant forClass(Class<?> type) {
            String name = type.getName();
            if (TERA.menuClass.equals(name)) return TERA;
            if (ZYGARDE.menuClass.equals(name)) return ZYGARDE;
            return null;
        }
    }

    private record Proof(Variant variant, ServerPlayer player, SimpleContainer store, ItemStack carrier,
                         int carrierSlot, String carrierId) {}

    // Cache the reflected member by exact class. A failed lookup throws and leaves no cached value.
    private static final ClassValue<Field> CARRIER_FIELDS = new ClassValue<>() {
        @Override
        protected Field computeValue(Class<?> owner) {
            String name = Variant.forClass(owner).carrierField;
            try {
                Field field = owner.getDeclaredField(name);
                if (field.getType() != ItemStack.class || Modifier.isStatic(field.getModifiers())) {
                    throw MissingAdapterMemberException.inaccessible(owner.getName(), name, "", null);
                }
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException failure) {
                throw MissingAdapterMemberException.missing(owner.getName(), name, "", failure);
            } catch (InaccessibleObjectException | SecurityException failure) {
                throw MissingAdapterMemberException.inaccessible(owner.getName(), name, "", failure);
            }
        }
    };

    @Override public String adapterId() { return "mega_showdown-1.3.3-item-menus"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        Class<?> exactClass = context.menu().getClass();
        for (Class<?> type = exactClass; type != null; type = type.getSuperclass()) {
            if (Variant.forClass(type) != null) {
                return type == exactClass ? AdapterMatch.SUPPORTED : AdapterMatch.AMBIGUOUS;
            }
        }
        return AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return observe(context, RESOLVE_SITE, proof -> target(context.menu(), proof));
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return observe(context, SITE_PREFIX + "resolveContainerAccessTarget",
                proof -> new MenuAccessTarget(target(context.menu(), proof), proof.carrierId()));
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        String site = SITE_PREFIX + "captureAccessGuard";
        return observe(context, site, opened -> () -> observe(context, site, current ->
                current.store() == opened.store() && current.carrier() == opened.carrier()
                        && current.carrierSlot() == opened.carrierSlot()).orElse(false));
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        return observe(context, DESCRIBE_SITE, proof -> describe(context.menu(), proof));
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        try {
            if (context == null || context.player() == null || context.menu() == null || slot == null) {
                return InventorySlotRole.UNKNOWN;
            }
            AbstractContainerMenu menu = context.menu();
            Variant variant = Variant.forClass(menu.getClass());
            if (variant == null) return InventorySlotRole.UNKNOWN;

            Inventory inventory = context.player().getInventory();
            if (slot.container == inventory && slot.getClass() == Slot.class) return InventorySlotRole.PLAYER;
            Slot first = menu.slots.isEmpty() ? null : menu.slots.get(0);
            if (first != null && slot.container != null && slot.container != inventory
                    && slot.container == first.container && slot.container.getClass() == SimpleContainer.class
                    && variant.slotClass.equals(slot.getClass().getName())) return InventorySlotRole.STORAGE;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(AdapterKey.MEGA_SHOWDOWN, SITE_PREFIX + "classifySlot", failure);
        }
        return InventorySlotRole.UNKNOWN;
    }

    private static <T> Optional<T> observe(MenuAdapterContext context, String site, Function<Proof, T> result) {
        try {
            // The tracker resolves the target before describing the backing.
            return Optional.ofNullable(current(context, DESCRIBE_SITE.equals(site) || RESOLVE_SITE.equals(site)))
                    .map(result);
        } catch (MissingAdapterMemberException failure) {
            AdapterFailSafe.report(AdapterKey.MEGA_SHOWDOWN, SITE_PREFIX + "carrierField", failure);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            AdapterFailSafe.report(AdapterKey.MEGA_SHOWDOWN, site, failure);
        }
        return Optional.empty();
    }

    private static Proof current(MenuAdapterContext context, boolean warnOnLayout) {
        if (context == null || context.player() == null || context.menu() == null) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != menu || AdapterFailSafe.switchedOff(AdapterKey.MEGA_SHOWDOWN)
                || CommandPresence.inCommand()) return null;
        Variant variant = Variant.forClass(menu.getClass());
        if (variant == null) return null;
        Inventory inventory = player.getInventory();
        if (menu.slots.size() != variant.totalSlots || inventory.getContainerSize() != PLAYER_INVENTORY_SIZE) return null;

        SimpleContainer store = storage(menu, inventory, variant);
        if (store == null || !playerSlotsMatch(menu, inventory, variant)) {
            if (warnOnLayout) RecordingGaps.bindingShapeFailed(AdapterKey.MEGA_SHOWDOWN, DESCRIBE_SITE);
            return null;
        }

        ItemStack carrier = readCarrier(menu, variant);
        if (carrier == null || carrier.isEmpty()) return null;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(carrier.getItem());
        if (id == null || !CARRIER_NAMESPACE.equals(id.getNamespace())) return null;
        int carrierSlot = carrierSlot(inventory, carrier);
        return carrierSlot < 0 ? null : new Proof(variant, player, store, carrier, carrierSlot, id.toString());
    }

    private static SimpleContainer storage(AbstractContainerMenu menu, Inventory inventory, Variant variant) {
        Slot first = menu.slots.get(0);
        Container container = first == null ? null : first.container;
        if (container == null || container == inventory || container.getClass() != SimpleContainer.class
                || container.getContainerSize() != variant.storeCells) return null;
        for (int i = 0; i < variant.storeCells; i++) {
            Slot slot = menu.slots.get(i);
            if (slot == null || !variant.slotClass.equals(slot.getClass().getName()) || slot.index != i
                    || slot.getContainerSlot() != i || slot.container != container) return null;
        }
        return (SimpleContainer) container;
    }

    private static boolean playerSlotsMatch(AbstractContainerMenu menu, Inventory inventory, Variant variant) {
        for (int i = variant.playerFirst; i < variant.totalSlots; i++) {
            Slot slot = menu.slots.get(i);
            int cell = i < variant.hotbarFirst ? i - variant.playerFirst + PLAYER_MAIN_FIRST : i - variant.hotbarFirst;
            if (slot == null || slot.getClass() != Slot.class || slot.index != i || slot.container != inventory
                    || slot.getContainerSlot() != cell) return false;
        }
        return true;
    }

    private static ItemStack readCarrier(AbstractContainerMenu menu, Variant variant) {
        Class<?> owner = menu.getClass();
        try {
            return (ItemStack) CARRIER_FIELDS.get(owner).get(menu);
        } catch (IllegalAccessException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), variant.carrierField, "", failure);
        }
    }

    private static int carrierSlot(Inventory inventory, ItemStack carrier) {
        int found = -1;
        for (int i = 0; i < PLAYER_INVENTORY_SIZE; i++) {
            if (inventory.getItem(i) == carrier) {
                if (found >= 0) return -1;
                found = i;
            }
        }
        return found;
    }

    private static ContainerTarget target(AbstractContainerMenu menu, Proof proof) {
        ServerPlayer player = proof.player();
        BlockPos pos = player.blockPosition();
        String key = KEY_PREFIX + proof.variant().keyKind + ':' + player.getUUID() + ':' + menu.containerId
                + ':' + proof.carrierSlot();
        return new ContainerTarget(player.level().dimension().location().toString(), pos.getX(), pos.getY(), pos.getZ(),
                proof.variant().label, AccessKind.PORTABLE_MENU, BackingContextKind.ITEM_BOUND, key);
    }

    private static MenuPhysicalBacking.Description describe(AbstractContainerMenu menu, Proof proof) {
        target(menu, proof); // Require the same target to be constructible before declaring any backing.
        SimpleContainer store = proof.store();
        int cells = proof.variant().storeCells;
        List<MenuPhysicalBacking.DeclaredSlot> slots = new ArrayList<>(proof.variant().totalSlots);
        for (int i = 0; i < proof.variant().totalSlots; i++) {
            Slot slot = menu.slots.get(i);
            if (i < cells) {
                int cell = i;
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(store, cell, () -> store.getItem(cell)))));
            } else {
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.PLAYER, Optional.empty()));
            }
        }
        return new MenuPhysicalBacking.Description(store,
                List.of(new MenuPhysicalBacking.Backing(store, cells, store::getItem)), slots, true,
                List.of(store, proof.carrier(), menu));
    }
}
