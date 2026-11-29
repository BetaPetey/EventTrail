package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Snapshot;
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
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * GF-DIRECTSTORE, part A: one right click (or the start of a left click) of a survival player on a block entity that
 * moves items between their inventory and one plain item store of that block entity, with no menu, writes its deposit
 * and withdrawal rows (ML-4). It runs inside the GF-SCOPE use-on and start-destroy scopes: {@link #begin} reads the
 * stores when the scope opens, {@link #finish} reads them again when it closes, after the game's call.
 *
 * <p>Rows only when every guard passes, in this order; any other case writes nothing (when in doubt, no row). At
 * begin: survival only; the clicked block entity is loaded and present; no live claim at its position (an exact
 * bridge or adapter owns it, Owner Q523); no loot table still to roll; no menu open; the exact 41-slot player
 * inventory; the stores, the inventory, the cursor and the location binding read. At close, from the scope: no claim
 * while the watch was open; no other player's nested action and no mod's later-tick ticket work (Advisor M1); no
 * item entity joined (spills are part E2); no container, drop or pickup row and no block row by another writer while the scope was open, and no GF-SCOPE row planned at the
 * clicked position (the observer runs first at the close); the clicked position not owned by a bridge; no block change
 * other than at the clicked position, none masked and none unchecked. From the world ({@link #worldGuards}): the same player, still survival, the same
 * inventory and menu and cursor; the same block entity object at the position, not removed, of the same Block; still
 * no loot table. Then exactly one changed store, proven (see {@link DirectStoreSources}), whose change the player's
 * inventory exactly balances (exact components, no cursor escrow); the recording policy per direction; and the
 * counted capture gate last.</p>
 *
 * <p>Never throws: every EventTrail failure is caught as a {@link Throwable}, counted and logged under its own rate
 * gate, so the game's call is never affected.</p>
 */
public final class DirectStoreActions {
    static final String PROVIDER_ID = "eventtrail.directstore";
    /** Exact player inventory size (36 main, 4 armour, 1 offhand). */
    static final int PLAYER_SLOTS = 41;

    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    private static final AtomicLong NEXT_SESSION = new AtomicLong();

    /** Why a watched action wrote no row; each is counted. */
    enum Refusal {
        /** Rows written. */
        RECORDED,
        /** No store changed (also an item consumed by the block with no store change). */
        NO_CHANGE,
        CLAIMED,
        FOREIGN_ACTION,
        ITEM_DROPPED,
        OTHER_ITEM_ROWS,
        OTHER_BLOCK_ROWS,
        BRIDGE_OWNED,
        OTHER_BLOCK_CHANGE,
        PLAYER_CHANGED,
        MENU_CHANGED,
        BLOCK_CHANGED,
        LOOT_PENDING,
        UNREADABLE,
        MANY_STORES,
        UNPROVEN_STORE,
        UNBALANCED,
        NO_LOCATION,
        POLICY,
        NOT_ADMITTED,
        FAILED
    }

    private static final Map<Refusal, LongAdder> COUNTS = new EnumMap<>(Refusal.class);

    static {
        for (Refusal refusal : Refusal.values()) COUNTS.put(refusal, new LongAdder());
    }

    /** What the scope saw while the watch was open, read at its close (its guard order is {@link #scopeGuards}). */
    record ScopeEvidence(boolean foreign, boolean dropped, boolean itemRows, boolean blockRows,
                         boolean bridgeOwned, boolean otherBlockChange) {
    }

    /**
     * The scope's evidence for the watch at {@code clicked} (pure, on the frame alone). {@code blockRowsWritten}:
     * another writer's block row was noted while the scope was open; {@code clickedRowPlanned}: the GF-SCOPE observer,
     * run first at the close, planned a row at the clicked position (fix round 1, MINOR-3). Either gives
     * OTHER_BLOCK_ROWS. GF-SCOPE-TICKET (Advisor M1): a mod's later-tick ticket work run inside the scope at any time
     * (sticky, even when it wrote nothing; its writes are counted apart from a nested player's) is foreign too, so it
     * gives FOREIGN_ACTION.
     */
    static ScopeEvidence scopeEvidence(PlayerActionScopeFrame frame, PlayerActionScopeFrame.Key clicked,
                                       boolean itemRows, boolean blockRowsWritten, boolean clickedRowPlanned) {
        boolean foreign = frame.foreignWrites() > 0 || frame.foreign() || frame.ticketWorkSeen();
        return new ScopeEvidence(foreign, frame.anyDrop(), itemRows,
                blockRowsWritten || clickedRowPlanned, frame.owns(clicked), !frame.touchedOnlyAt(clicked));
    }

    /**
     * Why begin's guards opened no watch; a refused begin reads no store. Of these only LOOT_PENDING is counted. Begin
     * also counts, after these guards pass, CLAIMED (a live claim at the position, or a watch still open on the
     * thread), UNREADABLE (a store that could not be read) and FAILED (a caught failure).
     */
    enum BeginRefusal { NOT_IN_LEVEL, NOT_SURVIVAL, NOT_LOADED, NO_BLOCK_ENTITY, LOOT_PENDING, MENU_OPEN, INVENTORY }

    /**
     * What begin's guards read, asked lazily in {@link #beginGuards}' order, so a later read is never made when an
     * earlier guard refuses (no block entity is asked for in a chunk that is not loaded, no store before the loot
     * check).
     */
    interface BeginView {
        boolean inLevel();

        GameType mode();

        boolean chunkLoaded();

        /** The block entity at the clicked position, or null. */
        Object blockEntity();

        boolean blockEntityRemoved();

        boolean lootPending();

        boolean menuIsInventoryMenu();

        /** The player inventory's exact class, or null when there is none. */
        Class<?> inventoryClass();

        int inventorySize();
    }

    /** Begin's guards in order (pure over the view); null when all pass. */
    static BeginRefusal beginGuards(BeginView view) {
        if (!view.inLevel()) return BeginRefusal.NOT_IN_LEVEL;
        if (view.mode() != GameType.SURVIVAL) return BeginRefusal.NOT_SURVIVAL;
        if (!view.chunkLoaded()) return BeginRefusal.NOT_LOADED;
        if (view.blockEntity() == null || view.blockEntityRemoved()) return BeginRefusal.NO_BLOCK_ENTITY;
        // A loot table still to roll: reading a store would roll it; never read.
        if (view.lootPending()) return BeginRefusal.LOOT_PENDING;
        if (!view.menuIsInventoryMenu()) return BeginRefusal.MENU_OPEN;
        if (view.inventoryClass() != Inventory.class || view.inventorySize() != PLAYER_SLOTS) {
            return BeginRefusal.INVENTORY;
        }
        return null;
    }

    /** What the watch saw at begin, compared by identity at its close ({@link #worldGuards}). */
    record Expected(Object level, Object inventory, Object menu, ItemStack cursor, Object blockEntity, Block block) {
    }

    /** What the world guards read at the close, asked lazily in {@link #worldGuards}' order. */
    interface WorldView {
        boolean playerRemoved();

        Object playerLevel();

        GameType mode();

        Object inventory();

        Object menu();

        /** The cursor stack of the menu open at begin. */
        ItemStack carried();

        boolean chunkLoaded();

        /** The block entity at the clicked position now, or null. */
        Object blockEntityAt();

        /** Whether the block entity seen at begin is removed. */
        boolean blockEntityRemoved();

        /** The Block at the clicked position in the level now. */
        Block levelBlock();

        /** The Block of the block entity seen at begin, as it says now. */
        Block blockEntityBlock();

        boolean lootPending();
    }

    /**
     * The world guards in order (pure over the view); null when all pass. The same player, in the same level, still
     * survival, with the same inventory object; the same menu and cursor; the chunk loaded and the very block entity
     * object seen at begin at the position (a replaced object, the Cobblemon lectern's case, refuses), not removed,
     * of the same Block in the level and in the block entity; still no loot table to roll.
     */
    static Refusal worldGuards(Expected expected, WorldView now) {
        if (now.playerRemoved() || now.playerLevel() != expected.level() || now.mode() != GameType.SURVIVAL
                || now.inventory() != expected.inventory()) return Refusal.PLAYER_CHANGED;
        if (now.menu() != expected.menu() || !ItemStack.matches(expected.cursor(), now.carried())) {
            return Refusal.MENU_CHANGED;
        }
        if (!now.chunkLoaded() || now.blockEntityAt() != expected.blockEntity() || now.blockEntityRemoved()
                || now.levelBlock() != expected.block() || now.blockEntityBlock() != expected.block()) {
            return Refusal.BLOCK_CHANGED;
        }
        if (now.lootPending()) return Refusal.LOOT_PENDING;
        return null;
    }

    /**
     * The evidence of each row (pure): one per transfer whose direction {@code enabled} records, in transfer order,
     * numbered from 1, for the proven player, at {@code where}, with the exact item and quantity. The normalizer
     * maps a DEPOSIT to CONTAINER_DEPOSIT and a WITHDRAWAL to CONTAINER_WITHDRAWAL.
     */
    static List<InventoryTransactionEvidence> rows(long when, UUID playerId, String playerName, long session,
                                                   List<PhysicalInventoryActionCorrelator.Transfer> transfers,
                                                   ContainerTarget where, Predicate<TransactionDirection> enabled) {
        List<InventoryTransactionEvidence> rows = new ArrayList<>();
        long sequence = 0;
        for (PhysicalInventoryActionCorrelator.Transfer transfer : transfers) {
            if (!enabled.test(transfer.direction())) continue;
            rows.add(new InventoryTransactionEvidence(when, playerId, playerName, false, session, ++sequence,
                    transfer.direction(), transfer.item(), transfer.quantity(), where, PROVIDER_ID,
                    EvidenceKind.ACTION_SCOPED_PHYSICAL, InventorySlotRole.STORAGE));
        }
        return List.copyOf(rows);
    }

    /** Whether {@code enabled} records any of the transfers' directions. */
    static boolean anyEnabled(List<PhysicalInventoryActionCorrelator.Transfer> transfers,
                              Predicate<TransactionDirection> enabled) {
        for (PhysicalInventoryActionCorrelator.Transfer transfer : transfers) {
            if (enabled.test(transfer.direction())) return true;
        }
        return false;
    }

    /** One watched click: everything read at begin. */
    static final class Watch {
        final DirectStoreClaims.Watch claims;
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos position;
        final BlockEntity blockEntity;
        final Block block;
        final Inventory inventory;
        final AbstractContainerMenu menu;
        final Expected expected;
        final DirectStoreSources.Layout layout;
        final List<DirectStoreSources.Reading> before;
        final Map<InventoryItemIdentity, Long> playerBefore;
        final PhysicalContainerLocationBinding location;
        final long when = System.currentTimeMillis();
        boolean ended;

        Watch(DirectStoreClaims.Watch claims, ServerPlayer player, ServerLevel level, BlockPos position,
              BlockEntity blockEntity, Block block, Inventory inventory, AbstractContainerMenu menu, ItemStack cursor,
              DirectStoreSources.Layout layout, List<DirectStoreSources.Reading> before,
              Map<InventoryItemIdentity, Long> playerBefore, PhysicalContainerLocationBinding location) {
            this.claims = claims;
            this.player = player;
            this.level = level;
            this.position = position;
            this.blockEntity = blockEntity;
            this.block = block;
            this.inventory = inventory;
            this.menu = menu;
            this.expected = new Expected(level, inventory, menu, cursor, blockEntity, block);
            this.layout = layout;
            this.before = before;
            this.playerBefore = playerBefore;
            this.location = location;
        }
    }

    /** Begin's view of the live player and level; the block entity is asked once. */
    private static final class LiveBegin implements BeginView {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos position;
        BlockEntity blockEntity;
        boolean asked;

        LiveBegin(ServerPlayer player, ServerLevel level, BlockPos position) {
            this.player = player;
            this.level = level;
            this.position = position;
        }

        @Override public boolean inLevel() { return player.level() == level; }

        @Override public GameType mode() { return player.gameMode.getGameModeForPlayer(); }

        @Override public boolean chunkLoaded() { return level.hasChunkAt(position); }

        @Override public BlockEntity blockEntity() {
            if (!asked) {
                asked = true;
                blockEntity = level.getBlockEntity(position);
            }
            return blockEntity;
        }

        @Override public boolean blockEntityRemoved() { return blockEntity().isRemoved(); }

        @Override public boolean lootPending() { return DirectStoreActions.lootPending(blockEntity()); }

        @Override public boolean menuIsInventoryMenu() { return player.containerMenu == player.inventoryMenu; }

        @Override public Class<?> inventoryClass() {
            Inventory inventory = player.getInventory();
            return inventory == null ? null : inventory.getClass();
        }

        @Override public int inventorySize() { return player.getInventory().getContainerSize(); }
    }

    /** The world guards' view of the watched player, level and block entity now. */
    private record LiveWorld(Watch watch) implements WorldView {
        @Override public boolean playerRemoved() { return watch.player.isRemoved(); }

        @Override public Object playerLevel() { return watch.player.level(); }

        @Override public GameType mode() { return watch.player.gameMode.getGameModeForPlayer(); }

        @Override public Object inventory() { return watch.player.getInventory(); }

        @Override public Object menu() { return watch.player.containerMenu; }

        @Override public ItemStack carried() { return watch.menu.getCarried(); }

        @Override public boolean chunkLoaded() { return watch.level.hasChunkAt(watch.position); }

        @Override public Object blockEntityAt() { return watch.level.getBlockEntity(watch.position); }

        @Override public boolean blockEntityRemoved() { return watch.blockEntity.isRemoved(); }

        @Override public Block levelBlock() { return watch.level.getBlockState(watch.position).getBlock(); }

        @Override public Block blockEntityBlock() { return watch.blockEntity.getBlockState().getBlock(); }

        @Override public boolean lootPending() { return DirectStoreActions.lootPending(watch.blockEntity); }
    }

    private DirectStoreActions() {
    }

    /** Opens a watch at the clicked block entity, or null when a begin guard refuses. Never throws. */
    static Watch begin(ServerPlayer player, ServerLevel level, BlockPos clicked) {
        try {
            if (player == null || level == null || clicked == null) return null;
            BlockPos position = clicked.immutable();
            LiveBegin view = new LiveBegin(player, level, position);
            BeginRefusal refused = beginGuards(view);
            if (refused == BeginRefusal.LOOT_PENDING) count(Refusal.LOOT_PENDING);
            if (refused != null) return null;
            BlockEntity blockEntity = view.blockEntity();
            AbstractContainerMenu menu = player.containerMenu;
            Inventory inventory = player.getInventory();
            DirectStoreClaims.Watch claims = DirectStoreClaims.beginWatch(
                    new PlayerActionScopeFrame.Key(level, position));
            if (claims == null) {
                // A live claim holds the position, or a watch is still open on this thread (counted and warned
                // by DirectStoreClaims as a leftover): no watch, counted (fix round 1, MINOR-1).
                count(Refusal.CLAIMED);
                return null;
            }
            try {
                DirectStoreSources.Layout layout = DirectStoreSources.cachedLayout(blockEntity.getClass(),
                        BlockEntity.class);
                if (layout.refused()) {
                    DirectStoreClaims.endWatch(claims);
                    return null;
                }
                List<DirectStoreSources.Reading> before = DirectStoreSources.read(blockEntity, layout);
                Map<InventoryItemIdentity, Long> playerBefore = playerTotals(inventory);
                BlockState state = level.getBlockState(position);
                ContainerTarget nativeTarget = ContainerTarget.block(level.dimension().location().toString(),
                        position, state.getBlock().getName().getString(), BackingContextKind.WORLD_BLOCK,
                        level.dimension().location() + "|" + position.getX() + "," + position.getY() + ","
                                + position.getZ());
                Optional<PhysicalContainerLocationBinding> location = PhysicalContainerLocationBinding.capture(level,
                        nativeTarget, List.of(blockEntity), () -> true);
                if (location.isEmpty()) {
                    DirectStoreClaims.endWatch(claims);
                    return null;
                }
                return new Watch(claims, player, level, position, blockEntity, state.getBlock(), inventory, menu,
                        menu.getCarried().copy(), layout, before, playerBefore, location.get());
            } catch (DirectStoreSources.Unreadable unreadable) {
                DirectStoreClaims.endWatch(claims);
                count(Refusal.UNREADABLE);
                return null;
            } catch (Throwable failure) {
                DirectStoreClaims.endWatch(claims);
                throw failure;
            }
        } catch (Throwable failure) {
            failed("begin", failure);
            return null;
        }
    }

    /** Closes {@code watch} once and writes its rows when every guard passes. Never throws. */
    static Refusal finish(Watch watch, ScopeEvidence evidence) {
        if (watch == null || watch.ended) return null;
        watch.ended = true;
        Refusal refusal;
        try {
            boolean claimed = DirectStoreClaims.endWatch(watch.claims)
                    || DirectStoreClaims.claimed(watch.level, watch.position);
            refusal = scopeGuards(claimed, evidence);
            if (refusal == null) refusal = record(watch);
        } catch (Throwable failure) {
            warn("finish", failure); // counted once, below
            refusal = Refusal.FAILED;
        }
        count(refusal);
        return refusal;
    }

    /** The scope's guards in order; null when all pass. */
    static Refusal scopeGuards(boolean claimed, ScopeEvidence evidence) {
        if (claimed) return Refusal.CLAIMED;
        if (evidence == null) return Refusal.FAILED;
        if (evidence.foreign()) return Refusal.FOREIGN_ACTION;
        if (evidence.dropped()) return Refusal.ITEM_DROPPED;
        if (evidence.itemRows()) return Refusal.OTHER_ITEM_ROWS;
        if (evidence.blockRows()) return Refusal.OTHER_BLOCK_ROWS;
        if (evidence.bridgeOwned()) return Refusal.BRIDGE_OWNED;
        if (evidence.otherBlockChange()) return Refusal.OTHER_BLOCK_CHANGE;
        return null;
    }

    private static Refusal record(Watch watch) {
        ServerPlayer player = watch.player;
        Refusal world = worldGuards(watch.expected, new LiveWorld(watch));
        if (world != null) return world;
        List<DirectStoreSources.Reading> after;
        Map<InventoryItemIdentity, Long> playerAfter;
        DirectStoreSources.Selection selection;
        try {
            after = DirectStoreSources.read(watch.blockEntity, watch.layout);
            selection = DirectStoreSources.select(watch.before, after);
            playerAfter = playerTotals(watch.inventory);
        } catch (DirectStoreSources.Unreadable unreadable) {
            return Refusal.UNREADABLE;
        }
        switch (selection.outcome()) {
            case NONE -> {
                return Refusal.NO_CHANGE;
            }
            case MANY -> {
                return Refusal.MANY_STORES;
            }
            case UNPROVEN -> {
                return Refusal.UNPROVEN_STORE;
            }
            default -> { }
        }
        List<PhysicalInventoryActionCorrelator.Transfer> transfers = balance(
                DirectStoreSources.totals(watch.before.get(selection.index())), watch.playerBefore,
                DirectStoreSources.totals(after.get(selection.index())), playerAfter);
        if (transfers == null) return Refusal.UNBALANCED;
        if (transfers.isEmpty()) return Refusal.NO_CHANGE;
        Optional<ContainerTarget> target = watch.location.currentTarget();
        if (target.isEmpty()) return Refusal.NO_LOCATION;
        if (!anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) return Refusal.POLICY;
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        long session = NEXT_SESSION.incrementAndGet();
        if (session <= 0) return Refusal.FAILED;
        ContainerTarget where = target.get();
        String name = player.getGameProfile().getName();
        boolean handed = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            for (InventoryTransactionEvidence row : rows(watch.when, player.getUUID(), name, session, transfers,
                    where, ContainerTransactionRecordingPolicy::enabled)) {
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()));
            }
        });
        return handed ? Refusal.RECORDED : Refusal.FAILED;
    }

    /**
     * The exact transfers that balance one store's change against the player's inventory: exact components, no
     * cursor escrow. Null when they do not balance (a craft, an item from nowhere, a consumed item with a store change).
     */
    static List<PhysicalInventoryActionCorrelator.Transfer> balance(Map<InventoryItemIdentity, Long> storeBefore,
                                                                    Map<InventoryItemIdentity, Long> playerBefore,
                                                                    Map<InventoryItemIdentity, Long> storeAfter,
                                                                    Map<InventoryItemIdentity, Long> playerAfter) {
        PhysicalInventoryActionCorrelator.Result result = PhysicalInventoryActionCorrelator.correlateExact(
                Snapshot.withoutCursor(storeBefore, playerBefore), Snapshot.withoutCursor(storeAfter, playerAfter),
                Optional.empty());
        if (!result.accepted() || result.nextEscrow().isPresent()) return null;
        return result.transfers();
    }

    static Map<InventoryItemIdentity, Long> playerTotals(Inventory inventory) throws DirectStoreSources.Unreadable {
        if (inventory.getClass() != Inventory.class || inventory.getContainerSize() != PLAYER_SLOTS) {
            throw new DirectStoreSources.Unreadable("inventory");
        }
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (int slot = 0; slot < PLAYER_SLOTS; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack == null || stack.getCount() < 0) throw new DirectStoreSources.Unreadable("player stack");
            if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
        }
        return totals;
    }

    static boolean lootPending(BlockEntity blockEntity) {
        return blockEntity instanceof RandomizableContainer randomizable && randomizable.getLootTable() != null;
    }

    /** Counted outcomes (tests and status). */
    static long counted(Refusal refusal) {
        return COUNTS.get(refusal).sum();
    }

    private static void count(Refusal refusal) {
        if (refusal != null) COUNTS.get(refusal).increment();
    }

    private static void failed(String site, Throwable failure) {
        COUNTS.get(Refusal.FAILED).increment();
        warn(site, failure);
    }

    private static void warn(String site, Throwable failure) {
        try {
            FAILURES.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "[EVENTTRAIL_DIRECTSTORE] {} failed ({}); the click's direct store rows were not recorded; "
                            + "suppressed {} such failure(s) since the last warning", site,
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (Throwable ignored) {
            // A warning must never affect the game's call.
        }
    }
}
