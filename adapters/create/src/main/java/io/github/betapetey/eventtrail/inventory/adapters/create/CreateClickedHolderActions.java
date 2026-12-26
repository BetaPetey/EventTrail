package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.AllItems;
import com.simibubi.create.content.kinetics.crafter.MechanicalCrafterBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Records what a click moves between a player and a Mechanical Crafter, whose store the general rule can't read: connected
 * crafters share their input, and the last item starts the craft. So a row needs both sides: the player's items changed by
 * exactly these, and the block changed to match. Any other outcome is left to the general rule.
 */
public final class CreateClickedHolderActions {
    private static final String PROVIDER = "create-clicked-holder";
    private static final Field CRAFTER = field(MechanicalCrafterBlockEntity.Inventory.class, "blockEntity");
    private static final Field COVERED = field(MechanicalCrafterBlockEntity.class, "covered");

    private CreateClickedHolderActions() {}

    /** Around Create's whole handling of one click on the block. Nothing here can stop or change that. */
    public static <R> R click(Level level, BlockPos clicked, Player player, ItemStack held, Supplier<R> original) {
        Runnable finish = null;
        try {
            BlockPos pos = clicked.immutable();
            var click = CreateHandMoves.atBlock(level, pos, player, PROVIDER);
            if (click != null && level.getBlockEntity(pos) instanceof MechanicalCrafterBlockEntity crafter) {
                finish = crafter(level, crafter, player, held, click);
            }
        } catch (RuntimeException | LinkageError failure) {
            failed("before", failure);
        }
        R result = original.get();
        try {
            if (finish != null) finish.run();
        } catch (RuntimeException | LinkageError failure) {
            failed("after", failure);
        }
        return result;
    }

    /**
     * Connected crafters share their input: a stack fills one cell after another, and each crafter that got an item has
     * its own row. A crafter that would take the item before the click and not after it is one that got it, also when the
     * craft has already begun.
     */
    private static Runnable crafter(Level level, MechanicalCrafterBlockEntity crafter, Player player, ItemStack held,
            CreateHandMoves.Click click) {
        BlockPos pos = crafter.getBlockPos();
        ItemStack one = held.isEmpty() ? ItemStack.EMPTY : held.copyWithCount(1);
        var free = new ArrayList<Cell>();
        if (!one.isEmpty()) {
            for (var cell : crafter.getInput().getInventories(level, pos)) {
                if (free.size() == held.getCount()) break;
                if (!takes(cell, one)) continue;
                BlockPos at = ((MechanicalCrafterBlockEntity) value(CRAFTER, cell)).getBlockPos();
                free.add(new Cell(cell, at.equals(pos) ? click : CreateHandMoves.atBlock(level, at, player, PROVIDER)));
            }
        }
        ItemStack inside = crafter.getInventory().getItem(0).copy();
        boolean covered = (boolean) value(COVERED, crafter);
        var before = totals(player);
        return () -> {
            var change = change(before, player);
            if (covered != (boolean) value(COVERED, crafter)) {
                // Creative keeps the cover in the hand and is not handed one that comes off; the rows are the same.
                ItemStack cover = covered ? AllItems.CRAFTER_SLOT_COVER.asStack() : one;
                boolean unpaid = player.isCreative() && change.isEmpty();
                if (!unpaid && !change.equals(Map.of(InventoryItemIdentity.of(cover), covered ? 1L : -1L))) {
                    // Create hands it to the bare hand that took it off. If it isn't there, nobody knows where it is, and
                    // the general rule doesn't see a cover.
                    click.unclear();
                } else if (covered) {
                    click.take(cover, 1);
                } else {
                    click.put(cover, 1);
                }
                click.write();
                return;
            }
            if (!inside.isEmpty() && crafter.getInventory().getItem(0).isEmpty()
                    && change.equals(Map.of(InventoryItemIdentity.of(inside), (long) inside.getCount()))) {
                click.take(inside, inside.getCount());
                click.write();
                return;
            }
            List<Cell> filled = free.stream().filter(cell -> !takes(cell.inventory(), one)).toList();
            if (filled.isEmpty() || filled.stream().anyMatch(cell -> cell.click() == null)
                    || !change.equals(Map.of(InventoryItemIdentity.of(one), -(long) filled.size()))) return;
            DirectStoreClaims.claimForAction(level, pos);
            for (Cell cell : filled) {
                cell.click().put(one, 1);
                cell.click().write();
            }
        };
    }

    private record Cell(MechanicalCrafterBlockEntity.Inventory inventory, CreateHandMoves.Click click) {}

    /** A trial insert, which changes nothing. */
    private static boolean takes(MechanicalCrafterBlockEntity.Inventory cell, ItemStack one) {
        return cell.insertItem(0, one.copy(), true).isEmpty();
    }

    private static Map<InventoryItemIdentity, Long> totals(Player player) {
        var totals = new HashMap<InventoryItemIdentity, Long>();
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
        }
        return totals;
    }

    /** What the player has more (or, negative, less) of than {@code before}. */
    private static Map<InventoryItemIdentity, Long> change(Map<InventoryItemIdentity, Long> before, Player player) {
        var change = totals(player);
        before.forEach((item, count) -> change.merge(item, -count, Long::sum));
        change.values().removeIf(count -> count == 0);
        return change;
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(owner.getName() + "." + name, failure);
        }
    }

    private static Object value(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException(field.getName(), failure);
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE_CLICKS, "adapter:CreateClickedHolderActions." + site, failure);
    }
}
