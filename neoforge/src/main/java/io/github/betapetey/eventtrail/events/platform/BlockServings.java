package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions.Refusal;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions.ScopeEvidence;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One right click that takes a serving from a block that shows how many it has left: a Farmer's Delight feast with a
 * bowl, a pie or a cake cut with a knife. "took 1 plate of roast chicken" at the block. Such a block has no block entity
 * and never says which item it gives; its state only counts ({@code servings} or {@code bites}). So the row needs both:
 * that count changed in the click (or the block went with its last serving), and exactly one kind of item reached the
 * clicking player in it: in the inventory, at the feet for lack of room, deleted by the game in a full creative
 * inventory, or, for a slice, fallen in the block's own cell. A script can hand over the same item in the same click,
 * so a serving's row always carries the {@link UnverifiedMoves} mark.
 *
 * <p>One item of the clicking hand may be used up with it and is no put, as at a Cooking Pot (a bowl); so is a knife's
 * wear. A bite eaten on the spot gives no item and no row, whatever came with it: the food bar tells, or, when it was
 * full (creative), the game's own count of cake slices eaten. A mod's pie that feeds a full bar and counts nothing
 * cannot be told from a serving. The scope's own guards are {@link DirectStoreActions}'.</p>
 *
 * <p>Two blocks also take one more of what they hold from the hand: "put 1 pancake". They are known by name, since a
 * creative hand loses nothing and a count alone does not say what was set on.</p>
 */
final class BlockServings {
    private static final String BITES = "bites";
    private static final Set<String> COUNTS = Set.of("servings", BITES);
    /** Rustic Delight: up to twelve pancakes, counted 0 to 5 for six down to one, and 6 to 11 for seven to twelve. */
    private static final String PANCAKES = "com.phantomwing.rusticdelight.block.custom.PancakeBlock";
    /** My Nether's Delight: only its own cake item, set on an uncut cake, makes {@code second_cake} true. */
    private static final String MAGMA_CAKE = "com.soytutta.mynethersdelight.common.block.feasts.MagmaCakeBlock";

    static final class Watch {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos position;
        final BlockState before;
        final IntegerProperty count;
        final GameType mode;
        final InteractionHand hand;
        final ItemStack held;
        final Map<InventoryItemIdentity, Long> inventory;
        final AuditBlockLocations.Frame location;
        final CreativeSkips.Watch creative;
        final int food;
        final float saturation;
        final int slicesEaten;
        final long commands = CommandEntryCount.count();
        final long modCommands = CommandEntryCount.modCommands();
        final long when = System.currentTimeMillis();
        /** What the game let fall for the player, what fell in the block's own cell, and how many items fell elsewhere. */
        private final List<ItemStack> handed = new ArrayList<>();
        private final List<ItemStack> inCell = new ArrayList<>();
        private int elsewhere;
        /** One item of the clicking hand was used up. */
        private boolean usedOne;

        private Watch(ServerPlayer player, ServerLevel level, BlockPos position, BlockState before,
                      IntegerProperty count, InteractionHand hand, AuditBlockLocations.Frame location)
                throws DirectStoreSources.Unreadable {
            this.player = player;
            this.level = level;
            this.position = position;
            this.before = before;
            this.count = count;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.hand = hand;
            this.held = player.getItemInHand(hand).copy();
            this.inventory = DirectStoreActions.playerTotals(player.getInventory());
            this.location = location;
            this.food = player.getFoodData().getFoodLevel();
            this.saturation = player.getFoodData().getSaturationLevel();
            this.slicesEaten = slicesEaten();
            this.creative = mode == GameType.CREATIVE ? CreativeSkips.open(player) : null;
        }

        void itemJoined(ItemEntity item) {
            ItemStack stack = item.getItem().copy();
            if (DirectStoreActions.fallsFrom(item.getX(), item.getY(), item.getZ(), player.getX(), player.getY(),
                    player.getEyeY(), player.getZ()) && DirectStoreActions.gameGivesPlayer()) handed.add(stack);
            else if (BlockPos.containing(item.getX(), item.getY(), item.getZ()).equals(position)) inCell.add(stack);
            else elsewhere++;
        }

        /** The block is another one now: it went with its last serving, or left its plate. */
        boolean gone() {
            return !level.getBlockState(position).is(before.getBlock());
        }

        private boolean commandRan() {
            return CommandPresence.inCommand() || commands != CommandEntryCount.count()
                    || modCommands != CommandEntryCount.modCommands();
        }

        /** How many servings left the block, as far as its count says; its last one when the block went. */
        private int counted(boolean gone) {
            return gone ? 1 : Math.abs(level.getBlockState(position).getValue(count) - before.getValue(count));
        }

        /** A serving left the block in this click, so what the player gained is this rule's, not a pickup. */
        boolean served() {
            return counted(gone()) > 0;
        }

        /** The click set one more of the held item on the block. */
        private boolean setOn() throws ReflectiveOperationException {
            BlockState now = level.getBlockState(position);
            if (held.isEmpty() || !now.is(before.getBlock())) return false;
            Class<?> type = before.getBlock().getClass();
            if (type.getName().equals(MAGMA_CAKE)) return !secondCake(before) && secondCake(now);
            return type.getName().equals(PANCAKES) && pancakes(now) == pancakes(before) + 1
                    && held.is(((ItemStack) type.getMethod("getServingItem").invoke(before.getBlock())).getItem());
        }

        private int pancakes(BlockState state) {
            int servings = state.getValue(count);
            return servings < 6 ? 6 - servings : servings + 1;
        }

        private static boolean secondCake(BlockState state) {
            return state.getProperties().stream().anyMatch(property -> property instanceof BooleanProperty second
                    && property.getName().equals("second_cake") && state.getValue(second));
        }

        private boolean ate() {
            return player.getFoodData().getFoodLevel() > food || player.getFoodData().getSaturationLevel() > saturation
                    || slicesEaten() > slicesEaten;
        }

        /** The game counts each bite of a cake, also one that fills nothing; a slice cut off is not counted. */
        private int slicesEaten() {
            return player.getStats().getValue(Stats.CUSTOM, Stats.EAT_CAKE_SLICE);
        }

        /** A block that counts bites is cut up at the first or the last of them (some count down). */
        private boolean lastSlice() {
            int bites = before.getValue(count);
            var values = count.getPossibleValues();
            return count.getName().equals(BITES) && (values.stream().noneMatch(value -> value > bites)
                    || values.stream().noneMatch(value -> value < bites));
        }

        /** What the player gained and lost, without the one held item the click used up; null when it cannot be read. */
        private Map<InventoryItemIdentity, Long> moved() throws DirectStoreSources.Unreadable {
            Map<InventoryItemIdentity, Long> now = DirectStoreActions.playerTotals(player.getInventory());
            if (creative != null) now = CreativeSkips.apply(now, creative.changes());
            now = new HashMap<>(now);
            for (ItemStack stack : handed) now.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
            Map<InventoryItemIdentity, Long> moved = CreativeStoreMoves.changes(inventory, now);
            if (moved == null || held.isEmpty()) return moved;
            InventoryItemIdentity was = InventoryItemIdentity.of(held);
            ItemStack holds = player.getItemInHand(hand);
            if (held.isDamageableItem() && holds.is(held.getItem())
                    && moved.getOrDefault(was, 0L) == -1 && moved.getOrDefault(InventoryItemIdentity.of(holds), 0L) == 1) {
                moved.remove(InventoryItemIdentity.of(holds));
            }
            usedOne = moved.remove(was, -1L);
            return moved;
        }
    }

    private BlockServings() {
    }

    /** Null when the clicked block counts no servings, or the player is in neither survival nor creative. */
    static Watch begin(ServerPlayer player, BlockPos clicked, InteractionHand hand) throws DirectStoreSources.Unreadable {
        ServerLevel level = player.serverLevel();
        if (!level.hasChunkAt(clicked)) return null;
        BlockState state = level.getBlockState(clicked);
        IntegerProperty count = count(state);
        if (count == null || state.hasBlockEntity()
                || !CreativeStoreMoves.admitsMode(player.gameMode.getGameModeForPlayer())) return null;
        var location = AuditBlockLocations.capture(level, clicked);
        return location.isEmpty() ? null
                : new Watch(player, level, clicked.immutable(), state, count, hand, location.get());
    }

    private static IntegerProperty count(BlockState state) {
        for (Property<?> property : state.getProperties()) {
            if (property instanceof IntegerProperty count && COUNTS.contains(property.getName())) return count;
        }
        return null;
    }

    /** {@code seen}: what the scope saw, without its own row of the block that went with the last serving. */
    static void finish(Watch watch, ScopeEvidence seen)
            throws DirectStoreSources.Unreadable, ReflectiveOperationException {
        if (watch.setOn()) {
            settle(watch, put(watch, seen));
            return;
        }
        boolean gone = watch.gone();
        if (watch.counted(gone) <= (watch.ate() ? 1 : 0)) return;
        Map<InventoryItemIdentity, Long> moved = watch.moved();
        if (moved == null) {
            settle(watch, Refusal.UNBALANCED);
            return;
        }
        boolean fell = moved.isEmpty() && watch.inCell.size() == 1 && (!gone || watch.lastSlice());
        if (fell) {
            ItemStack slice = watch.inCell.getFirst();
            moved = Map.of(InventoryItemIdentity.of(slice), (long) slice.getCount());
        }
        // A block that breaks lets its own drops fall; those are the break's.
        boolean strays = watch.elsewhere > 0 || !fell && !gone && !watch.inCell.isEmpty();
        if (moved.isEmpty() && (gone || !strays)) return;
        settle(watch, take(watch, seen, moved, gone, strays));
    }

    /** A move in a click a command also ran in, or beside a drop that is not the serving: one gap, no row. */
    private static void settle(Watch watch, Refusal refusal) {
        DirectStoreActions.count(refusal);
        if (refusal == Refusal.FOREIGN_ACTION && watch.commandRan() || refusal == Refusal.ITEM_DROPPED) {
            UniversalContainerTracker.reportUnattributableAction(null, "Block serving with an unproven move");
        }
    }

    private static Refusal put(Watch watch, ScopeEvidence seen) throws DirectStoreSources.Unreadable {
        Map<InventoryItemIdentity, Long> moved = watch.moved();
        // A creative hand keeps its stack, as at every other store.
        if (moved == null || !moved.isEmpty() || !watch.usedOne && watch.mode != GameType.CREATIVE) {
            return Refusal.UNBALANCED;
        }
        if (watch.commandRan()) return Refusal.FOREIGN_ACTION;
        if (watch.elsewhere > 0 || !watch.inCell.isEmpty()) return Refusal.ITEM_DROPPED;
        return write(watch, seen, new Transfer(TransactionDirection.DEPOSIT, InventoryItemIdentity.of(watch.held), 1));
    }

    private static Refusal take(Watch watch, ScopeEvidence seen, Map<InventoryItemIdentity, Long> moved, boolean gone,
                                boolean strays) {
        if (moved.size() > 1 || moved.values().stream().anyMatch(change -> change < 0)) return Refusal.UNBALANCED;
        if (watch.commandRan()) return Refusal.FOREIGN_ACTION;
        if (strays) return Refusal.ITEM_DROPPED;
        InventoryItemIdentity item = moved.keySet().iterator().next();
        // A dish laid on the block gives its empty bowl or bottle back: that came from the hand, not from the block.
        if (leftoverOf(watch.held, item)) return Refusal.UNBALANCED;
        // The whole block picked up is no serving: the scope's own rows have it.
        if (gone && item.stackWithCount(1).is(watch.before.getBlock().asItem())) return Refusal.NO_CHANGE;
        if (RestockSwitch.mayHaveFilled(watch.player, watch.held, held -> item.stackWithCount(1).is(held))) {
            UniversalContainerTracker.reportUnattributableAction(null, "Block serving in a click with Restock on");
            return Refusal.UNBALANCED;
        }
        return write(watch, seen, new Transfer(TransactionDirection.WITHDRAWAL, item, moved.get(item)));
    }

    /** {@code item} is what {@code held} leaves behind: its crafting remainder, or what its food turns into when eaten. */
    private static boolean leftoverOf(ItemStack held, InventoryItemIdentity item) {
        if (held.isEmpty()) return false;
        ItemStack gained = item.stackWithCount(1);
        if (held.hasCraftingRemainingItem() && gained.is(held.getCraftingRemainingItem().getItem())) return true;
        FoodProperties food = held.getFoodProperties(null);
        return food != null && food.usingConvertsTo().filter(left -> gained.is(left.getItem())).isPresent();
    }

    /**
     * One move, when nothing else happened in the click. What fell in it is accounted for already. A put names the block's
     * own item and is proven; the block never says what it gives, so a take is marked.
     */
    private static Refusal write(Watch watch, ScopeEvidence seen, Transfer move) {
        Refusal scope = DirectStoreActions.scopeGuards(false, new ScopeEvidence(seen.foreign(), false, seen.itemRows(),
                seen.blockRows(), seen.bridgeOwned(), seen.otherBlockChange()));
        if (scope != null) return scope;
        var actor = CreativeStoreMoves.actor(watch.player, false);
        if (!actor.admitted() || actor.mode() != watch.mode) return Refusal.PLAYER_CHANGED;
        AuditLocation at = watch.location.currentLocation().orElse(null);
        if (at == null) return Refusal.NO_LOCATION;
        if (!ContainerTransactionRecordingPolicy.enabled(move.direction())) return Refusal.POLICY;
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        String dimension = at.dimensionId().toString();
        BlockPos cell = at.position();
        ContainerTarget where = ContainerTarget.block(dimension, cell,
                DisplayNameResolver.blockDisplayName(watch.before.getBlock()), BackingContextKind.WORLD_BLOCK,
                dimension + "|" + cell.getX() + "," + cell.getY() + "," + cell.getZ());
        boolean serving = move.direction() == TransactionDirection.WITHDRAWAL;
        String name = watch.player.getGameProfile().getName();
        long session = DirectStoreActions.NEXT_SESSION.incrementAndGet();
        var rows = serving
                ? UnverifiedMoves.rows(watch.when, watch.player.getUUID(), name, session, List.of(move), where,
                        ContainerTransactionRecordingPolicy::enabled)
                : DirectStoreActions.rows(watch.when, watch.player.getUUID(), name, session, List.of(move), where,
                        ContainerTransactionRecordingPolicy::enabled);
        return ActionRecordBatch.collect(manager::tryLogAll, batch -> rows.forEach(row -> batch.addAll(
                InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()))))
                ? serving ? Refusal.RECORDED_UNVERIFIED : Refusal.RECORDED : Refusal.FAILED;
    }
}
