package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.core.WholeMenuPhysicalTargetResolver.CompoundMemberResolver;
import io.github.betapetey.eventtrail.mixin.CompoundContainerAccessor;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * From a container to the one or two blocks that hold its items. An empty list always means that it can't be told;
 * nothing may be logged for a block then. Server thread, reading only.
 */
final class ContainerBlocks {
    private ContainerBlocks() {}

    /** The two halves of a double container, in its own order. One that's missing stands there as null. */
    static List<Container> halvesOf(CompoundContainer pair) {
        CompoundContainerAccessor halves = (CompoundContainerAccessor) (Object) pair;
        return Arrays.asList(halves.eventtrail$firstContainer(), halves.eventtrail$secondContainer());
    }

    /**
     * The block that this container is, or both halves of a double one. One half alone is never given: the log would
     * name one chest while the items may have gone into the other.
     */
    static List<BlockEntity> behind(Container container, CompoundMemberResolver halves) {
        if (container instanceof BlockEntity block) return List.of(block);
        if (!(container instanceof CompoundContainer pair)) return List.of();
        try {
            List<Container> both = halves.members(pair);
            if (both.size() == 2 && both.get(0) != both.get(1)
                    && both.get(0) instanceof BlockEntity first && both.get(1) instanceof BlockEntity second) {
                return List.of(first, second);
            }
        } catch (RuntimeException | LinkageError changedByAnotherMod) {
            // Then the halves can't be told, which is the answer below.
        }
        return List.of();
    }

    /**
     * As {@link #behind}, for items that came without a screen: only the game's own double container counts, and every
     * block has to be one that Minecraft's chests, barrels and shulker boxes are built on.
     */
    static List<RandomizableContainerBlockEntity> chestsBehind(Container container, CompoundMemberResolver halves) {
        if (container instanceof CompoundContainer && container.getClass() != CompoundContainer.class) return List.of();
        List<RandomizableContainerBlockEntity> chests = new ArrayList<>(2);
        for (BlockEntity block : behind(container, halves)) {
            if (!(block instanceof RandomizableContainerBlockEntity chest)) return List.of();
            chests.add(chest);
        }
        return chests;
    }

    /** Whether a block behind this container is of exactly the class with this name; its mod may not be there. */
    static boolean anyIsOfClass(String className, Container container, CompoundMemberResolver halves) {
        for (BlockEntity block : behind(container, halves)) {
            if (block.getClass().getName().equals(className)) return true;
        }
        return false;
    }
}
