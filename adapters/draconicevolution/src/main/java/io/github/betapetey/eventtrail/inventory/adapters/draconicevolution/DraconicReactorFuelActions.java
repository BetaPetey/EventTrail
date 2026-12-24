package io.github.betapetey.eventtrail.inventory.adapters.draconicevolution;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.access.neoforge.NeoForgeContainerAccessAuditBridge;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Draconic Evolution 3.1.4.633: fuel and chaos shards a player puts into the reactor's screen or takes out of it.
 *
 * <p>The core stores no items. It keeps two numbers, and the screen's six cells show them as items. A click on a cell
 * changes one number by the whole value of the items that leave or reach the cursor, so the two readings around that one
 * click must differ by exactly that value, to the last bit. What the reaction burns changes them only in the reactor's own
 * tick; a change of that kind between the readings fits no whole item, and the click gives a gap instead of a row.</p>
 */
public final class DraconicReactorFuelActions {
    private static final String CELL = "com.brandon3055.draconicevolution.inventory.ReactorMenu$SlotReactor";
    private static final AdapterKey KEY = AdapterKey.DRACONIC_REACTOR_FUEL;
    private static final AtomicLong NEXT_ACTION = new AtomicLong();

    private DraconicReactorFuelActions() {
    }

    private record Fuel(double fresh, double used) {
    }

    private record Move(TransactionDirection direction, ItemStack item, int count) {
    }

    /** One click in the reactor's screen, around the mod's own handling of it. */
    public static void observe(AbstractContainerMenu menu, int slot, Player clicker,
                               HookGuard.Original<Void> original) throws ReflectiveOperationException {
        if (slot < 0 || slot >= menu.slots.size() || !CELL.equals(menu.slots.get(slot).getClass().getName())
                || !(clicker instanceof ServerPlayer player) || !(player.level() instanceof ServerLevel level)
                || player.containerMenu != menu || !EventTrailEventHandler.isAdmittedPlayer(player)
                || !EventTrailManager.getInstance().admitCapture()) {
            original.call();
            return;
        }
        BlockEntity core = core(menu);
        Fuel before = fuel(core);
        ItemStack cursor = menu.getCarried().copy();
        boolean command = CommandPresence.inCommand();
        long commands = CommandEntryCount.count();
        long when = System.currentTimeMillis();

        original.call();

        Fuel after = fuel(core);
        ItemStack left = menu.getCarried();
        if (before.equals(after) && ItemStack.matches(cursor, left)) return;
        Move move = command || CommandPresence.inCommand() || commands != CommandEntryCount.count()
                || player.containerMenu != menu || core.isRemoved() || level.getBlockEntity(core.getBlockPos()) != core
                ? null : move(menu.getClass(), before, after, cursor, left);
        if (move == null) {
            RecordingGaps.drop(KEY, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "Reactor fuel click");
        } else if (ContainerTransactionRecordingPolicy.enabled(move.direction())) {
            BlockPos place = visited(player, menu, level, core);
            if (place == null || !inItsOwnCell(level, core)) {
                RecordingGaps.drop(KEY, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "Reactor fuel, block not in its own cell");
                return;
            }
            record(player, level, place, move, when);
        }
    }

    /** What the click moved, or null when the cursor and the two numbers do not say the same thing. */
    private static Move move(Class<?> menu, Fuel before, Fuel after, ItemStack cursor, ItemStack left)
            throws ReflectiveOperationException {
        boolean put = !cursor.isEmpty();
        int count = put ? cursor.getCount() - left.getCount() : left.getCount();
        if (put && !left.isEmpty() && !ItemStack.isSameItemSameComponents(cursor, left)) return null;
        ItemStack moved = (put ? cursor : left).copyWithCount(count);
        int fresh = value(menu, "getFuelValue", moved);
        int used = value(menu, "getChaosValue", moved);
        if (fresh + used == 0) return null; // No fuel, or no item at all: no amount to compare.
        int sign = put ? 1 : -1;
        return after.fresh() == before.fresh() + sign * fresh && after.used() == before.used() + sign * used
                ? new Move(put ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL, moved.copyWithCount(1), count)
                : null;
    }

    /** The mod's own value of a whole stack: 1296, 144 or 16 for each item, or 0. */
    private static int value(Class<?> menu, String name, ItemStack stack) throws ReflectiveOperationException {
        Method method = menu.getDeclaredMethod(name, ItemStack.class);
        method.setAccessible(true);
        return (int) method.invoke(null, stack);
    }

    private static BlockEntity core(AbstractContainerMenu menu) throws ReflectiveOperationException {
        return (BlockEntity) menu.getClass().getField("tile").get(menu);
    }

    private static Fuel fuel(BlockEntity core) throws ReflectiveOperationException {
        return new Fuel(number(core, "reactableFuel"), number(core, "convertedFuel"));
    }

    private static double number(BlockEntity core, String name) throws ReflectiveOperationException {
        Object managed = core.getClass().getField(name).get(core);
        return (double) managed.getClass().getMethod("get").invoke(managed);
    }

    /**
     * Where the player's visit is on record: the stabilizer or injector clicked to open this very screen, while that visit
     * is open and its block still stands. Without one, the core, which holds the fuel. Null when another block than the
     * one clicked is there: a visit on a ship is on record where the ship flies, not in the cell the block is kept in.
     */
    private static BlockPos visited(ServerPlayer player, AbstractContainerMenu menu, ServerLevel level, BlockEntity core) {
        String dimension = level.dimension().location().toString();
        var visit = NeoForgeContainerAccessAuditBridge.openTarget(player, menu)
                .filter(target -> dimension.equals(target.dimensionId())).orElse(null);
        if (visit == null) return core.getBlockPos();
        Block found = level.getBlockState(visit.position()).getBlock();
        return visit.technicalTargetId().equals(BuiltInRegistries.BLOCK.getKey(found).toString()) ? visit.position() : null;
    }

    /** Whether the core's place in the log is the cell it is kept in. On a ship it is not, and neither is any part's. */
    private static boolean inItsOwnCell(ServerLevel level, BlockEntity core) {
        return AuditBlockLocations.capture(level, core.getBlockPos()).flatMap(AuditBlockLocations.Frame::currentLocation)
                .filter(location -> location.position().equals(core.getBlockPos())
                        && location.dimensionId().equals(level.dimension().location())).isPresent();
    }

    private static void record(ServerPlayer player, ServerLevel level, BlockPos place, Move move, long when) {
        Block block = level.getBlockState(place).getBlock();
        var location = AuditBlockLocations.capture(level, place).flatMap(AuditBlockLocations.Frame::currentLocation)
                .orElse(null);
        if (location == null) {
            RecordingGaps.drop(KEY, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "Reactor fuel place");
            return;
        }
        BlockPos pos = location.position();
        String dimension = location.dimensionId().toString();
        var target = ContainerTarget.block(dimension, pos, DisplayNameResolver.blockDisplayName(block),
                BackingContextKind.WORLD_BLOCK, dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|"
                        + BuiltInRegistries.BLOCK.getKey(block));
        var evidence = new InventoryTransactionEvidence(when, player.getUUID(), player.getGameProfile().getName(), false,
                NEXT_ACTION.incrementAndGet(), 1L, move.direction(), InventoryItemIdentity.of(move.item()), move.count(),
                target, "draconic-reactor-fuel", EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
        var manager = EventTrailManager.getInstance();
        if (!ActionRecordBatch.collect(manager::tryLogAll, batch -> batch.addAll(
                InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite())))) {
            AdapterFailSafe.report(KEY, "bridge:DraconicReactorFuelActions.record",
                    new IllegalStateException("Reactor fuel batch was refused"));
        }
    }
}
