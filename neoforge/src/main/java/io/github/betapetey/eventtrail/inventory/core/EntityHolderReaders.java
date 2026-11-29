package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * GF-VANILLA-ENTITY: the registration point for per-mod entity-holder readers ({@link EntityHolderReader}).
 *
 * <p>How a reader is registered: one {@link Spec} row in {@link #SPECS}, naming the reader's own adapter key and the
 * reader's fully qualified class name as a String (so this class never links a mod's code). Nothing else registers a
 * reader: no hook class, no mixin, no menu key, no ServiceLoader file. The table is loaded once per process, at the
 * first entity read, and a row's reader only when the key's mod is installed; a reader that cannot be loaded (a
 * missing class, not a public final {@link EntityHolderReader}, no public no-argument constructor, a constructor that
 * throws) is reported once under its key through {@link AdapterFailSafe} and is left out until the process ends.</p>
 *
 * <p>Every read of a reader runs through {@link AdapterFailSafe#call} under its key (a missing member switches the key
 * off until restart, any other failure skips that one read). A reader that did not answer (off, failed, or a null
 * list or stack) has no answer in the {@link Reading}; the entity-store rule then writes no row for an action whose
 * reader answered before it but not after it, and leaves a reader that did not answer before it out of both sides.
 * Returned stacks are copied; empty stacks are dropped.</p>
 */
public final class EntityHolderReaders {
    /** The most stacks one entity read may hold, across every registered reader together. */
    public static final int MAX_STACKS = 256;

    /** One registration row: the key the reader fails under, and the reader's class name. */
    public record Spec(AdapterKey key, String readerClassName) {
        public Spec {
            Objects.requireNonNull(key, "key");
            if (readerClassName == null || readerClassName.isBlank()) {
                throw new IllegalArgumentException("Entity holder reader " + key + " needs its class name");
            }
        }
    }

    /**
     * The registration table, one row per reader:
     * {@code new Spec(AdapterKey.<KEY>, "io.github.betapetey.eventtrail.inventory.adapters.<folder>.<Reader>")}.
     * No reader is registered yet.
     */
    static final List<Spec> SPECS = List.of();

    /** One loaded reader, with the fail-safe site its reads report under. */
    record Registered(AdapterKey key, String site, EntityHolderReader reader) {
        Registered {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(site, "site");
            Objects.requireNonNull(reader, "reader");
        }
    }

    /** What every loaded reader answered for one entity, in table order; a null entry is a reader with no answer. */
    public record Reading(List<List<ItemStack>> answers) {
        public Reading {
            answers = Collections.unmodifiableList(new ArrayList<>(answers));
        }

        /** No reader is loaded. */
        public static final Reading NONE = new Reading(List.of());

        /** Whether {@code after} answers for every reader this reading answered for (same table, same order). */
        public boolean answeredAgainIn(Reading after) {
            if (after == null || after.answers.size() != answers.size()) return false;
            for (int index = 0; index < answers.size(); index++) {
                if (answers.get(index) != null && after.answers.get(index) == null) return false;
            }
            return true;
        }

        /** The stacks of {@code reading} from the readers this reading answered for (both sides use one reader set). */
        public List<ItemStack> stacksAnsweredHere(Reading reading) {
            List<ItemStack> stacks = new ArrayList<>();
            if (reading == null || reading.answers.size() != answers.size()) return stacks;
            for (int index = 0; index < answers.size(); index++) {
                if (answers.get(index) == null) continue;
                List<ItemStack> answer = reading.answers.get(index);
                if (answer != null) stacks.addAll(answer);
            }
            return stacks;
        }

        /** The number of stacks in every answer together. */
        public int stackCount() {
            int count = 0;
            for (List<ItemStack> answer : answers) {
                if (answer != null) count += answer.size();
            }
            return count;
        }
    }

    /** The fail-safe's answer for a reader that was skipped or failed; compared by identity, never returned. */
    private static final List<ItemStack> SKIPPED = Collections.unmodifiableList(new ArrayList<>(0));

    private static final Object LOCK = new Object();
    private static volatile List<Registered> loaded;

    private EntityHolderReaders() {
    }

    /** Whether any reader is loaded (loading the table once). */
    public static boolean any() {
        return !registered().isEmpty();
    }

    /** What every loaded reader answers for {@code entity} now. Never throws. */
    public static Reading read(Entity entity) {
        List<Registered> readers = registered();
        if (readers.isEmpty() || entity == null) return Reading.NONE;
        List<List<ItemStack>> answers = new ArrayList<>(readers.size());
        for (Registered registered : readers) answers.add(answer(registered, entity));
        return new Reading(answers);
    }

    /** One reader's answer: copies of its non-empty stacks, or null when it did not answer. */
    static List<ItemStack> answer(Registered registered, Entity entity) {
        List<ItemStack> returned = AdapterFailSafe.call(registered.key(), registered.site(),
                () -> registered.reader().heldStacks(entity), SKIPPED);
        if (returned == SKIPPED) return null; // off, or failed (reported by the fail-safe)
        if (returned == null) {
            AdapterFailSafe.invalid(registered.key(), registered.site(), "null-list");
            return null;
        }
        List<ItemStack> copies = new ArrayList<>(returned.size());
        for (ItemStack stack : returned) {
            if (stack == null) {
                AdapterFailSafe.invalid(registered.key(), registered.site(), "null-stack");
                return null;
            }
            if (!stack.isEmpty()) copies.add(stack.copy());
        }
        return Collections.unmodifiableList(copies);
    }

    /** The fail-safe site of a reader's reads. */
    static String site(String readerClassName) {
        String simple = readerClassName.substring(readerClassName.lastIndexOf('.') + 1);
        return "adapter:" + simple + ".heldStacks";
    }

    private static List<Registered> registered() {
        List<Registered> current = loaded;
        if (current != null) return current;
        synchronized (LOCK) {
            if (loaded == null) loaded = load(SPECS);
            return loaded;
        }
    }

    /** Loads the rows whose mod is installed; a row that cannot be loaded is reported once and left out. */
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
                AdapterFailSafe.report(spec.key(), "adapter:EntityHolderReaders.load", failure);
            }
        }
        return List.copyOf(readers);
    }

    static EntityHolderReader instantiate(String className) throws ReflectiveOperationException {
        Class<?> type = Class.forName(className, true, EntityHolderReaders.class.getClassLoader());
        if (!EntityHolderReader.class.isAssignableFrom(type)) {
            throw new ClassCastException(className + " is not an EntityHolderReader");
        }
        if (!Modifier.isPublic(type.getModifiers()) || !Modifier.isFinal(type.getModifiers())) {
            throw new IllegalStateException(className + " must be a public final class");
        }
        Constructor<?> constructor = type.getConstructor();
        return (EntityHolderReader) constructor.newInstance();
    }

    /** Test seam: these readers instead of the table (null: load the table again at the next read). */
    static void useForTests(List<Registered> readers) {
        synchronized (LOCK) {
            loaded = readers == null ? null : List.copyOf(readers);
        }
    }
}
