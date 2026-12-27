package io.github.betapetey.eventtrail.inventory.adapters.mekanism;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.inventory.access.AccessPointTargets;
import io.github.betapetey.eventtrail.inventory.access.GameAccessPoints;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import mekanism.common.inventory.container.item.PortableQIODashboardContainer;
import mekanism.common.inventory.container.slot.VirtualCraftingOutputSlot;
import mekanism.common.inventory.container.slot.VirtualInventoryContainerSlot;
import mekanism.common.inventory.container.tile.QIODashboardContainer;
import mekanism.common.inventory.slot.CraftingWindowInventorySlot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Mekanism's QIO Dashboard, the block and the one carried by hand. Its items lie on drives somewhere in the frequency and
 * have no slot in the screen, so {@link MekanismQioActions} reports what each of the player's own actions moved. The cells
 * of its crafting windows do have slots, and the tracker reads those ({@link #ownCells}). The rows are at the Dashboard's
 * block, or at the player who holds it.
 *
 * <p>The tracker chooses this adapter by the screen's exact class, beside {@link MekanismMenuAdapter} and under the same
 * key.</p>
 */
public final class MekanismQioMenuAdapter implements MenuTransactionAdapter {
    public static final String ID = "mekanism-10.7.19-qio-dashboard";
    private static final String ACCESS_SITE = AccessPointTargets.site(MekanismQioMenuAdapter.class.getName(), "accessPoint");
    private static final String FAMILY = "mekanism";

    @Override public String adapterId() { return ID; }
    @Override public boolean exact() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.AUTHORITATIVE_OPERATION; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        return context.menu() instanceof QIODashboardContainer || context.menu() instanceof PortableQIODashboardContainer
                ? AdapterMatch.SUPPORTED : AdapterMatch.NO_MATCH;
    }

    @Override
    public Optional<ContainerTarget> resolveAuthoritativeTarget(MenuAdapterContext context) {
        BlockEntity block = block(context);
        if (block != null) {
            String dimension = block.getLevel().dimension().location().toString();
            BlockPos at = block.getBlockPos();
            return Optional.of(new ContainerTarget(dimension, at.getX(), at.getY(), at.getZ(),
                    DisplayNameResolver.blockDisplayName(block.getBlockState().getBlock()), AccessKind.WIRED_NETWORK,
                    BackingContextKind.NETWORK, "mekanism:qio-dashboard:" + dimension + '@' + at.getX() + ',' + at.getY()
                            + ',' + at.getZ()));
        }
        ItemStack held = held(context);
        if (held == null) return Optional.empty();
        ServerPlayer player = context.player();
        BlockPos at = player.blockPosition();
        return Optional.of(new ContainerTarget(player.level().dimension().location().toString(), at.getX(), at.getY(), at.getZ(),
                DisplayNameResolver.itemContainerLabel(held), AccessKind.WIRELESS_NETWORK, BackingContextKind.NETWORK,
                "mekanism:qio-portable:" + player.getUUID()));
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return AccessPointTargets.resolve(AdapterKey.MEKANISM, ACCESS_SITE, context.player(), context.menu(), player -> {
            BlockEntity block = block(context);
            if (block != null) {
                return GameAccessPoints.block(AdapterKey.MEKANISM, ACCESS_SITE, FAMILY, block, BackingContextKind.NETWORK);
            }
            return GameAccessPoints.carried(AdapterKey.MEKANISM, ACCESS_SITE, FAMILY, player, player, held(context));
        });
    }

    @Override
    public Optional<BooleanSupplier> captureAccessPointGuard(MenuAdapterContext context) {
        BlockEntity block = block(context);
        if (block != null) return GameAccessPoints.blockGuard(block);
        ItemStack held = held(context);
        return held == null ? Optional.empty() : Optional.of(() -> held(context) == held);
    }

    /**
     * The nine input cells of each of the three crafting windows. Their items lie in the block, or in the data of the
     * Dashboard carried by hand. Mekanism's slots name no container of their own, so each cell is read through its slot.
     */
    @Override
    public Optional<OwnCells> ownCells(MenuAdapterContext context) {
        boolean carried = context.menu() instanceof PortableQIODashboardContainer;
        if (match(context) != AdapterMatch.SUPPORTED || !carried && block(context) == null) return Optional.empty();
        var cells = new ArrayList<OwnCells.Cell>();
        for (Slot slot : context.menu().slots) {
            if (slot instanceof VirtualInventoryContainerSlot window && !(slot instanceof VirtualCraftingOutputSlot)
                    && window.getInventorySlot() instanceof CraftingWindowInventorySlot cell) {
                cells.add(new OwnCells.Cell(cell, 0, cell::getStack));
            }
        }
        ItemStack held = held(context);
        ItemStack keeper = !carried ? null : held == null ? ItemStack.EMPTY : held;
        return cells.isEmpty() ? Optional.empty() : Optional.of(new OwnCells(cells, keeper));
    }

    @Override
    public boolean isWorldGridCraftOutput(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        return match(context) == AdapterMatch.SUPPORTED && slot instanceof VirtualCraftingOutputSlot;
    }

    /** The Dashboard block that this screen belongs to, while it stands. */
    private static BlockEntity block(MenuAdapterContext context) {
        if (!(context.menu() instanceof QIODashboardContainer screen)) return null;
        BlockEntity block = screen.getTileEntity();
        return block.isRemoved() ? null : block;
    }

    /** The portable Dashboard that this screen belongs to, still in the hand that opened it. */
    private static ItemStack held(MenuAdapterContext context) {
        if (!(context.menu() instanceof PortableQIODashboardContainer screen)) return null;
        ItemStack held = context.player().getItemInHand(screen.getHand());
        return held == screen.getStack() ? held : null;
    }
}
