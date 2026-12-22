package io.github.betapetey.eventtrail.inventory.action;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * GF-NESTED: the contents of an item-held store, read from one vanilla component only (BUNDLE_CONTENTS or CONTAINER).
 *
 * <p>Used only to check the amount of a nested transfer the item-click override proof already accepted; contents are
 * never counted into custody. Depth one: an entry that is itself a container counts as one identity (its own contents
 * are part of that identity, never read). A stack with both components, or with more than {@link #MAX_ENTRIES}
 * entries, is unreadable, so the nested transfer is refused. No item-handler capability is ever read.</p>
 */
public final class ItemShellContents {
    /** CONTAINER holds at most 256 stacks; a bundle holds fewer. Anything larger is refused. */
    public static final int MAX_ENTRIES = 256;

    private static final ResourceLocation SEED_POUCH = ResourceLocation.fromNamespaceAndPath("quark", "seed_pouch");
    private static final ResourceLocation STORED_ITEM = ResourceLocation.fromNamespaceAndPath("quark", "stored_item");
    private static final ResourceLocation ITEM_COUNT = ResourceLocation.fromNamespaceAndPath("quark", "item_count");
    private static final String ITEM_WRAPPER = "org.violetmoon.quark.base.components.ItemWrapperComponent";
    private static final String SHULKER_ENTITY = "minecraft:shulker_box";

    private ItemShellContents() {
    }

    public enum Source {
        /** Neither component: the amount comes from the click alone (Owner decision Q17/Q45). */
        NONE,
        BUNDLE_CONTENTS,
        CONTAINER,
        /** Both components, too many entries, or an entry with no identity: the nested transfer is refused. */
        UNREADABLE
    }

    /** Component-exact contents totals, read from {@link #source()} only. */
    public record Reading(Source source, Map<InventoryItemIdentity, Long> totals) {
        public Reading {
            source = Objects.requireNonNull(source, "source");
            totals = Map.copyOf(Objects.requireNonNull(totals, "totals"));
        }

        static Reading of(Source source) {
            return new Reading(source, Map.of());
        }
    }

    public enum StashShell {
        SHULKER_BOX,
        SEED_POUCH
    }

    public static StashShell stashShell(ItemStack stack) {
        if (stack.getCount() != 1) return null;
        if (Block.byItem(stack.getItem()) instanceof ShulkerBoxBlock) return StashShell.SHULKER_BOX;
        if (SEED_POUCH.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()))) return StashShell.SEED_POUCH;
        return null;
    }

    /**
     * Quark's checked shulker route saves a block entity tag as well as writing the capability's CONTAINER.
     * The tag marks the native-shaped result; the committed inventory is the capability component.
     */
    public static boolean hasShulkerReceipt(ItemStack stack) {
        CustomData data = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        return data != null && SHULKER_ENTITY.equals(data.copyTag().getString("id"));
    }

    /** The shell may be a new stack object. Only the native receipt fields may have changed. */
    public static boolean sameStashShell(StashShell shell, ItemStack before, ItemStack after) {
        if (stashShell(after) != shell) return false;
        ItemStack first = before.copy();
        ItemStack last = after.copy();
        if (shell == StashShell.SHULKER_BOX) {
            if (!hasShulkerReceipt(last) || !sameShulkerTag(first, last)) return false;
            first.remove(DataComponents.CONTAINER);
            last.remove(DataComponents.CONTAINER);
            first.remove(DataComponents.BLOCK_ENTITY_DATA);
            last.remove(DataComponents.BLOCK_ENTITY_DATA);
        } else {
            var stored = component(STORED_ITEM);
            var count = component(ITEM_COUNT);
            if (stored == null || count == null) return false;
            first.remove(stored);
            last.remove(stored);
            first.remove(count);
            last.remove(count);
        }
        return ItemStack.matches(first, last);
    }

    private static boolean sameShulkerTag(ItemStack first, ItemStack last) {
        CompoundTag before = blockEntityTag(first);
        CompoundTag after = blockEntityTag(last);
        if (before.contains("LootTable") || after.contains("LootTable")) return false;
        if (before.contains("id") && !SHULKER_ENTITY.equals(before.getString("id"))) return false;
        before.remove("id");
        after.remove("id");
        before.remove("Items");
        after.remove("Items");
        return before.equals(after);
    }

    private static CompoundTag blockEntityTag(ItemStack stack) {
        CustomData data = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        return data == null ? new CompoundTag() : data.copyTag();
    }

    /** Returns null when the exact source or receiver inventory cannot be decoded. */
    public static Map<InventoryItemIdentity, Long> stashContents(StashShell shell, ItemStack stack) {
        if (shell == StashShell.SHULKER_BOX) {
            Reading contents = read(stack);
            return contents.source() == Source.CONTAINER || contents.source() == Source.NONE ? contents.totals() : null;
        }
        var stored = component(STORED_ITEM);
        var count = component(ITEM_COUNT);
        if (stored == null || count == null) return null;
        Object wrapped = stack.get(stored);
        Object amount = stack.get(count);
        if (wrapped == null && amount == null) return Map.of();
        if (!(amount instanceof Integer quantity) || quantity <= 0 || wrapped == null
                || !ITEM_WRAPPER.equals(wrapped.getClass().getName())) return null;
        try {
            Object unwrapped = wrapped.getClass().getMethod("stack").invoke(wrapped);
            if (!(unwrapped instanceof ItemStack item) || item.getCount() != 1 || item.isEmpty()) return null;
            return Map.of(InventoryItemIdentity.of(item), quantity.longValue());
        } catch (ReflectiveOperationException | IllegalArgumentException | LinkageError unreadable) {
            return null;
        }
    }

    private static DataComponentType<?> component(ResourceLocation id) {
        return BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(id).orElse(null);
    }

    public static Reading read(ItemStack shell) {
        Objects.requireNonNull(shell, "shell");
        BundleContents bundle = shell.get(DataComponents.BUNDLE_CONTENTS);
        ItemContainerContents container = shell.get(DataComponents.CONTAINER);
        if (bundle != null && container != null) return Reading.of(Source.UNREADABLE);
        if (bundle == null && container == null) return Reading.of(Source.NONE);
        Source source = bundle != null ? Source.BUNDLE_CONTENTS : Source.CONTAINER;
        Iterable<ItemStack> entries = bundle != null ? bundle.items() : container.nonEmptyItems();
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        int count = 0;
        try {
            for (ItemStack entry : entries) {
                if (entry == null || entry.isEmpty()) continue;
                if (++count > MAX_ENTRIES) return Reading.of(Source.UNREADABLE);
                totals.merge(InventoryItemIdentity.of(entry), (long) entry.getCount(), Math::addExact);
            }
        } catch (IllegalArgumentException | ArithmeticException unreadable) {
            return Reading.of(Source.UNREADABLE);
        }
        return new Reading(source, totals);
    }
}
