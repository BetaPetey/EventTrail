package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.EntityCapability;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What the items a player carries or wears held at one moment, so a take from inside one of them (a quiver) can be
 * measured. Reads no mod class: a holder is any stack one of whose components changed and saves a list of stacks
 * under {@code items}, as Supplementaries' quiver does. Curios' slots come through its {@code curios:item_handler}
 * lookup, which answers nothing when Curios is absent.
 */
final class CarriedContents {
    private static final EntityCapability<IItemHandler, Void> CURIOS = EntityCapability.createVoid(
            ResourceLocation.fromNamespaceAndPath("curios", "item_handler"), IItemHandler.class);

    /** One stack and its components then; the patch is a snapshot the game never changes afterwards. */
    private record Held(ItemStack stack, DataComponentPatch before) {
    }

    private final List<Held> held = new ArrayList<>();

    private CarriedContents() {
    }

    static CarriedContents of(ServerPlayer player) {
        CarriedContents contents = new CarriedContents();
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) contents.hold(inventory.getItem(slot));
        IItemHandler worn = player.getCapability(CURIOS);
        for (int slot = 0; worn != null && slot < worn.getSlots(); slot++) contents.hold(worn.getStackInSlot(slot));
        return contents;
    }

    private void hold(ItemStack stack) {
        // A stack with no components of its own holds nothing.
        if (!stack.isEmpty() && !stack.getComponentsPatch().isEmpty()) {
            held.add(new Held(stack, stack.getComponentsPatch()));
        }
    }

    /**
     * How many of {@code kind} the holders have lost since; empty when no holder's readable contents changed. A
     * changed holder that lost none of {@code kind} answers zero, not empty, and that zero is then the row's count.
     */
    OptionalLong lost(ItemStack kind, HolderLookup.Provider registries) {
        long lost = 0L;
        boolean changed = false;
        for (Held holder : held) {
            DataComponentPatch now = holder.stack.getComponentsPatch();
            for (var entry : holder.before.entrySet()) {
                Optional<?> after = now.get(entry.getKey());
                if (after == null || after.equals(entry.getValue())) continue;
                OptionalLong had = count(entry.getKey(), entry.getValue(), kind, registries);
                OptionalLong has = count(entry.getKey(), after, kind, registries);
                if (had.isEmpty() || has.isEmpty()) continue;
                changed = true;
                lost += had.getAsLong() - has.getAsLong();
            }
        }
        return changed ? OptionalLong.of(lost) : OptionalLong.empty();
    }

    @SuppressWarnings("unchecked")
    private static <T> OptionalLong count(DataComponentType<T> type, Optional<?> value, ItemStack kind,
            HolderLookup.Provider registries) {
        if (type.codec() == null || value.isEmpty()) return OptionalLong.empty();
        var ops = registries.createSerializationContext(NbtOps.INSTANCE);
        Optional<Tag> saved = type.codec().encodeStart(ops, (T) value.get()).result();
        Optional<List<ItemStack>> stacks = saved.flatMap(tag -> ItemStack.OPTIONAL_CODEC.listOf().fieldOf("items")
                .decoder().parse(ops, tag).result());
        if (stacks.isEmpty()) return OptionalLong.empty();
        long total = 0L;
        for (ItemStack stack : stacks.get()) {
            if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, kind)) total += stack.getCount();
        }
        return OptionalLong.of(total);
    }
}
