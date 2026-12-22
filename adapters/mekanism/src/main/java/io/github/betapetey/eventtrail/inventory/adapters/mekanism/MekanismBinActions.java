package io.github.betapetey.eventtrail.inventory.adapters.mekanism;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.github.betapetey.eventtrail.inventory.core.TransactionDirection.DEPOSIT;
import static io.github.betapetey.eventtrail.inventory.core.TransactionDirection.WITHDRAWAL;

/** Evidence from the direct BlockBin calls. Capability and tile ticks never open a click. */
public final class MekanismBinActions {
    private static final ThreadLocal<Click> ACTIVE = new ThreadLocal<>();
    private static final AtomicLong NEXT_CLICK = new AtomicLong();
    private static final RateLimitedDiagnosticGate GAPS = new RateLimitedDiagnosticGate(60_000);

    private MekanismBinActions() {}

    /** The native tile exposes its sole Bin slot; its lock stack is a filter, not stock. */
    public record Backing(Supplier<Object> slot, Supplier<ItemStack> stock, Direction front, boolean creative) {}

    public static <T> T click(Level level, BlockPos pos, BlockState state, Player actor, InteractionHand hand,
                              TransactionDirection direction, Function<BlockEntity, Backing> backing,
                              Supplier<T> original) {
        Click parent = ACTIVE.get();
        Click click = null;
        try {
            if (level instanceof ServerLevel world && actor instanceof ServerPlayer player && eligible(player, world, pos)
                    && EventTrailManager.getInstance().admitCapture() && world.getBlockState(pos) == state) {
                BlockEntity tile = world.getBlockEntity(pos);
                Backing bin = backing.apply(tile);
                if (bin != null && tile != null) {
                    click = new Click(world, pos.immutable(), state, player, hand, direction, tile, bin);
                }
            }
        } catch (Throwable failure) {
            failure("begin", failure);
        }
        ACTIVE.set(click);
        try {
            T result = original.get();
            if (click != null) {
                Click completed = click;
                observe(completed, "finish", completed::finish);
            }
            return result;
        } finally {
            if (parent == null) ACTIVE.remove();
            else ACTIVE.set(parent);
        }
    }

    private static boolean eligible(ServerPlayer player, ServerLevel world, BlockPos pos) {
        return player.server != null && player.server.isSameThread() && player.level() == world
                && !player.isRemoved() && !player.isSpectator() && EventTrailEventHandler.isAdmittedPlayer(player)
                && world.getEntity(player.getUUID()) == player && world.hasChunkAt(pos)
                && player.canInteractWithBlock(pos, 1.0);
    }

    public static ItemStack insert(Object binSlot, ItemStack offered, boolean manualExecute,
                                   Supplier<ItemStack> original) {
        Click click = active(DEPOSIT);
        if (click == null || click.slot != binSlot || !manualExecute) return original.get();
        DirectStoreClaims.claimForAction(click.level, click.pos);
        ItemStack before = sample(click, "insert input", offered::copy);
        ItemStack remainder = original.get();
        observe(click, "insert result", () -> {
            if (before == null || before.isEmpty()) return;
            if (remainder == null || !remainder.isEmpty() && !same(before, remainder)
                    || remainder.getCount() > before.getCount() || click.pending != null) {
                click.invalid = true;
                return;
            }
            if (remainder.getCount() < before.getCount()) {
                click.pending = new Insertion(offered, before, remainder, remainder.copy());
            }
        });
        return remainder;
    }

    public static Void writeHand(Player actor, InteractionHand hand, ItemStack remainder, Supplier<Void> original) {
        Click click = active(DEPOSIT);
        if (click == null || click.player != actor || click.hand != hand) return original.get();
        return sourceWrite(click, remainder, () -> actor.getItemInHand(hand), original);
    }

    public static Object writeCell(NonNullList<?> cells, int index, Object remainder, Supplier<Object> original) {
        Click click = active(DEPOSIT);
        if (click == null || click.inventory.items != cells || !(remainder instanceof ItemStack stack)) {
            return original.get();
        }
        return sourceWrite(click, stack, () -> click.inventory.items.get(index), original);
    }

    private static <T> T sourceWrite(Click click, ItemStack remainder, Supplier<ItemStack> cell, Supplier<T> original) {
        Insertion insertion = click.pending;
        if (insertion == null || insertion.remainder != remainder) return original.get();
        click.pending = null;
        ItemStack before = sample(click, "deposit source", cell);
        Boolean matched = sample(click, "deposit source identity", () ->
                before == insertion.source && ItemStack.matches(insertion.before, before));
        T result = original.get();
        observe(click, "deposit source result", () -> {
            if (!Boolean.TRUE.equals(matched) || !ItemStack.matches(insertion.after, cell.get())) {
                click.uncertain = true;
                return;
            }
            click.add(insertion.before, insertion.before.getCount() - insertion.after.getCount());
        });
        return result;
    }

    public static int shrink(Object binSlot, int requested, boolean execute, Supplier<Integer> original) {
        Click click = active(WITHDRAWAL);
        if (click == null || click.slot != binSlot || !execute) return original.get();
        DirectStoreClaims.claimForAction(click.level, click.pos);
        ItemStack stock = sample(click, "withdrawal source", () -> click.bin.stock.get().copy());
        int taken = original.get();
        observe(click, "withdrawal source result", () -> {
            if (stock == null || stock.isEmpty() || taken < 0 || taken > requested || taken > stock.getCount()
                    || click.output != null) {
                click.invalid = true;
                return;
            }
            click.output = stock.copyWithCount(requested);
            click.extracted = taken;
        });
        return taken;
    }

    public static boolean deliver(Inventory inventory, ItemStack offered, Supplier<Boolean> original) {
        Click click = active(WITHDRAWAL);
        if (click == null || click.inventory != inventory || click.output == null || click.deliverySeen) {
            return original.get();
        }
        click.deliverySeen = true;
        Integer before = sample(click, "delivery inventory", () -> ItemStack.matches(click.output, offered)
                ? count(inventory, click.output) : null);
        boolean result = original.get();
        observe(click, "delivery result", () -> {
            if (before == null || !offered.isEmpty() && !same(click.output, offered)
                    || offered.getCount() > click.output.getCount()) {
                click.invalid = true;
                return;
            }
            int consumed = click.output.getCount() - offered.getCount();
            int received = count(inventory, click.output) - before;
            if (received > consumed) click.uncertain = true;
            click.add(click.output, Math.min(consumed, Math.max(0, received)));
            if (!result) click.overflow = offered.copy();
        });
        return result;
    }

    public static boolean eject(Level level, Entity entity, Supplier<Boolean> original) {
        Click click = active(WITHDRAWAL);
        if (click == null || click.level != level || !(entity instanceof ItemEntity item) || click.overflow.isEmpty()) {
            return original.get();
        }
        Boolean matches = sample(click, "overflow candidate", () -> click.matchesOverflow(item));
        boolean result = original.get();
        observe(click, "overflow result", () -> {
            if (Boolean.TRUE.equals(matches) && result && click.matchesOverflow(item)) {
                click.add(click.overflow, click.overflow.getCount());
                click.overflow = ItemStack.EMPTY;
            }
        });
        return result;
    }

    private static int count(Inventory inventory, ItemStack item) {
        int result = 0;
        for (ItemStack cell : inventory.items) {
            if (same(item, cell)) result += cell.getCount();
        }
        if (same(item, inventory.getItem(Inventory.SLOT_OFFHAND))) {
            result += inventory.getItem(Inventory.SLOT_OFFHAND).getCount();
        }
        return result;
    }

    private static boolean same(ItemStack first, ItemStack second) {
        return !first.isEmpty() && !second.isEmpty() && ItemStack.isSameItemSameComponents(first, second);
    }

    private static Click active(TransactionDirection direction) {
        Click click = ACTIVE.get();
        return click != null && !click.invalid && click.direction == direction ? click : null;
    }

    private static void observe(Click click, String site, Runnable body) {
        sample(click, site, () -> {
            body.run();
            return null;
        });
    }

    private static <T> T sample(Click click, String site, Supplier<T> body) {
        try {
            return body.get();
        } catch (Throwable failure) {
            click.invalid = true;
            failure(site, failure);
            return null;
        }
    }

    private static void failure(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.MEKANISM_BIN, "adapter:MekanismBinActions." + site, failure);
    }

    private static void gap(String reason) {
        GAPS.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                "Mekanism Bin transfer attribution gap ({}); suppressed {} such gap(s) since the last warning",
                reason, emission.suppressedSinceLastEmission()));
    }

    private record Insertion(ItemStack source, ItemStack before, ItemStack remainder, ItemStack after) {}

    private static final class Click {
        final ServerLevel level;
        final BlockPos pos;
        final ServerPlayer player;
        final InteractionHand hand;
        final TransactionDirection direction;
        final Backing bin;
        final Object slot;
        final Inventory inventory;
        final PhysicalContainerLocationBinding location;
        final ItemStack initialStock;
        final long time = System.currentTimeMillis();
        final long commandEntry = CommandEntryCount.count();
        final boolean commandAtStart = CommandPresence.inCommand();

        Insertion pending;
        ItemStack output;
        ItemStack overflow = ItemStack.EMPTY;
        ItemStack item = ItemStack.EMPTY;
        long units;
        int extracted;
        boolean deliverySeen;
        boolean invalid;
        boolean uncertain;

        Click(ServerLevel level, BlockPos pos, BlockState state, ServerPlayer player, InteractionHand hand,
              TransactionDirection direction, BlockEntity tile, Backing bin) {
            this.level = level;
            this.pos = pos;
            this.player = player;
            this.hand = hand;
            this.direction = direction;
            this.bin = bin;
            slot = bin.slot.get();
            inventory = player.getInventory();
            initialStock = bin.stock.get().copy();
            String world = level.dimension().location().toString();
            var target = ContainerTarget.block(world, pos, state.getBlock().getName().getString(),
                    BackingContextKind.WORLD_BLOCK, world + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
            location = PhysicalContainerLocationBinding.capture(level, target, List.of(tile),
                    () -> slot != null && bin.slot.get() == slot && level.getBlockState(pos) == state).orElseThrow();
        }

        boolean matchesOverflow(ItemEntity entity) {
            BlockPos front = pos.relative(bin.front);
            return entity.level() == level && entity.getX() == front.getX() + 0.5F
                    && entity.getY() == front.getY() + 0.3F && entity.getZ() == front.getZ() + 0.5F
                    && ItemStack.matches(overflow, entity.getItem());
        }

        void add(ItemStack stack, int count) {
            if (count <= 0) return;
            if (!item.isEmpty() && !same(item, stack)) {
                invalid = true;
                return;
            }
            if (item.isEmpty()) item = stack.copyWithCount(1);
            units += count;
        }

        boolean commandTainted() {
            return commandAtStart || CommandPresence.inCommand() || CommandEntryCount.count() != commandEntry;
        }

        void finish() {
            if (invalid || pending == null && units == 0 && output == null && !uncertain) return;
            var target = location.currentTarget();
            if (target.isEmpty() || !eligible(player, level, pos) || player.getInventory() != inventory) {
                gap("Bin or player changed before the click completed");
                return;
            }
            if (commandTainted()) {
                gap("command overlapped the click");
                return;
            }
            ItemStack finalStock = bin.stock.get();
            long proved = direction == DEPOSIT ? units : Math.min(units, extracted);
            long expectedChange = direction == DEPOSIT ? units : -extracted;
            long stockChange = (long) finalStock.getCount() - initialStock.getCount();
            if (bin.creative) {
                // Creative deposits seed the fixed stock or leave it alone. The player's source pays only its offer.
                expectedChange = direction == DEPOSIT && initialStock.isEmpty() && units > 0
                        ? finalStock.getCount() : 0;
            }
            if (uncertain || pending != null || stockChange != expectedChange
                    || direction == WITHDRAWAL && units != extracted) {
                gap("credited " + proved + " of " + (direction == DEPOSIT ? units : extracted)
                        + " native units; stock changed by " + stockChange + ", expected " + expectedChange);
            }
            if (proved <= 0 || !ContainerTransactionRecordingPolicy.enabled(direction)) return;

            var evidence = new InventoryTransactionEvidence(time, player.getUUID(), player.getGameProfile().getName(),
                    false, NEXT_CLICK.incrementAndGet(), 1, direction, InventoryItemIdentity.of(item), proved, target.orElseThrow(),
                    "mekanism-bin-10.7.19.85", EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
            ActionRecordBatch.collect(rows -> {
                if (commandTainted()) {
                    gap("command entered before the row was written");
                    return false;
                }
                return EventTrailManager.getInstance().tryLogAll(rows);
            }, batch -> batch.addAll(InventoryTransactionNormalizer.toAuditRecords(
                    evidence, EventTrailManager.getInstance().canAcceptAuditWrite())));
        }
    }
}
