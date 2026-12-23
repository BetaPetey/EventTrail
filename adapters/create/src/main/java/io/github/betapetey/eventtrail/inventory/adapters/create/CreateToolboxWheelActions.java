package io.github.betapetey.eventtrail.inventory.adapters.create;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.BalancedTransferWriter;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * A player picking a placed Toolbox's compartment on the wheel. The click only links the hotbar slot; Create moves the
 * items on the Toolbox's next tick. The choice is kept, on the server thread, until that tick: the first delivery to
 * that player's slot from that compartment is their take at the Toolbox. Whatever that tick does, the choice then ends,
 * so a later automatic refill writes nothing.
 */
public final class CreateToolboxWheelActions {
    private static final String PROVIDER = "create-toolbox-wheel";
    private static final String SITE = "adapter:CreateToolboxWheelActions";
    /** The longest a choice waits for its Toolbox to tick: the tick of the click and the one after it. */
    private static final long WAIT_TICKS = 1;

    private record Choice(ServerPlayer player, int hotbarSlot, int compartment, long when, long gameTime) {
    }

    private static final Map<BlockEntity, List<Choice>> PENDING = new WeakHashMap<>();
    private static final ThreadLocal<Delivery> CURRENT = new ThreadLocal<>();

    private static final class Delivery {
        BlockEntity toolbox;
        List<Choice> choices;
        int compartment = -1;
        IItemHandler store;
        Map<InventoryItemIdentity, Long> storeBefore;
        long commandMark;
    }

    private CreateToolboxWheelActions() {
    }

    /** Create accepted the wheel choice: the packet is about to link this player's slot to this compartment. */
    public static void chosen(BlockEntity toolbox, int compartment, Player actor, int hotbarSlot) {
        try {
            if (!(actor instanceof ServerPlayer player) || toolbox == null
                    || !(toolbox.getLevel() instanceof ServerLevel level) || CommandPresence.inCommand()
                    || !CreateOpeningScope.human(player) || !EventTrailManager.getInstance().admitCapture()) return;
            List<Choice> choices = PENDING.computeIfAbsent(toolbox, ignored -> new ArrayList<>(1));
            choices.removeIf(earlier -> earlier.player() == player && earlier.hotbarSlot() == hotbarSlot);
            choices.add(new Choice(player, hotbarSlot, compartment, System.currentTimeMillis(),
                    level.getGameTime()));
        } catch (RuntimeException | LinkageError failure) {
            failed("chosen", failure);
        }
    }

    /** Around the Toolbox's own tick over its linked players. Runs {@code original} exactly once. */
    public static void tick(BlockEntity toolbox, Runnable original) {
        Delivery delivery = null;
        try {
            // A client's copy of the Toolbox ticks too, on another thread, and holds no choices.
            if (toolbox.getLevel() instanceof ServerLevel level) {
                List<Choice> choices = PENDING.remove(toolbox);
                if (choices != null) {
                    choices.removeIf(choice -> level.getGameTime() - choice.gameTime() > WAIT_TICKS);
                    delivery = new Delivery();
                    delivery.toolbox = toolbox;
                    delivery.choices = choices;
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            failed("tick", failure);
        }
        if (delivery == null) {
            original.run();
            return;
        }
        Delivery outer = CURRENT.get();
        CURRENT.set(delivery);
        try {
            original.run();
        } finally {
            if (outer == null) CURRENT.remove(); else CURRENT.set(outer);
        }
    }

    /** Around the tick's real take from a compartment. Returns what {@code original} returns. */
    public static ItemStack take(IItemHandler store, int compartment, Supplier<ItemStack> original) {
        Delivery delivery = CURRENT.get();
        if (delivery != null) {
            try {
                delivery.compartment = compartment;
                delivery.store = store;
                delivery.storeBefore = BalancedTransferWriter.totals(store);
                delivery.commandMark = CommandEntryCount.count();
            } catch (RuntimeException | LinkageError failure) {
                delivery.storeBefore = null;
                failed("take", failure);
            }
        }
        return original.get();
    }

    /** Around the tick writing the taken items into the linked hotbar slot. Runs {@code original} exactly once. */
    public static void receive(Inventory inventory, int hotbarSlot, Runnable original) {
        Delivery delivery = CURRENT.get();
        Choice choice = null;
        Map<InventoryItemIdentity, Long> carriedBefore = null;
        try {
            if (delivery != null && delivery.storeBefore != null) {
                choice = claim(delivery, inventory.player, hotbarSlot);
                if (choice != null) carriedBefore = BalancedTransferWriter.totals(inventory);
            }
        } catch (RuntimeException | LinkageError failure) {
            choice = null;
            failed("receive", failure);
        }
        original.run();
        if (choice == null) return;
        try {
            write(delivery, choice, carriedBefore, BalancedTransferWriter.totals(inventory));
        } catch (RuntimeException | LinkageError failure) {
            failed("write", failure);
        }
    }

    private static Choice claim(Delivery delivery, Player player, int hotbarSlot) {
        for (var choices = delivery.choices.iterator(); choices.hasNext();) {
            Choice choice = choices.next();
            if (choice.player() == player && choice.hotbarSlot() == hotbarSlot
                    && choice.compartment() == delivery.compartment) {
                choices.remove();
                return choice;
            }
        }
        return null;
    }

    private static void write(Delivery delivery, Choice choice, Map<InventoryItemIdentity, Long> carriedBefore,
                              Map<InventoryItemIdentity, Long> carriedAfter) {
        BalancedTransferWriter.Moves moves = BalancedTransferWriter.between(
                List.of(carriedBefore, delivery.storeBefore),
                List.of(carriedAfter, BalancedTransferWriter.totals(delivery.store)));
        if (moves.nothing()) return;
        if (CommandPresence.inCommand() || CommandEntryCount.count() != delivery.commandMark) {
            gap("a command ran during the delivery");
            return;
        }
        if (moves.unbalanced()) {
            gap("what left the Toolbox is not what reached the player");
            return;
        }
        ServerPlayer player = choice.player();
        if (!CreateOpeningScope.human(player)
                || !(delivery.toolbox.getLevel() instanceof ServerLevel level)) return;
        ContainerTarget toolbox = CreateBlockTargets.of(level, delivery.toolbox.getBlockPos().immutable(),
                delivery.toolbox, PROVIDER);
        if (toolbox == null) {
            gap("the Toolbox has no proved place");
            return;
        }
        BalancedTransferWriter.write(player, choice.when(), BalancedTransferWriter.newAction(), 1L, moves,
                java.util.Arrays.asList(null, toolbox), PROVIDER);
    }

    private static void gap(String detail) {
        UniversalContainerTracker.reportUnattributableAction(null, "Create Toolbox wheel: " + detail);
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE, SITE + "." + site, failure);
    }
}
