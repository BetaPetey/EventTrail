package io.github.betapetey.eventtrail.inventory.adapters.waystones;

import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

public final class WaystoneModifierMenuAdapter implements MenuTransactionAdapter {
    public static final String ID = "waystones-21.1.46-modifiers";
    private static final String MOD = "net.blay09.mods.waystones.";
    private static final String WAYSTONE_OWNER = MOD + "block.entity.WaystoneBlockEntity";
    private static final String PLATE_OWNER = MOD + "block.entity.WarpPlateBlockEntity";
    private static final String BASE = WAYSTONE_OWNER + "Base";
    private static final String WAYSTONE_BLOCK = MOD + "block.WaystoneBlock";
    private static final String PLATE_BLOCK = MOD + "block.WarpPlateBlock";
    private static final String MENU = MOD + "menu.WaystoneModifierMenu";
    private static final String MODIFIER_SLOT = MOD + "menu.WaystoneModifierSlot";
    private static final String PROVIDER = BASE + "$3";
    private static final String CONTAINER = "net.blay09.mods.balm.api.container.DefaultContainer";
    private static final String WAYSTONE = MOD + "api.Waystone";
    private static final String PERSONALIZED = MOD + "core.PersonalizedWaystoneImpl";
    private static final int DEVICE_SLOTS = 5;
    private static final int PLAYER_SLOTS = 36;

    private static final ThreadLocal<Opening> OPENING = new ThreadLocal<>();
    // The physical session retains its binding. This lookup owns neither the menu nor that binding.
    private static final Map<AbstractContainerMenu, WeakReference<Binding>> BINDINGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Runs only around the pinned Manage Modifiers packet's native Balm opening lambda. */
    public static void observeOpen(ServerPlayer player, MenuProvider provider, Runnable original)
            throws ReflectiveOperationException {
        Opening prior = OPENING.get();
        if (prior != null) {
            prior.used = true;
            if (prior.binding != null) prior.binding.valid = false;
        }
        try {
            Opening opening = prior == null ? Opening.capture(player, provider) : null;
            if (opening == null) OPENING.remove();
            else OPENING.set(opening);
            original.run();
        } finally {
            if (prior == null) OPENING.remove();
            else OPENING.set(prior);
        }
    }

    @Override public String adapterId() { return ID; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public boolean usesCapturedAccessAuthority() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (context == null || context.menu() == null) return AdapterMatch.NO_MATCH;
        AbstractContainerMenu menu = context.menu();
        if (!MENU.equals(menu.getClass().getName())) {
            for (Class<?> type = menu.getClass().getSuperclass(); type != null; type = type.getSuperclass()) {
                if (MENU.equals(type.getName())) return AdapterMatch.AMBIGUOUS;
            }
            return AdapterMatch.NO_MATCH;
        }
        Opening opening = OPENING.get();
        if (opening == null || opening.player != context.player()
                || opening.previous == menu || opening.player.containerMenu != menu) return AdapterMatch.AMBIGUOUS;
        if (opening.used) {
            return opening.binding != null && opening.binding.menu == menu && opening.binding.current()
                    ? AdapterMatch.SUPPORTED : AdapterMatch.AMBIGUOUS;
        }
        opening.used = true;
        if (BINDINGS.containsKey(menu) || slots(context, opening.store) == null) return AdapterMatch.AMBIGUOUS;
        var binding = new Binding(opening, menu);
        if (!binding.current()) return AdapterMatch.AMBIGUOUS;
        opening.binding = binding;
        BINDINGS.put(menu, new WeakReference<>(binding));
        return AdapterMatch.SUPPORTED;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return current(context).map(Binding::target);
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return current(context).map(binding -> new MenuAccessTarget(binding.target(),
                BuiltInRegistries.BLOCK.getKey(binding.opening.block).toString()));
    }

    @Override
    public Optional<BooleanSupplier> captureAccessGuard(MenuAdapterContext context) {
        return current(context).map(binding -> () -> !CommandPresence.inCommand() && binding.current());
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        return current(context).flatMap(binding -> {
            Container store = binding.opening.store;
            var slots = slots(context, store);
            return slots == null ? Optional.empty() : Optional.of(new MenuPhysicalBacking.Description(binding,
                    List.of(new MenuPhysicalBacking.Backing(store, DEVICE_SLOTS, store::getItem)),
                    slots, true, List.of(binding.opening.owner)));
        });
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int index, Slot slot) {
        var binding = current(context).orElse(null);
        if (binding == null || index < 0 || index >= binding.originalSlots.size()
                || slot != binding.originalSlots.get(index)) return InventorySlotRole.UNKNOWN;
        return index < DEVICE_SLOTS ? InventorySlotRole.STORAGE : InventorySlotRole.PLAYER;
    }

    /** Refreshes the exact existing binding for the forced-close path after it proves the held take. */
    public static Optional<ContainerTarget> retainedTakeTargetOnDeath(MenuAdapterContext context) {
        return binding(context)
                .filter(binding -> !binding.opening.player.isAlive() && binding.currentAuthority())
                .map(Binding::target);
    }

    private static Optional<Binding> current(MenuAdapterContext context) {
        return binding(context).filter(Binding::current);
    }

    private static Optional<Binding> binding(MenuAdapterContext context) {
        if (context == null || context.menu() == null || context.player() == null) return Optional.empty();
        var reference = BINDINGS.get(context.menu());
        Binding binding = reference == null ? null : reference.get();
        return binding != null && binding.opening.player == context.player()
                ? Optional.of(binding) : Optional.empty();
    }

    private static List<MenuPhysicalBacking.DeclaredSlot> slots(MenuAdapterContext context, Container store) {
        AbstractContainerMenu menu = context.menu();
        if (menu.slots.size() != DEVICE_SLOTS + PLAYER_SLOTS
                || store.getContainerSize() != DEVICE_SLOTS) return null;
        var inventory = context.player().getInventory();
        var slots = new ArrayList<MenuPhysicalBacking.DeclaredSlot>(menu.slots.size());
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            boolean device = i < DEVICE_SLOTS;
            int cell = device ? i : (i - DEVICE_SLOTS + 9) % PLAYER_SLOTS;
            if (slot == null || slot.index != i || slot.getContainerSlot() != cell) return null;
            if (device) {
                if (!MODIFIER_SLOT.equals(slot.getClass().getName()) || slot.container != store) return null;
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.STORAGE,
                        Optional.of(new MenuSlotAccess(store, cell, () -> store.getItem(cell)))));
            } else {
                if (slot.getClass() != Slot.class || slot.container != inventory) return null;
                slots.add(new MenuPhysicalBacking.DeclaredSlot(i, slot, InventorySlotRole.PLAYER, Optional.empty()));
            }
        }
        return slots;
    }

    private static boolean exactPlacedPair(BlockEntity owner, Block block) {
        String ownerType = owner.getClass().getName();
        String blockType = block.getClass().getName();
        return (WAYSTONE_OWNER.equals(ownerType) && WAYSTONE_BLOCK.equals(blockType))
                || (PLATE_OWNER.equals(ownerType) && PLATE_BLOCK.equals(blockType));
    }

    private static boolean currentServerActor(ServerPlayer player, ServerLevel level) {
        return player != null && level != null && player.serverLevel() == level
                && !EventTrailEventHandler.isFakePlayer(player)
                && !player.isSpectator() && !player.isRemoved() && player.getServer() != null
                && player.getServer().isSameThread() && level.getEntity(player.getUUID()) == player;
    }

    private static Field field(Class<?> type, String name, String expected) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        if (!expected.equals(field.getType().getName()) || !field.trySetAccessible()) {
            throw new NoSuchFieldException(type.getName() + "." + name);
        }
        return field;
    }

    private static final class Opening {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockEntity owner;
        final BlockPos pos;
        final Block block;
        final AbstractContainerMenu previous;
        final Container store;
        final Object decoratedWaystone;
        final Object waystone;
        final Field container;
        final Method getWaystone;
        final Method getPos;
        final Method getDimension;
        final Method isValid;
        final Method mayEdit;
        final long generation = UniversalContainerTracker.runtimeGeneration();
        boolean used;
        // Retain the proof from match until the tracker has constructed the physical session.
        Binding binding;

        private Opening(ServerPlayer player, BlockEntity owner, Container store, Object decoratedWaystone,
                        Field container, Class<?> base) throws ReflectiveOperationException {
            this.player = player;
            this.level = player.serverLevel();
            this.owner = owner;
            this.pos = owner.getBlockPos().immutable();
            this.block = owner.getBlockState().getBlock();
            this.previous = player.containerMenu;
            this.store = store;
            this.decoratedWaystone = decoratedWaystone;
            this.container = container;
            this.getWaystone = base.getMethod("getWaystone");
            Class<?> nativeWaystone = getWaystone.getReturnType();
            if (!WAYSTONE.equals(nativeWaystone.getName())) throw new NoSuchMethodException("Waystone identity");
            this.waystone = getWaystone.invoke(owner);
            this.getPos = nativeWaystone.getMethod("getPos");
            this.getDimension = nativeWaystone.getMethod("getDimension");
            this.isValid = nativeWaystone.getMethod("isValid");
            this.mayEdit = Class.forName(MOD + "core.WaystonePermissionManager", false, base.getClassLoader())
                    .getMethod("mayEditWaystone", ServerPlayer.class, nativeWaystone);
        }

        static Opening capture(ServerPlayer player, MenuProvider provider) throws ReflectiveOperationException {
            if (player == null || provider == null || !PROVIDER.equals(provider.getClass().getName())
                    || !player.isAlive() || !currentServerActor(player, player.serverLevel())) return null;
            Class<?> type = provider.getClass();
            if (!(field(type, "this$0", BASE).get(provider) instanceof BlockEntity owner)
                    || !exactPlacedPair(owner, owner.getBlockState().getBlock())) return null;
            Class<?> base = owner.getClass().getSuperclass();
            if (!BASE.equals(base.getName())) return null;
            Field container = field(base, "container", CONTAINER);
            if (!(container.get(owner) instanceof Container store)
                    || !store.getClass().getName().equals(BASE + "$1")
                    || field(store.getClass(), "this$0", BASE).get(store) != owner) return null;
            Object decorated = field(type, "val$waystone", PERSONALIZED).get(provider);
            if (decorated == null) return null;
            var opening = new Opening(player, owner, store, decorated, container, base);
            Object backingWaystone = decorated.getClass().getMethod("getBackingWaystone").invoke(decorated);
            return (decorated == opening.waystone || backingWaystone == opening.waystone) && opening.current()
                    ? opening : null;
        }

        boolean current() throws ReflectiveOperationException {
            if (generation != UniversalContainerTracker.runtimeGeneration() || !currentServerActor(player, level)
                    || !level.hasChunkAt(pos) || owner.getLevel() != level || owner.isRemoved()
                    || level.getBlockEntity(pos) != owner || level.getBlockState(pos).getBlock() != block
                    || owner.getBlockState().getBlock() != block
                    || !BuiltInRegistries.BLOCK.getKey(block).getNamespace().equals("waystones")
                    || player.distanceToSqr(pos.getCenter()) > 64 || container.get(owner) != store
                    || store.getContainerSize() != DEVICE_SLOTS || !store.stillValid(player)
                    || waystone == null || getWaystone.invoke(owner) != waystone
                    || !Boolean.TRUE.equals(isValid.invoke(waystone)) || !pos.equals(getPos.invoke(waystone))
                    || !level.dimension().equals(getDimension.invoke(waystone))) return false;
            return mayEdit.invoke(null, player, waystone) instanceof Optional<?> denial && denial.isEmpty();
        }
    }

    private static final class Binding {
        final Opening opening;
        final AbstractContainerMenu menu;
        final List<Slot> originalSlots;
        final Field container;
        final Field waystone;
        boolean valid = true;

        Binding(Opening opening, AbstractContainerMenu menu) {
            this.opening = opening;
            this.menu = menu;
            this.originalSlots = List.copyOf(menu.slots);
            try {
                this.container = field(menu.getClass(), "container", Container.class.getName());
                this.waystone = field(menu.getClass(), "waystone", WAYSTONE);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Unreadable Waystone modifier menu layout", failure);
            }
        }

        boolean current() {
            return opening.player.isAlive() && currentAuthority();
        }

        boolean currentAuthority() {
            if (!valid) return false;
            try {
                valid = opening.player.containerMenu == menu && opening.current()
                        && container.get(menu) == opening.store && waystone.get(menu) == opening.decoratedWaystone
                        && originalSlots.equals(menu.slots);
                return valid;
            } catch (ReflectiveOperationException failure) {
                valid = false;
                throw new IllegalStateException("Unreadable Waystone modifier menu authority", failure);
            }
        }

        ContainerTarget target() {
            BlockPos pos = opening.pos;
            String dimension = opening.level.dimension().location().toString();
            String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
            return ContainerTarget.block(dimension, pos, opening.block.getName().getString(),
                    BackingContextKind.WORLD_BLOCK, key);
        }
    }
}
