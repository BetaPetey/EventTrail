package io.github.betapetey.eventtrail.inventory.adapters.waystones;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Records committed direct custody at the named Waystones Warp Plate. */
public final class WaystonesWarpPlateActions {
    private static final String PLATE = "net.blay09.mods.waystones.block.WarpPlateBlock";
    private static final String TILE = "net.blay09.mods.waystones.block.entity.WarpPlateBlockEntity";
    private static final String BACKING = "net.blay09.mods.waystones.block.entity.WaystoneBlockEntityBase$1";
    private static final String PROVIDER = "waystones-warp-plate";
    private static final int SHARD = 0;
    private static final int SLOTS = 5;
    private static final ThreadLocal<Click> ACTIVE = new ThreadLocal<>();
    private static final AtomicLong NEXT_ACTION = new AtomicLong();

    private WaystonesWarpPlateActions() {}

    public static Click beginPut(BlockState state, Level level, BlockPos pos, Player player,
                                 InteractionHand hand, ItemStack offered) throws ReflectiveOperationException {
        return begin(state, level, pos, player, hand, offered, TransactionDirection.DEPOSIT);
    }

    public static Click beginTake(BlockState state, Level level, BlockPos pos, Player player)
            throws ReflectiveOperationException {
        return begin(state, level, pos, player, InteractionHand.MAIN_HAND, ItemStack.EMPTY,
                TransactionDirection.WITHDRAWAL);
    }

    private static Click begin(BlockState state, Level level, BlockPos pos, Player player, InteractionHand hand,
                               ItemStack offered, TransactionDirection direction) throws ReflectiveOperationException {
        Click active = ACTIVE.get();
        if (active != null) {
            active.valid = false;
            return null;
        }
        if (!(level instanceof ServerLevel server) || !(player instanceof ServerPlayer actor)
                || pos == null || hand == null || state == null || !PLATE.equals(state.getBlock().getClass().getName())
                || !server.hasChunkAt(pos) || server.getBlockState(pos) != state
                || PlayerActionScopes.useOnPlayerAt(server, pos) == null) return null;

        // This named bridge owns these clicks, including cases it refuses. Generic totals cannot prove them.
        DirectStoreClaims.claimForAction(server, pos);
        if (actor != PlayerActionScopes.useOnPlayerAt(server, pos) || !EventTrailManager.getInstance().admitCapture()
                || !ContainerTransactionRecordingPolicy.enabled(direction)) return null;
        var tile = server.getBlockEntity(pos);
        if (tile == null || tile.isRemoved() || tile.getLevel() != level || !pos.equals(tile.getBlockPos())
                || !TILE.equals(tile.getClass().getName())) return null;
        var backing = readBacking(tile);
        if (backing == null) return null;
        var frame = AuditBlockLocations.capture(server, pos).orElse(null);
        if (frame == null || !frame.isCurrent()) return null;

        ItemStack handStack = actor.getItemInHand(hand);
        var inventory = actor.getInventory();
        GameType mode = actor.gameMode.getGameModeForPlayer();
        if ((mode != GameType.SURVIVAL && mode != GameType.CREATIVE)
                || actor.getAbilities().instabuild != (mode == GameType.CREATIVE)) return null;
        boolean deposit = direction == TransactionDirection.DEPOSIT;
        ItemStack stored = backing.getItem(SHARD);
        if (deposit ? offered != handStack || offered.isEmpty() || !stored.isEmpty()
                : !actor.isShiftKeyDown() || !handStack.isEmpty() || stored.isEmpty()) return null;
        int handSlot = hand == InteractionHand.MAIN_HAND ? inventory.selected : Inventory.SLOT_OFFHAND;
        ItemStack moved = deposit ? offered.copyWithCount(1) : stored.copy();
        ItemStack afterHand = deposit && mode == GameType.SURVIVAL
                ? handStack.copyWithCount(handStack.getCount() - 1) : handStack.copy();
        Click click = new Click(server, pos.immutable(), state.getBlock(), tile, backing, frame, actor, mode, handSlot,
                handStack, afterHand, moved, direction);
        ACTIVE.set(click);
        return click;
    }

    private static Container readBacking(BlockEntity tile) throws ReflectiveOperationException {
        var accessor = tile.getClass().getMethod("getContainer");
        if (accessor.getReturnType() != Container.class || Modifier.isStatic(accessor.getModifiers())) return null;
        if (!(accessor.invoke(tile) instanceof Container container)
                || !BACKING.equals(container.getClass().getName()) || container.getContainerSize() != SLOTS) return null;
        var owner = container.getClass().getDeclaredField("this$0");
        if (owner.getType() != tile.getClass().getSuperclass() || !owner.trySetAccessible()
                || owner.get(container) != tile) return null;
        return container;
    }

    /** Both native branches split one just before writing the shard cell. Creative splits a copy of the used hand. */
    public static ItemStack nativeSplit(ItemStack source, int amount, Supplier<ItemStack> original)
            throws ReflectiveOperationException {
        Click click = ACTIVE.get();
        if (click == null || click.direction != TransactionDirection.DEPOSIT) return original.get();
        click.commandTainted |= CommandPresence.inCommand();
        boolean expectedSource = click.mode == GameType.CREATIVE ? source != click.handStack : source == click.handStack;
        if (click.split != null || amount != 1 || !expectedSource
                || !ItemStack.matches(source, click.inventoryBefore.get(click.handSlot))
                || !click.sameBacking() || !click.matchesBefore()) {
            click.valid = false;
        }
        var split = original.get();
        if (!ItemStack.matches(click.moved, split) || !click.matchesInventory()) click.valid = false;
        click.split = split;
        return split;
    }

    /** Observes just the native ejection's addFreshEntity return and the actual entity it attempted to join. */
    public static boolean nativeSpawn(Level level, Entity entity, BooleanSupplier original)
            throws ReflectiveOperationException {
        Click click = ACTIVE.get();
        if (click == null || click.direction != TransactionDirection.WITHDRAWAL) return original.getAsBoolean();
        click.commandTainted |= CommandPresence.inCommand();
        if (click.spawnAttempted) click.valid = false;
        click.spawnAttempted = true;
        ItemEntity item = entity instanceof ItemEntity drop ? drop : null;
        boolean matched = click.matchesSpawn(level, item) && click.sameBacking()
                && click.matchesBefore() && click.matchesInventory();
        boolean accepted = original.getAsBoolean();
        if (accepted && matched && click.matchesSpawn(level, item)) click.spawn = item;
        return accepted;
    }

    public static void finish(Click click, boolean completed) throws ReflectiveOperationException {
        if (click == null || ACTIVE.get() != click) return;
        try {
            if (!completed || !click.sameBacking()) return;
            ItemStack after = click.backing.getItem(SHARD);
            if (click.commandTainted || CommandPresence.inCommand() || click.commandCount != CommandEntryCount.count()) {
                if (!ItemStack.matches(click.storeBefore.get(SHARD), after)) {
                    RecordingGaps.drop(
                            AdapterKey.WAYSTONES, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                            "Waystones Warp Plate transfer during command");
                }
                return;
            }
            if (!click.valid || !click.sameActor()
                    || !click.matchesInventory() || !click.matchesStoreAfter(after) || !click.matchesSpawns()) return;
            record(click);
        } finally {
            ACTIVE.remove();
        }
    }

    private static void record(Click click) {
        var location = click.frame.currentLocation().orElse(null);
        if (location == null || !ContainerTransactionRecordingPolicy.enabled(click.direction)) return;
        var manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return;
        var pos = location.position();
        String dim = location.dimensionId().toString();
        var target = ContainerTarget.block(dim, pos, AdapterKey.WAYSTONES.displayName(), BackingContextKind.WORLD_BLOCK,
                dim + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|waystones");
        var evidence = new InventoryTransactionEvidence(click.when, click.player.getUUID(),
                click.player.getGameProfile().getName(), false, NEXT_ACTION.incrementAndGet(), 1L, click.direction,
                InventoryItemIdentity.of(click.moved), click.moved.getCount(), target, PROVIDER,
                EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
        boolean accepted = ActionRecordBatch.collect(manager::tryLogAll, batch ->
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite())));
        if (!accepted) {
            AdapterFailSafe.report(AdapterKey.WAYSTONES, "bridge:WaystonesWarpPlateActions.record",
                    new IllegalStateException("Warp Plate transfer batch was refused"));
        }
    }

    private static List<ItemStack> copy(Container container) {
        List<ItemStack> stacks = new ArrayList<>(container.getContainerSize());
        for (int slot = 0; slot < container.getContainerSize(); slot++) stacks.add(container.getItem(slot).copy());
        return stacks;
    }

    public static final class Click {
        private final ServerLevel level;
        private final BlockPos pos;
        private final Block block;
        private final BlockEntity tile;
        private final Container backing;
        private final AuditBlockLocations.Frame frame;
        private final ServerPlayer player;
        private final AbstractContainerMenu menu;
        private final ItemStack cursorBefore;
        private final Inventory inventory;
        private final List<ItemStack> inventoryBefore;
        private final List<ItemStack> storeBefore;
        private final GameType mode;
        private final int selected;
        private final int handSlot;
        private final ItemStack handStack;
        private final ItemStack expectedHand;
        private final ItemStack moved;
        private final TransactionDirection direction;
        private final List<ItemEntity> itemsBefore;
        private final long when = System.currentTimeMillis();
        private boolean commandTainted = CommandPresence.inCommand();
        private final long commandCount = CommandEntryCount.count();
        private boolean valid = true;
        private ItemStack split;
        private boolean spawnAttempted;
        private ItemEntity spawn;

        private Click(ServerLevel level, BlockPos pos, Block block, BlockEntity tile, Container backing,
                      AuditBlockLocations.Frame frame, ServerPlayer player, GameType mode, int handSlot,
                      ItemStack handStack, ItemStack expectedHand, ItemStack moved, TransactionDirection direction) {
            this.level = level;
            this.pos = pos;
            this.block = block;
            this.tile = tile;
            this.backing = backing;
            this.frame = frame;
            this.player = player;
            this.menu = player.containerMenu;
            this.cursorBefore = menu.getCarried().copy();
            this.inventory = player.getInventory();
            this.inventoryBefore = copy(inventory);
            this.storeBefore = copy(backing);
            this.mode = mode;
            this.selected = inventory.selected;
            this.handSlot = handSlot;
            this.handStack = handStack;
            this.expectedHand = expectedHand;
            this.moved = moved;
            this.direction = direction;
            this.itemsBefore = List.copyOf(nearbyItems());
        }

        private List<ItemEntity> nearbyItems() {
            return level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(1), item -> !item.isRemoved());
        }

        private boolean sameBacking() throws ReflectiveOperationException {
            return level.hasChunkAt(pos) && level.getBlockState(pos).getBlock() == block
                    && level.getBlockEntity(pos) == tile && !tile.isRemoved() && tile.getLevel() == level
                    && readBacking(tile) == backing;
        }

        private boolean sameActor() {
            return player == PlayerActionScopes.useOnPlayerAt(level, pos)
                    && player.containerMenu == menu && ItemStack.matches(cursorBefore, menu.getCarried())
                    && player.getInventory() == inventory && inventory.selected == selected
                    && player.gameMode.getGameModeForPlayer() == mode
                    && player.getAbilities().instabuild == (mode == GameType.CREATIVE);
        }

        private boolean matchesBefore() {
            for (int slot = 0; slot < SLOTS; slot++) {
                if (!ItemStack.matches(storeBefore.get(slot), backing.getItem(slot))) return false;
            }
            return true;
        }

        private boolean matchesInventory() {
            for (int slot = 0; slot < inventoryBefore.size(); slot++) {
                ItemStack expected = slot == handSlot ? expectedHand : inventoryBefore.get(slot);
                if (!ItemStack.matches(expected, inventory.getItem(slot))) return false;
            }
            return true;
        }

        private boolean matchesStoreAfter(ItemStack after) {
            ItemStack expected = direction == TransactionDirection.DEPOSIT ? moved : ItemStack.EMPTY;
            if (!ItemStack.matches(expected, after)
                    || (direction == TransactionDirection.DEPOSIT && after != split)) return false;
            for (int slot = SHARD + 1; slot < SLOTS; slot++) {
                if (!ItemStack.matches(storeBefore.get(slot), backing.getItem(slot))) return false;
            }
            return true;
        }

        private boolean matchesSpawn(Level spawnLevel, ItemEntity item) {
            return spawnLevel == level && item != null && item.level() == level && pos.equals(item.blockPosition())
                    && !item.isRemoved() && ItemStack.matches(moved, item.getItem());
        }

        private boolean matchesSpawns() {
            List<ItemEntity> added = new ArrayList<>(nearbyItems());
            added.removeAll(itemsBefore);
            return direction == TransactionDirection.DEPOSIT ? added.isEmpty()
                    : added.size() == 1 && added.getFirst() == spawn && matchesSpawn(level, spawn);
        }
    }
}
