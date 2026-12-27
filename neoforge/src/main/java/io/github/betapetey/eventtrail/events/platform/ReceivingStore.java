package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.DirectPhysicalHandlerResolver;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Says whether the block beside the clicked one took in exactly what a click put through its item handler. It asks two
 * rules that stand already and adds none: a vanilla chest, barrel or shulker box is proven by
 * {@link DirectPhysicalHandlerResolver} (of a double chest the half at {@code position}, as when it is opened there), any
 * other block by its own saved items ({@link DirectStoreSources.HandlerStore#ownItemsMoved}). A controller, whose handler
 * shows other blocks' items, is never named.
 */
public final class ReceivingStore {
    private final ServerLevel level;
    private final BlockPos position;
    private final BlockEntity holder;
    private final DirectPhysicalHandlerResolver.Binding chest;
    private final DirectStoreSources.HandlerStore saved;
    private final PhysicalContainerLocationBinding place;
    private final Map<InventoryItemIdentity, Long> before;

    private ReceivingStore(ServerLevel level, BlockPos position, BlockEntity holder,
            DirectPhysicalHandlerResolver.Binding chest, DirectStoreSources.HandlerStore saved,
            PhysicalContainerLocationBinding place, Map<InventoryItemIdentity, Long> before) {
        this.level = level;
        this.position = position;
        this.holder = holder;
        this.chest = chest;
        this.saved = saved;
        this.place = place;
        this.before = before;
    }

    /** Before the native put. Empty when the block at {@code position} can't be read. */
    public static Optional<ReceivingStore> before(ServerLevel level, BlockPos position) {
        try {
            BlockPos at = position.immutable();
            BlockEntity holder = level.getBlockEntity(at);
            IItemHandler handler = holder == null ? null : level.getCapability(Capabilities.ItemHandler.BLOCK, at,
                    holder.getBlockState(), holder, null);
            if (handler == null) return Optional.empty();
            var chest = DirectPhysicalHandlerResolver.resolve(level,
                    new BlockHitResult(Vec3.atCenterOf(at), Direction.UP, at, false), null, handler).orElse(null);
            if (chest != null) {
                return chest.snapshot().map(cells ->
                        new ReceivingStore(level, at, holder, chest, null, null, totals(cells)));
            }
            var saved = DirectStoreSources.handlerStore(level, at, holder);
            if (saved == null) return Optional.empty();
            String dimension = level.dimension().location().toString();
            var target = ContainerTarget.block(dimension, at,
                    DisplayNameResolver.blockDisplayName(holder.getBlockState().getBlock()), BackingContextKind.WORLD_BLOCK,
                    dimension + "|" + at.getX() + "," + at.getY() + "," + at.getZ());
            var before = DirectStoreSources.totals(saved.contents());
            return PhysicalContainerLocationBinding.capture(level, target, List.of(holder), () -> true)
                    .map(place -> new ReceivingStore(level, at, holder, null, saved, place, before));
        } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
            return Optional.empty();
        }
    }

    /** After it: the block's target when its store grew by exactly {@code put} and nothing else in it changed. */
    public Optional<ContainerTarget> received(Map<InventoryItemIdentity, Long> put) {
        try {
            if (chest != null) {
                return chest.snapshot().filter(cells -> grewBy(put, totals(cells))).flatMap(cells -> chest.committedTarget());
            }
            var after = DirectStoreSources.handlerStore(level, position, holder);
            return after != null && grewBy(put, DirectStoreSources.totals(after.contents())) && saved.ownItemsMoved(after)
                    ? place.currentTarget() : Optional.empty();
        } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
            return Optional.empty();
        }
    }

    private boolean grewBy(Map<InventoryItemIdentity, Long> put, Map<InventoryItemIdentity, Long> after) {
        Map<InventoryItemIdentity, Long> change = new HashMap<>(after);
        before.forEach((item, count) -> change.merge(item, -count, Long::sum));
        change.values().removeIf(count -> count == 0);
        return !change.isEmpty() && change.equals(put);
    }

    private static Map<InventoryItemIdentity, Long> totals(List<ItemStack> cells) {
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (ItemStack cell : cells) {
            if (!cell.isEmpty()) totals.merge(InventoryItemIdentity.of(cell), (long) cell.getCount(), Long::sum);
        }
        return totals;
    }
}
