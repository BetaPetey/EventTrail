package io.github.betapetey.eventtrail.inventory.adapters.quark;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Evidence for the Quark seed attempts and contents writeback of one held pouch use. */
public final class QuarkSeedPouchPlantingActions {
    private static final ResourceLocation STORED_ITEM = ResourceLocation.fromNamespaceAndPath("quark", "stored_item");
    private static final ResourceLocation ITEM_COUNT = ResourceLocation.fromNamespaceAndPath("quark", "item_count");
    private static final TagKey<Item> SEEDS = ItemTags.create(
            ResourceLocation.fromNamespaceAndPath("quark", "seed_pouch_holdable"));

    private final Object level;
    private final ItemStack pouch;
    private final Contents before;
    private final int cellLimit;
    // A null value means the attempt wrote to the cell but its placement is unproven: no seed is counted for it.
    private final Map<BlockPos, Cell> cells = new LinkedHashMap<>();
    // Cells another player or a command wrote to: the only ones whose place row is withheld.
    private final Set<BlockPos> othersCells = new HashSet<>();
    private ItemStack seed = ItemStack.EMPTY;
    private int remaining;
    private Contents written;
    private Attempt active;

    public QuarkSeedPouchPlantingActions(Object level, ItemStack pouch, Contents before, int cellLimit) {
        this.level = level;
        this.pouch = pouch;
        this.before = before;
        this.remaining = before.count();
        this.cellLimit = cellLimit;
    }

    /** Quark removes both components when the pouch empties. Its wrapper compares the contained stack and components. */
    public record Contents(Object storedItem, int count) {
        public static Contents read(ItemStack pouch) {
            DataComponentType<?> item = BuiltInRegistries.DATA_COMPONENT_TYPE.get(STORED_ITEM);
            DataComponentType<?> count = BuiltInRegistries.DATA_COMPONENT_TYPE.get(ITEM_COUNT);
            if (item == null || count == null) return null;
            Object stack = pouch.get(item);
            Object quantity = pouch.get(count);
            if (stack == null && quantity == null) return new Contents(null, 0);
            return stack != null && quantity instanceof Integer amount && amount > 0
                    ? new Contents(stack, amount) : null;
        }
    }

    /** The representative read by Quark from the very same pouch before copying it for the native attempts. */
    public void seedRead(ItemStack representative) {
        seed = representative.copyWithCount(1);
    }

    public static boolean isSeed(ItemStack stack) {
        return stack.is(SEEDS);
    }

    public boolean hasSeed() {
        return !seed.isEmpty();
    }

    public ItemStack pouch() {
        return pouch;
    }

    public boolean usesSeed(ItemStack stack) {
        return !seed.isEmpty() && ItemStack.isSameItemSameComponents(seed, stack);
    }

    /** Quark can first transfer to a chest and then enter the seed loop. Those seeds pay for no planting. */
    public void chestDebit(int amount) {
        remaining -= amount;
    }

    public Attempt beginAttempt(BlockPos target, boolean eligible, long commandMark) {
        if (active != null) return null;
        active = new Attempt(target.immutable(), eligible, commandMark);
        return active;
    }

    public static final class Attempt {
        private final BlockPos target;
        private final boolean eligible;
        private final long commandMark;
        private boolean changed;
        private BlockState placed;

        private Attempt(BlockPos target, boolean eligible, long commandMark) {
            this.target = target;
            this.eligible = eligible;
            this.commandMark = commandMark;
        }
    }

    /**
     * Watches the scope's block writes; the scope still handles every one of them. The first write at an attempt's
     * target is the seed's own placement, whichever block the game put there (bamboo places a shoot, a vine can place
     * its body). Any other write at a cell takes that cell's seed out of the count.
     */
    public void beforeWrite(Object writeLevel, BlockPos pos, BlockState beforeState, BlockState afterState,
                            boolean masked, boolean othersOrCommand) {
        if (writeLevel != level || beforeState == afterState) return;
        boolean targeted = active != null && active.target.equals(pos);
        if (!targeted && !cells.containsKey(pos)) return;
        if (othersOrCommand) othersCells.add(pos.immutable());
        if (!cells.containsKey(pos) && cells.size() >= cellLimit) return;
        cells.put(pos.immutable(), null);
        if (!targeted) return;
        active.placed = !active.changed && active.eligible && !masked && beforeState.canBeReplaced()
                && !afterState.isAir() && !beforeState.is(afterState.getBlock()) ? afterState : null;
        active.changed = true;
    }

    /** CONSUME funds one native shrink in survival. Placement still needs a live, owned cell. */
    public void endAttempt(Attempt attempt, InteractionResult result, boolean creative, boolean eligible,
                           long commandMark) {
        if (attempt == null || attempt != active) return;
        active = null;
        boolean spent = result == InteractionResult.CONSUME && !creative && remaining > 0;
        if (spent) remaining--;
        if (attempt.placed != null && result != null && result.consumesAction()
                && eligible && attempt.commandMark == commandMark) {
            cells.put(attempt.target, new Cell(attempt.placed, spent));
        }
    }

    public void finishUse(ItemStack held, Contents after) {
        if (held == pouch && after != null && after.count() == remaining
                && (remaining == 0 ? after.storedItem() == null : Objects.equals(before.storedItem(), after.storedItem()))) {
            written = after;
        }
    }

    /** A failed native call cannot establish ownership or a contents receipt. */
    public void abortUse() {
        cells.replaceAll((pos, cell) -> null);
        active = null;
        written = null;
    }

    /** Whether the cell's place row must be withheld: another player or a command wrote there. */
    public boolean refuses(BlockPos pos) {
        return othersCells.contains(pos);
    }

    public boolean committed(BlockPos pos, Function<BlockPos, BlockState> finalState) {
        Cell cell = cells.get(pos);
        return cell != null && cell.state() == finalState.apply(pos);
    }

    public Debit debit(ItemStack held, Contents after, Function<BlockPos, BlockState> finalState,
                       Predicate<BlockPos> hasPlaceRow) {
        if (held != pouch || written == null || !written.equals(after) || seed.isEmpty()) return null;
        int count = 0;
        for (var entry : cells.entrySet()) {
            Cell cell = entry.getValue();
            BlockPos pos = entry.getKey();
            if (cell != null && cell.spent() && committed(pos, finalState) && hasPlaceRow.test(pos)) count++;
        }
        return count == 0 ? null : new Debit(seed.copy(), count);
    }

    private record Cell(BlockState state, boolean spent) { }

    public record Debit(ItemStack seed, int count) { }
}
