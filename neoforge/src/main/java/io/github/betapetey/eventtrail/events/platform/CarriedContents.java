package io.github.betapetey.eventtrail.events.platform;

import com.mojang.serialization.Codec;
import com.mojang.serialization.Decoder;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.neoforge.capabilities.EntityCapability;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * What the items a player carries or wears held at one moment, so a take from inside one of them (a quiver) can be
 * measured. Reads no mod class: a holder is any stack with a component that saves a list of stacks in one of the
 * {@link #SHAPES}. Curios' slots come through its {@code curios:item_handler} lookup, which answers nothing when
 * Curios is absent.
 *
 * <p>The contents are read when the take begins, not kept as they are: some mods change the saved list in place, so
 * the component from before would show the same as the one after.</p>
 */
final class CarriedContents {
    private static final EntityCapability<IItemHandler, Void> CURIOS = EntityCapability.createVoid(
            ResourceLocation.fromNamespaceAndPath("curios", "item_handler"), IItemHandler.class);

    private static final Codec<ItemStack> ITEM_AND_COUNT = RecordCodecBuilder.create(entry -> entry.group(
            ItemStack.SINGLE_ITEM_CODEC.fieldOf("item").forGetter(stack -> stack),
            Codec.INT.fieldOf("count").forGetter(ItemStack::getCount)).apply(entry, ItemStack::copyWithCount));

    /** Whole contents only: a value that fits a shape in part is not read. */
    private static final List<Decoder<List<ItemStack>>> SHAPES = List.of(
            // Supplementaries' quiver: the stacks under "items".
            ItemStack.OPTIONAL_CODEC.listOf().fieldOf("items").decoder(),
            // The stacks themselves: the game's bundle, which Spell Engine's quivers use, and Inmis' backpack.
            ItemStack.OPTIONAL_CODEC.listOf(),
            // The game's container contents, each stack with its slot: Roots' quiver.
            ItemContainerContents.CODEC.map(contents -> contents.stream().toList()),
            // One item and its number, which may be more than a stack: Eternal Starlight's quiver.
            ITEM_AND_COUNT.listOf());

    /** The arrow as its holder stored it, and how many are gone. */
    record Loss(ItemStack kind, long count) {
    }

    private record Held(ItemStack holder, DataComponentType<?> type, List<ItemStack> before) {
    }

    private final HolderLookup.Provider registries;
    private final List<Held> held = new ArrayList<>();

    private CarriedContents(HolderLookup.Provider registries) {
        this.registries = registries;
    }

    static CarriedContents of(ServerPlayer player, HolderLookup.Provider registries) {
        CarriedContents contents = new CarriedContents(registries);
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) contents.hold(inventory.getItem(slot));
        IItemHandler worn = player.getCapability(CURIOS);
        for (int slot = 0; worn != null && slot < worn.getSlots(); slot++) contents.hold(worn.getStackInSlot(slot));
        return contents;
    }

    private void hold(ItemStack holder) {
        if (holder.isEmpty() || held.stream().anyMatch(entry -> entry.holder == holder)) return;
        // A stack with no components of its own holds nothing.
        for (var entry : holder.getComponentsPatch().entrySet()) {
            List<ItemStack> contents = entry.getValue().isEmpty() ? null : read(entry.getKey(), entry.getValue().get());
            if (contents != null && !contents.isEmpty()) held.add(new Held(holder, entry.getKey(), contents));
        }
    }

    /**
     * What the holders have lost of the arrow that was shot since; null when they show no such loss. A mod may put a
     * mark of its own on the arrow it hands over, so when no holder stored exactly that arrow, one that is the same
     * apart from what the shot arrow has on top counts. If two such kinds are gone, nothing shows which was shot.
     */
    Loss lost(ItemStack shot) {
        List<ItemStack> before = new ArrayList<>();
        List<ItemStack> after = new ArrayList<>();
        for (Held entry : held) {
            // The value in force, not the stack's own patch: an emptied quiver can be back at its item's default.
            Object value = entry.holder.get(entry.type);
            List<ItemStack> now = value == null ? null : read(entry.type, value);
            if (now == null) continue;
            before.addAll(entry.before);
            after.addAll(now);
        }
        boolean exact = count(before, shot) > 0L;
        List<ItemStack> kinds = new ArrayList<>();
        for (ItemStack stored : before) {
            boolean same = exact ? ItemStack.isSameItemSameComponents(stored, shot) : isUnmarked(stored, shot);
            if (same && count(kinds, stored) == 0L) kinds.add(stored.copyWithCount(1));
        }
        Loss loss = null;
        for (ItemStack kind : kinds) {
            long gone = count(before, kind) - count(after, kind);
            if (gone <= 0L) continue;
            if (loss != null) return null;
            loss = new Loss(kind, gone);
        }
        return loss;
    }

    /** Whether {@code shot} is {@code stored} with nothing changed, only with something added. */
    private static boolean isUnmarked(ItemStack stored, ItemStack shot) {
        if (!ItemStack.isSameItem(stored, shot)) return false;
        DataComponentPatch handed = shot.getComponentsPatch();
        return stored.getComponentsPatch().entrySet().stream()
                .allMatch(entry -> entry.getValue().equals(handed.get(entry.getKey())));
    }

    private static long count(List<ItemStack> stacks, ItemStack kind) {
        return stacks.stream().filter(stack -> ItemStack.isSameItemSameComponents(stack, kind))
                .mapToLong(ItemStack::getCount).sum();
    }

    /** The stacks one component saves, as new stacks; null when it saves something else or cannot be read. */
    @SuppressWarnings("unchecked")
    private <T> List<ItemStack> read(DataComponentType<T> type, Object value) {
        if (type.codec() == null) return null;
        try {
            var ops = registries.createSerializationContext(NbtOps.INSTANCE);
            Optional<Tag> saved = type.codec().encodeStart(ops, (T) value).result();
            if (saved.isEmpty()) return null;
            for (Decoder<List<ItemStack>> shape : SHAPES) {
                Optional<List<ItemStack>> stacks = shape.parse(ops, saved.get()).result();
                if (stacks.isPresent()) return stacks.get().stream().filter(stack -> !stack.isEmpty()).toList();
            }
        } catch (RuntimeException | LinkageError failure) {
            // One item that cannot be read must not hide what another holder shows.
            NeoForgeAmmoUseAuditBridge.logFailure("read a carried holder", failure);
        }
        return null;
    }
}
