package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * GF-SCOPE: the one inventory-gain rule shared with GF-DROPPICK (plan review; Owner Q11, C11). In a use scope with no
 * player break session, when a block vanished and the player's inventory gained items, a withdrawal row at that block
 * is written only for the vanished block's own item or for items the block held (its stored contents), for the amount
 * the inventory actually gained. Every other gain is not a withdrawal: drops gained inside a break session, a crop's
 * produce (a harvest is his pickup, R2-1) and anything that matches neither are GF-DROPPICK's to judge.
 */
final class PlayerActionScopeGains {
    /** A block that is as many items as this says: candles, sea pickles, layers of snow, turtle eggs, petals. */
    private static final List<IntegerProperty> PIECES = List.of(BlockStateProperties.CANDLES, BlockStateProperties.PICKLES,
            BlockStateProperties.LAYERS, BlockStateProperties.EGGS, BlockStateProperties.FLOWER_AMOUNT);

    /** What the inventory gained of one exact item (components included, count excluded). */
    record Gain(ItemStack sample, long count) {
    }

    /** A block that vanished in the scope: its own item and the stacks it held at its first touch. */
    record Vanished(PlayerActionScopeFrame.Touch touch, Item ownItem, List<ItemStack> contents) {
    }

    /** One withdrawal row: this much of this exact item, at this vanished block. */
    record Grant(PlayerActionScopeFrame.Touch touch, ItemStack sample, long count) {
    }

    private PlayerActionScopeGains() {
    }

    /** The net gain of each exact item between two snapshots of the same inventory slots. */
    static Map<InventoryItemIdentity, Gain> gains(List<ItemStack> before, List<ItemStack> after) {
        Map<InventoryItemIdentity, long[]> delta = new LinkedHashMap<>();
        Map<InventoryItemIdentity, ItemStack> samples = new LinkedHashMap<>();
        add(after, delta, samples, 1);
        add(before, delta, samples, -1);
        Map<InventoryItemIdentity, Gain> gains = new LinkedHashMap<>();
        for (Map.Entry<InventoryItemIdentity, long[]> entry : delta.entrySet()) {
            if (entry.getValue()[0] > 0L) {
                gains.put(entry.getKey(), new Gain(samples.get(entry.getKey()), entry.getValue()[0]));
            }
        }
        return gains;
    }

    /** The proven packed receipt is spent once, leaving every other gain available to the loose allocator. */
    static Map<InventoryItemIdentity, Gain> reservePackedReceipt(Map<InventoryItemIdentity, Gain> gains, ItemStack box) {
        InventoryItemIdentity identity = InventoryItemIdentity.of(box);
        Gain gain = gains.get(identity);
        if (gain == null) return gains;
        Map<InventoryItemIdentity, Gain> remaining = new LinkedHashMap<>(gains);
        if (gain.count() == 1) remaining.remove(identity);
        else remaining.put(identity, new Gain(gain.sample(), gain.count() - 1));
        return remaining;
    }

    private static void add(List<ItemStack> stacks, Map<InventoryItemIdentity, long[]> delta,
                            Map<InventoryItemIdentity, ItemStack> samples, int sign) {
        for (ItemStack stack : stacks) {
            if (stack == null || stack.isEmpty()) continue;
            InventoryItemIdentity identity = InventoryItemIdentity.of(stack);
            delta.computeIfAbsent(identity, ignored -> new long[1])[0] += (long) sign * stack.getCount();
            samples.putIfAbsent(identity, stack.copyWithCount(1));
        }
    }

    /**
     * Matches the gains to the vanished blocks, in first-touch order: first the exact stacks each block held, then the
     * block's own item (any components), as many as the block was. More of that item than all the blocks were arrived
     * too, so the first of them has it: the number is what the player got. A gain is used once; what is left matches
     * nothing.
     */
    static List<Grant> allocate(List<Vanished> vanished, Map<InventoryItemIdentity, Gain> gains) {
        List<Grant> grants = new ArrayList<>(allocateWhatTheBlocksWere(vanished, gains));
        Map<InventoryItemIdentity, Gain> left = PlayerActionScopePickups.leftover(gains, grants);
        for (Vanished block : vanished) {
            for (var rest = left.values().iterator(); block.ownItem() != null && rest.hasNext(); ) {
                Gain more = rest.next();
                if (more.sample().getItem() != block.ownItem()) continue;
                rest.remove();
                int same = 0;
                while (same < grants.size() && !(grants.get(same).touch() == block.touch()
                        && ItemStack.isSameItemSameComponents(grants.get(same).sample(), more.sample()))) same++;
                if (same == grants.size()) grants.add(new Grant(block.touch(), more.sample(), more.count()));
                else grants.set(same, new Grant(block.touch(), more.sample(), grants.get(same).count() + more.count()));
            }
        }
        return List.copyOf(grants);
    }

    /** As {@link #allocate}, without what arrived beyond that. */
    static List<Grant> allocateWhatTheBlocksWere(List<Vanished> vanished, Map<InventoryItemIdentity, Gain> gains) {
        Map<InventoryItemIdentity, long[]> left = new LinkedHashMap<>();
        for (Map.Entry<InventoryItemIdentity, Gain> entry : gains.entrySet()) {
            left.put(entry.getKey(), new long[] {entry.getValue().count()});
        }
        List<Grant> grants = new ArrayList<>();
        for (Vanished block : vanished) {
            Map<InventoryItemIdentity, long[]> held = new LinkedHashMap<>();
            Map<InventoryItemIdentity, ItemStack> heldSamples = new LinkedHashMap<>();
            add(block.contents(), held, heldSamples, 1);
            for (Map.Entry<InventoryItemIdentity, long[]> entry : held.entrySet()) {
                long[] remaining = left.get(entry.getKey());
                if (remaining == null || remaining[0] <= 0L) continue;
                long take = Math.min(remaining[0], entry.getValue()[0]);
                remaining[0] -= take;
                grants.add(new Grant(block.touch(), heldSamples.get(entry.getKey()), take));
            }
            if (block.ownItem() == null) continue;
            long own = pieces(block.touch().before);
            for (Map.Entry<InventoryItemIdentity, long[]> entry : left.entrySet()) {
                Gain gain = gains.get(entry.getKey());
                if (entry.getValue()[0] <= 0L || gain.sample().getItem() != block.ownItem()) continue;
                long take = Math.min(entry.getValue()[0], own);
                entry.getValue()[0] -= take;
                grants.add(new Grant(block.touch(), gain.sample(), take));
                own -= take;
                if (own == 0L) break;
            }
        }
        return List.copyOf(grants);
    }

    /** How many of its own item the block is, by its state: two for a double slab, four for four candles. */
    private static int pieces(BlockState state) {
        if (state.getOptionalValue(BlockStateProperties.SLAB_TYPE).orElse(null) == SlabType.DOUBLE) return 2;
        for (IntegerProperty pieces : PIECES) if (state.hasProperty(pieces)) return state.getValue(pieces);
        return 1;
    }

    /**
     * The gains whose number the vanished blocks do not explain, so a script's gift can be in them. What reached the
     * player and what fell must be at least what the blocks held, and at most each block's own item more: a creative
     * take-down gives none, and the two halves of a door or a bed are one item. Where a block's state says that it is
     * several items, only all of them or none explain the number. A block's own item is compared by its kind, for it can
     * carry data; and when it does, the contents may still be in it, so none of them is explained. Every gain is
     * unexplained when what fell is not known ({@code fallen} is null).
     */
    static Set<InventoryItemIdentity> unexplained(List<Vanished> vanished, Map<InventoryItemIdentity, Gain> gains,
                                                  List<ItemStack> fallen) {
        if (fallen == null) return Set.copyOf(gains.keySet());
        Map<Item, Long> own = new HashMap<>();
        Set<Item> several = new HashSet<>();
        for (Vanished block : vanished) {
            if (block.ownItem() == null) continue;
            long pieces = secondHalf(block, vanished) ? 0L : pieces(block.touch().before);
            own.merge(block.ownItem(), pieces, Long::sum);
            if (pieces > 1L) several.add(block.ownItem());
        }
        Map<Object, Long> held = new HashMap<>();
        for (Vanished block : vanished) block.contents().forEach(stack -> count(held, own, stack, stack.getCount()));
        Map<Object, Long> came = new HashMap<>();
        gains.values().forEach(gain -> count(came, own, gain.sample(), gain.count()));
        fallen.forEach(stack -> count(came, own, stack, stack.getCount()));
        boolean carriesData = Stream.concat(gains.values().stream().map(Gain::sample), fallen.stream())
                .anyMatch(stack -> own.containsKey(stack.getItem()) && !stack.getComponentsPatch().isEmpty());
        Set<InventoryItemIdentity> unexplained = new HashSet<>();
        gains.forEach((identity, gain) -> {
            Object kind = kind(own, gain.sample());
            long least = held.getOrDefault(kind, 0L);
            long most = least + own.getOrDefault(kind, 0L);
            long number = came.get(kind);
            boolean between = number > least && number < most;
            if (number < least || number > most || between && several.contains(gain.sample().getItem())
                    || carriesData && least > 0L) {
                unexplained.add(identity);
            }
        });
        return unexplained;
    }

    /**
     * The gains without those that no line can place. Where two blocks that went in the click can have given an item, a
     * take is right only when all they had of it reached the player, in one form; else it could name the wrong one. Of
     * that, only the vanished blocks' share stays: {@code swapped} blocks became others, and what {@code others} gave is
     * for another part of EventTrail to write. The parts of one block, such as a belt ({@link #areParts}), are one item:
     * that stays when no other one fell.
     */
    static Map<InventoryItemIdentity, Gain> placed(List<Vanished> vanished, List<Vanished> swapped, List<Vanished> others,
                                                   Map<InventoryItemIdentity, Gain> gains, List<ItemStack> fallen) {
        List<Vanished> all = Stream.of(vanished, swapped, others).flatMap(List::stream).toList();
        if (gains.isEmpty() || all.size() < 2) return gains;
        Map<Item, Long> own = new HashMap<>();
        for (Vanished block : all) if (block.ownItem() != null) own.put(block.ownItem(), 0L);
        Map<Object, Integer> sources = new HashMap<>();
        Map<Object, Long> total = new HashMap<>();
        Map<Object, Long> ours = new HashMap<>();
        Set<Object> theirs = new HashSet<>();
        for (int index = 0; index < all.size(); index++) {
            Vanished block = all.get(index);
            Map<Object, Long> had = new HashMap<>();
            block.contents().forEach(stack -> count(had, own, stack, stack.getCount()));
            if (block.ownItem() != null) {
                had.merge(block.ownItem(), secondHalf(block, all) ? 0L : pieces(block.touch().before), Long::sum);
            }
            for (Map.Entry<Object, Long> entry : had.entrySet()) {
                if (entry.getValue() > 0L) sources.merge(entry.getKey(), 1, Integer::sum);
                total.merge(entry.getKey(), entry.getValue(), Long::sum);
                if (index < vanished.size()) ours.merge(entry.getKey(), entry.getValue(), Long::sum);
                if (index >= vanished.size() + swapped.size()) theirs.add(entry.getKey());
            }
        }
        Map<Object, Long> came = new HashMap<>();
        Map<Object, Integer> forms = new HashMap<>();
        for (Gain gain : gains.values()) {
            count(came, own, gain.sample(), gain.count());
            forms.merge(kind(own, gain.sample()), 1, Integer::sum);
        }
        Map<InventoryItemIdentity, Gain> placed = new LinkedHashMap<>();
        gains.forEach((identity, gain) -> {
            Object kind = kind(own, gain.sample());
            Long share = ours.get(kind);
            if (share == null || sources.getOrDefault(kind, 0) < 2 && !theirs.contains(kind)) {
                placed.put(identity, gain);
                return;
            }
            if (forms.get(kind) > 1) return;
            boolean partsOfOne = own.containsKey(kind) && !theirs.contains(kind) && share > 0L && gain.count() == 1L
                    && total.get(kind) == (long) sources.get(kind) && areParts(all, kind)
                    && fallen != null && fallen.stream().noneMatch(stack -> stack.getItem() == kind);
            if (partsOfOne) placed.put(identity, gain);
            else if (share > 0L && came.get(kind).equals(total.get(kind))) {
                placed.put(identity, new Gain(gain.sample(), share));
            }
        });
        return placed;
    }

    /**
     * Whether the blocks with this own item are the parts of one, by what they say themselves: the same block, whose
     * state names its part, and one of the parts is there only once, as the start of a belt is.
     */
    private static boolean areParts(List<Vanished> blocks, Object ownItem) {
        List<BlockState> states = blocks.stream().filter(block -> block.ownItem() == ownItem)
                .map(block -> block.touch().before).toList();
        if (states.stream().map(BlockState::getBlock).distinct().count() != 1L) return false;
        for (Property<?> property : states.getFirst().getProperties()) {
            if (!property.getName().equals("part")) continue;
            List<Object> parts = states.stream().<Object>map(state -> state.getValue(property)).toList();
            if (parts.stream().anyMatch(part -> Collections.frequency(parts, part) == 1)) return true;
        }
        return false;
    }

    /** Whether something like {@code sample} lay inside a vanished block. */
    static boolean layInside(List<Vanished> vanished, ItemStack sample) {
        return vanished.stream().anyMatch(block ->
                block.contents().stream().anyMatch(stack -> ItemStack.isSameItemSameComponents(stack, sample)));
    }

    /** The upper half of a door or a tall plant, or the head of a bed, whose other half vanished too. */
    private static boolean secondHalf(Vanished block, List<Vanished> vanished) {
        BlockState state = block.touch().before;
        BlockPos other = block.touch().key.position();
        if (state.getOptionalValue(BlockStateProperties.DOUBLE_BLOCK_HALF).orElse(null) == DoubleBlockHalf.UPPER) {
            other = other.below();
        } else if (state.getOptionalValue(BlockStateProperties.BED_PART).orElse(null) == BedPart.HEAD
                && state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            other = other.relative(state.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite());
        } else {
            return false;
        }
        PlayerActionScopeFrame.Key first = new PlayerActionScopeFrame.Key(block.touch().key.level(), other);
        return vanished.stream().anyMatch(half -> half.touch().key.equals(first)
                && half.touch().before.getBlock() == state.getBlock());
    }

    private static void count(Map<Object, Long> counts, Map<Item, Long> own, ItemStack stack, long number) {
        if (!stack.isEmpty()) counts.merge(kind(own, stack), number, Long::sum);
    }

    private static Object kind(Map<Item, Long> own, ItemStack stack) {
        return own.containsKey(stack.getItem()) ? stack.getItem() : InventoryItemIdentity.of(stack);
    }
}
