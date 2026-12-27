package io.github.betapetey.eventtrail.inventory.spi;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.Optional;

/** Server-thread facts available while selecting the sole menu adapter. */
public record MenuAdapterContext(
        AbstractContainerMenu menu,
        ServerPlayer player,
        boolean boundedPhysicalCandidate,
        Optional<MenuPhysicalBlockTarget> openingBlockUse) {

    public MenuAdapterContext(AbstractContainerMenu menu, ServerPlayer player, boolean boundedPhysicalCandidate) {
        this(menu, player, boundedPhysicalCandidate, Optional.empty());
    }
}
