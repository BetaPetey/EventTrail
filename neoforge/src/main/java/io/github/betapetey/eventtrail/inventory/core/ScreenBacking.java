package io.github.betapetey.eventtrail.inventory.core;

import io.github.betapetey.eventtrail.inventory.core.WholeMenuPhysicalTargetResolver.CompoundMemberResolver;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The one container behind an open screen, together with the blocks it belongs to. There's always at least one block:
 * a container without one is no answer, because its items can't be logged for a block.
 */
record ScreenBacking(Container container, List<BlockEntity> blocks) {
    ScreenBacking {
        Objects.requireNonNull(container, "container");
        blocks = List.copyOf(blocks);
        if (blocks.isEmpty()) throw new IllegalArgumentException("A container behind a screen needs its block");
    }

    /**
     * Looks once for the container and takes the blocks from that same one. Server thread; only reads.
     *
     * @param halves gives both halves of a double container
     * @return empty when the container or its blocks can't be told. What a mod's menu throws goes on to the caller.
     */
    static Optional<ScreenBacking> of(
            AbstractContainerMenu menu, Container playerInventory, int maximumSlots, CompoundMemberResolver halves) {
        Optional<Container> container =
                WholeMenuPhysicalTargetResolver.onlyContainer(menu, playerInventory, maximumSlots);
        if (container.isEmpty()) return Optional.empty();
        List<BlockEntity> blocks = ContainerBlocks.behind(container.get(), halves);
        return blocks.isEmpty() ? Optional.empty() : Optional.of(new ScreenBacking(container.get(), blocks));
    }
}
