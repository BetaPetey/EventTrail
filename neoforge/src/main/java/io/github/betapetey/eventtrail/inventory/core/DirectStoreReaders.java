package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** The registration point for per-mod direct-store readers. Each snapshot is read on the server thread. */
public final class DirectStoreReaders {
    public static final int MAX_STACKS = 256;
    public static final int MAX_STORE_OFFSET = 1;

    public record Spec(AdapterKey key, String readerClassName) {
        public Spec {
            Objects.requireNonNull(key, "key");
            if (readerClassName == null || readerClassName.isBlank()) {
                throw new IllegalArgumentException("Direct-store reader " + key + " needs its class name");
            }
        }
    }

    static final List<Spec> SPECS = List.of(new Spec(AdapterKey.SUPPLEMENTARIES,
            "io.github.betapetey.eventtrail.inventory.adapters.supplementaries.SupplementariesNoticeBoardReader"),
            new Spec(AdapterKey.CREATE_ADDITION,
                    "io.github.betapetey.eventtrail.inventory.adapters.createaddition.CreateAdditionRollingMillReader"),
            new Spec(AdapterKey.CREATE,
                    "io.github.betapetey.eventtrail.inventory.adapters.create.CreateDirectStoreReader"));

    record Registered(AdapterKey key, String site, DirectStoreReader reader) {
        Registered {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(site, "site");
            Objects.requireNonNull(reader, "reader");
        }
    }

    public enum Rule { CONSUMED_VESSEL, ITEM_AND_COUNT, DESTROYED_TAKE, VANISH_OWNER }

    /** The two live owning handlers and all ten physical cells, including empty cells. */
    public record RollingMill(ItemStackHandler input, ItemStackHandler output, List<ItemStack> cells) {
        public RollingMill {
            cells = cells.stream().map(ItemStack::copy).toList();
        }
    }

    /** Identity of the native stores read at entry and again before recording. */
    public record NativeBacking(Object primary, Object secondary, Object tertiary, int segment) {
        public NativeBacking {
            Objects.requireNonNull(primary);
            Objects.requireNonNull(secondary);
        }

        public boolean same(NativeBacking other) {
            return other != null && primary == other.primary && secondary == other.secondary
                    && tertiary == other.tertiary && segment == other.segment;
        }
    }

    public record Store(BlockPos position, BlockEntity holder, List<ItemStack> stacks, Set<Rule> rules,
                        Set<Item> vessels, Item handedOnVanish, RollingMill rollingMill,
                        NativeBacking nativeBacking) {
        public Store(BlockPos position, BlockEntity holder, List<ItemStack> stacks, Set<Rule> rules,
                     Set<Item> vessels, Item handedOnVanish) {
            this(position, holder, stacks, rules, vessels, handedOnVanish, null, null);
        }

        public Store(BlockPos position, BlockEntity holder, List<ItemStack> stacks, Set<Rule> rules,
                     Set<Item> vessels, Item handedOnVanish, RollingMill rollingMill) {
            this(position, holder, stacks, rules, vessels, handedOnVanish, rollingMill, null);
        }

        public Store(BlockPos position, BlockEntity holder, List<ItemStack> stacks, Set<Rule> rules,
                     Set<Item> vessels, Item handedOnVanish, NativeBacking nativeBacking) {
            this(position, holder, stacks, rules, vessels, handedOnVanish, null, nativeBacking);
        }

        public Store {
            if (position == null) throw new InvalidStore("null-position");
            if (stacks == null) throw new InvalidStore("null-stacks");
            if (stacks.size() > MAX_STACKS) throw new InvalidStore("too-many-stacks");
            List<ItemStack> copies = new ArrayList<>(stacks.size());
            for (ItemStack stack : stacks) {
                if (stack == null) throw new InvalidStore("null-stack");
                if (!stack.isEmpty()) copies.add(stack.copy());
            }
            try {
                rules = Set.copyOf(rules);
                vessels = Set.copyOf(vessels);
            } catch (NullPointerException ignored) {
                throw new InvalidStore("null-rule-or-vessel");
            }
            if (rules.contains(Rule.CONSUMED_VESSEL) != !vessels.isEmpty()) {
                throw new InvalidStore("vessel-rule-mismatch");
            }
            if (handedOnVanish != null && !rules.contains(Rule.VANISH_OWNER)) {
                throw new InvalidStore("handed-item-without-vanish-rule");
            }
            position = position.immutable();
            stacks = List.copyOf(copies);
        }
    }

    private static final class InvalidStore extends IllegalArgumentException {
        InvalidStore(String reason) {
            super(reason);
        }
    }

    public record Answer(AdapterKey key, String site, Store store) { }

    public enum Found { NONE, ONE, CONFLICT }

    public record Lookup(Found found, Answer answer) { }

    public enum Placement { OK, FAR_STORE, NO_HOLDER }

    private static final Object LOCK = new Object();
    private static volatile List<Registered> loaded;

    private DirectStoreReaders() {
    }

    public static boolean any() {
        return !registered().isEmpty();
    }

    public static Lookup find(Level level, BlockPos clicked, BlockState state, BlockEntity blockEntity) {
        Answer answer = null;
        boolean conflict = false;
        for (Registered registered : registered()) {
            Store store = read(registered, level, clicked, state, blockEntity);
            if (store == null) continue;
            if (answer == null) {
                answer = new Answer(registered.key(), registered.site(), store);
            } else {
                conflict = true;
            }
        }
        if (conflict) return new Lookup(Found.CONFLICT, null);
        return answer == null ? new Lookup(Found.NONE, null) : new Lookup(Found.ONE, answer);
    }

    public static Store again(Answer first, Level level) {
        if (first == null || level == null) return null;
        BlockPos position = first.store().position();
        if (!level.hasChunkAt(position)) return null;
        Registered match = null;
        for (Registered registered : registered()) {
            if (registered.key() == first.key() && registered.site().equals(first.site())) {
                if (match != null) return null;
                match = registered;
            }
        }
        return match == null ? null : read(match, level, position,
                level.getBlockState(position), level.getBlockEntity(position));
    }

    public static Placement placement(BlockPos clicked, Store store) {
        BlockPos position = store.position();
        if (Math.abs((long) position.getX() - clicked.getX()) > MAX_STORE_OFFSET
                || Math.abs((long) position.getY() - clicked.getY()) > MAX_STORE_OFFSET
                || Math.abs((long) position.getZ() - clicked.getZ()) > MAX_STORE_OFFSET) {
            return Placement.FAR_STORE;
        }
        return store.holder() == null ? Placement.NO_HOLDER : Placement.OK;
    }

    private static Store read(Registered registered, Level level, BlockPos position, BlockState state,
                              BlockEntity blockEntity) {
        return AdapterFailSafe.call(registered.key(), registered.site(), () -> {
            try {
                return registered.reader().read(level, position, state, blockEntity);
            } catch (InvalidStore invalid) {
                AdapterFailSafe.invalid(registered.key(), registered.site(), invalid.getMessage());
                return null;
            }
        }, null);
    }

    static String site(String readerClassName) {
        String simple = readerClassName.substring(readerClassName.lastIndexOf('.') + 1);
        return "adapter:" + simple + ".read";
    }

    private static List<Registered> registered() {
        List<Registered> current = loaded;
        if (current != null) return current;
        synchronized (LOCK) {
            if (loaded == null) loaded = load(SPECS);
            return loaded;
        }
    }

    static List<Registered> load(List<Spec> specs) {
        List<Registered> readers = new ArrayList<>();
        ModList mods;
        try {
            mods = ModList.get();
        } catch (RuntimeException | LinkageError unavailable) {
            return List.of();
        }
        if (mods == null) return List.of();
        for (Spec spec : specs) {
            try {
                if (!mods.isLoaded(spec.key().modId())) continue;
                readers.add(new Registered(spec.key(), site(spec.readerClassName()),
                        instantiate(spec.readerClassName())));
            } catch (Throwable failure) {
                AdapterFailSafe.report(spec.key(), "adapter:DirectStoreReaders.load", failure);
            }
        }
        return List.copyOf(readers);
    }

    static DirectStoreReader instantiate(String className) throws ReflectiveOperationException {
        Class<?> type = Class.forName(className, true, DirectStoreReaders.class.getClassLoader());
        if (!DirectStoreReader.class.isAssignableFrom(type)) {
            throw new ClassCastException(className + " is not a DirectStoreReader");
        }
        if (!Modifier.isPublic(type.getModifiers()) || !Modifier.isFinal(type.getModifiers())) {
            throw new IllegalStateException(className + " must be a public final class");
        }
        Constructor<?> constructor = type.getConstructor();
        return (DirectStoreReader) constructor.newInstance();
    }

    /** Installs one production spec without requiring a ModList in the test JVM. */
    static void useSpecForTests(Spec spec) throws ReflectiveOperationException {
        useForTests(spec == null ? null : List.of(new Registered(
                spec.key(), site(spec.readerClassName()), instantiate(spec.readerClassName()))));
    }

    static void useForTests(List<Registered> readers) {
        synchronized (LOCK) {
            loaded = readers == null ? null : List.copyOf(readers);
        }
    }
}
