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
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One right click that puts a plant into a flower pot or takes it out: "put 1 poppy", "took 1 poppy" at the pot. The
 * pot has no block entity; which plant it holds is which block it is, so the clicked block before and after is the
 * store. Only pots whose two use methods are vanilla's own are watched: those give the plant to the clicking player
 * (inventory, else dropped from the player, else deleted for a creative player) and use up one of the held stack.
 *
 * <p>FramedBlocks' flower pot is watched the same way. It keeps its plant as a Block in its block entity, and it gives a
 * creative player nothing when they already have that plant (its Utils.giveToPlayer), so such a take is proven too.</p>
 *
 * <p>A row needs the pot's own use to begin for this player with the pot as the click found it, one plant in or out,
 * and the player's exact inventory change for it. The scope's own guards are {@link DirectStoreActions}'.</p>
 */
final class FlowerPotMoves {
    private static final Set<String> USES = Set.of("useItemOn", "useWithoutItem");
    private static final String FRAMED_POT = "xfacthd.framedblocks.common.block.interactive.FramedFlowerPotBlock";
    private static final String FRAMED_HOLDER =
            "xfacthd.framedblocks.common.blockentity.special.FramedFlowerPotBlockEntity";

    static final class Watch {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos position;
        final BlockState before;
        /** The plant in the pot at the click's start (air: none), and the framed pot's block entity (vanilla: null). */
        final Block plant;
        final BlockEntity holder;
        final GameType mode;
        final ItemStack held;
        final Map<InventoryItemIdentity, Long> inventory;
        final AuditBlockLocations.Frame location;
        final long commands = CommandEntryCount.count();
        final long modCommands = CommandEntryCount.modCommands();
        final long when = System.currentTimeMillis();
        /** The pot's own use began for this player, with the pot as the click found it. */
        private boolean used;
        private int drops;
        /** The plant that fell from the player, for lack of room. */
        private ItemStack dropped = ItemStack.EMPTY;

        private Watch(ServerPlayer player, ServerLevel level, BlockPos position, BlockState before, Block plant,
                      ItemStack held, AuditBlockLocations.Frame location) throws DirectStoreSources.Unreadable {
            this.player = player;
            this.level = level;
            this.position = position;
            this.before = before;
            this.plant = plant;
            this.holder = level.getBlockEntity(position);
            this.mode = player.gameMode.getGameModeForPlayer();
            this.held = held.copy();
            this.inventory = DirectStoreActions.playerTotals(player.getInventory());
            this.location = location;
        }

        void enterUse(Player actor) throws ReflectiveOperationException {
            used = actor == player && level.getBlockState(position) == before && plantAt(level, position) == plant;
        }

        void itemJoined(ItemEntity item) {
            drops++;
            if (item.getX() == player.getX() && item.getZ() == player.getZ()
                    && item.getY() >= player.getY() && item.getY() <= player.getEyeY()) dropped = item.getItem().copy();
        }
    }

    private FlowerPotMoves() {
    }

    /** Null when the clicked block is no such pot, or the player is in neither survival nor creative. */
    static Watch begin(ServerPlayer player, BlockPos clicked, InteractionHand hand)
            throws DirectStoreSources.Unreadable, ReflectiveOperationException {
        ServerLevel level = player.serverLevel();
        if (!level.hasChunkAt(clicked)) return null;
        BlockState state = level.getBlockState(clicked);
        Block plant = plantAt(level, clicked);
        if (plant == null || state.getBlock() instanceof FlowerPotBlock && (state.hasBlockEntity()
                || !DirectStoreSources.readsUnchanged(state.getBlock().getClass(), FlowerPotBlock.class, USES))
                || !CreativeStoreMoves.admitsMode(player.gameMode.getGameModeForPlayer())) return null;
        var location = AuditBlockLocations.capture(level, clicked);
        return location.isEmpty() ? null : new Watch(player, level, clicked.immutable(), state, plant,
                player.getItemInHand(hand), location.get());
    }

    /** The plant the pot at {@code position} holds: air in an empty pot, null when no pot this class knows is there. */
    private static Block plantAt(ServerLevel level, BlockPos position) throws ReflectiveOperationException {
        Block block = level.getBlockState(position).getBlock();
        if (block instanceof FlowerPotBlock pot) return pot.getPotted();
        if (!block.getClass().getName().equals(FRAMED_POT)) return null;
        BlockEntity holder = level.getBlockEntity(position);
        return holder == null || !holder.getClass().getName().equals(FRAMED_HOLDER) ? null
                : (Block) holder.getClass().getMethod("getFlowerBlock").invoke(holder);
    }

    static void finish(Watch watch, ScopeEvidence seen)
            throws DirectStoreSources.Unreadable, ReflectiveOperationException {
        Block now = plantAt(watch.level, watch.position);
        if (now == watch.plant) return;
        Refusal refusal = record(watch, seen, now);
        DirectStoreActions.count(refusal);
        // The plant moved in a click a command also ran in, or beside a drop that is not the plant: one gap, no row.
        if (refusal == Refusal.FOREIGN_ACTION && commandRan(watch) || refusal == Refusal.ITEM_DROPPED) {
            UniversalContainerTracker.reportUnattributableAction(null, "Flower pot plant with an unproven move");
        }
    }

    private static boolean commandRan(Watch watch) {
        return CommandPresence.inCommand() || watch.commands != CommandEntryCount.count()
                || watch.modCommands != CommandEntryCount.modCommands();
    }

    private static Refusal record(Watch watch, ScopeEvidence seen, Block now) throws DirectStoreSources.Unreadable {
        if (now == null || !watch.used || watch.level.getBlockEntity(watch.position) != watch.holder) {
            return Refusal.BLOCK_CHANGED;
        }
        boolean put = watch.plant.asItem() == Items.AIR;
        Item plant = (put ? now : watch.plant).asItem();
        if (plant == Items.AIR || (put ? !watch.held.is(plant) : now.asItem() != Items.AIR)) return Refusal.UNPROVEN_STORE;
        if (commandRan(watch)) return Refusal.FOREIGN_ACTION;

        // The hand's own stack went in, whatever its name; the pot gives back a plain plant.
        ItemStack moved = put ? watch.held.copyWithCount(1) : new ItemStack(plant);
        boolean fell = !put && watch.drops == 1 && ItemStack.matches(moved, watch.dropped);
        Refusal scope = DirectStoreActions.scopeGuards(false, new ScopeEvidence(seen.foreign(), seen.dropped() && !fell,
                seen.itemRows(), seen.blockRows(), seen.bridgeOwned(), seen.otherBlockChange()));
        if (scope != null) return scope;
        var actor = CreativeStoreMoves.actor(watch.player, false);
        if (!actor.admitted() || actor.mode() != watch.mode) return Refusal.PLAYER_CHANGED;

        InventoryItemIdentity item = InventoryItemIdentity.of(moved);
        Map<InventoryItemIdentity, Long> stored = Map.of(item, 1L);
        Map<InventoryItemIdentity, Long> potBefore = put ? Map.of() : stored;
        Map<InventoryItemIdentity, Long> potAfter = put ? stored : Map.of();
        Map<InventoryItemIdentity, Long> inventory = DirectStoreActions.playerTotals(watch.player.getInventory());
        if (fell) inventory.merge(item, 1L, Long::sum);
        List<Transfer> transfers = DirectStoreActions.balance(potBefore, watch.inventory, potAfter, inventory);
        if (transfers == null) {
            var proof = CreativeStoreMoves.prove(actor, watch.held, potBefore, potAfter, watch.inventory, inventory,
                    lost -> !CreativeStoreMoves.hasRoomFor(watch.player.getInventory(), lost)
                            || watch.holder != null && watch.inventory.containsKey(lost));
            if (!proof.proven()) return Refusal.UNBALANCED;
            transfers = List.of(proof.transfer());
        }
        return write(watch, transfers, (put ? watch.before : watch.level.getBlockState(watch.position)).getBlock());
    }

    private static Refusal write(Watch watch, List<Transfer> transfers, Block emptyPot) {
        AuditLocation at = watch.location.currentLocation().orElse(null);
        if (at == null) return Refusal.NO_LOCATION;
        if (!DirectStoreActions.anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) return Refusal.POLICY;
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        String dimension = at.dimensionId().toString();
        BlockPos cell = at.position();
        ContainerTarget where = ContainerTarget.block(dimension, cell, DisplayNameResolver.blockDisplayName(emptyPot),
                BackingContextKind.WORLD_BLOCK, dimension + "|" + cell.getX() + "," + cell.getY() + "," + cell.getZ());
        var rows = DirectStoreActions.rows(watch.when, watch.player.getUUID(), watch.player.getGameProfile().getName(),
                DirectStoreActions.NEXT_SESSION.incrementAndGet(), transfers, where,
                ContainerTransactionRecordingPolicy::enabled);
        return ActionRecordBatch.collect(manager::tryLogAll, batch -> rows.forEach(row -> batch.addAll(
                InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()))))
                ? Refusal.RECORDED : Refusal.FAILED;
    }
}
