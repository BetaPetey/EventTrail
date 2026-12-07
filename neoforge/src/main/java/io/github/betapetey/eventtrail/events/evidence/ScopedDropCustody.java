package io.github.betapetey.eventtrail.events.evidence;

import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/** Allocates the net loss of each possessed item kind to whole, world-admitted tosses in order. */
public final class ScopedDropCustody {
    private ScopedDropCustody() {
    }

    public static Snapshot snapshot(List<ItemStack> stacks) {
        List<KindCount> kinds = new ArrayList<>();
        for (ItemStack stack : stacks) {
            if (stack.isEmpty()) continue;
            int index = indexOf(kinds, stack);
            if (index < 0) {
                kinds.add(new KindCount(stack.copy(), stack.getCount()));
            } else {
                KindCount kind = kinds.get(index);
                kinds.set(index, new KindCount(kind.stack(), kind.count() + stack.getCount()));
            }
        }
        return new Snapshot(kinds);
    }

    public static Decision decide(Snapshot before, Snapshot after, List<CommittedItemDropEvidence> tosses) {
        long[] remaining = new long[before.kinds.size()];
        for (int index = 0; index < remaining.length; index++) {
            KindCount oldKind = before.kinds.get(index);
            int newIndex = indexOf(after.kinds, oldKind.stack());
            long afterCount = newIndex < 0 ? 0L : after.kinds.get(newIndex).count();
            remaining[index] = Math.max(0L, oldKind.count() - afterCount);
        }

        List<CommittedItemDropEvidence> kept = new ArrayList<>();
        for (CommittedItemDropEvidence toss : tosses) {
            ItemStack stack = toss.stack();
            int index = indexOf(before.kinds, stack);
            if (index >= 0 && remaining[index] >= stack.getCount()) {
                kept.add(toss);
                remaining[index] -= stack.getCount();
            }
        }
        return new Decision(kept, tosses.size() - kept.size());
    }

    private static int indexOf(List<KindCount> kinds, ItemStack stack) {
        for (int index = 0; index < kinds.size(); index++) {
            if (ItemStack.isSameItemSameComponents(kinds.get(index).stack(), stack)) return index;
        }
        return -1;
    }

    /** Copies of representative stacks, accessible only to the custody calculation. */
    public static final class Snapshot {
        private final List<KindCount> kinds;

        private Snapshot(List<KindCount> kinds) {
            this.kinds = List.copyOf(kinds);
        }
    }

    public record Decision(List<CommittedItemDropEvidence> kept, int refusedTosses) {
        public Decision {
            kept = List.copyOf(kept);
        }
    }

    private record KindCount(ItemStack stack, long count) {
    }
}
