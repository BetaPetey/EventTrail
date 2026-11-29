package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EntityBackingGuard;
import io.github.betapetey.eventtrail.inventory.core.EntityHolderReaders;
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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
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
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * GF-VANILLA-ENTITY (FU-240), the interact side: one right click of a survival player on an entity that moves items
 * between their inventory and what the entity holds, with no menu, writes its deposit and withdrawal rows at that
 * entity (ENTITY_BOUND, {@link ContainerTarget#entity}, the label rule {@link ContainerTarget#entityLabel}). It runs
 * inside the GF-SCOPE entity-interact scope: {@link #begin} reads the entity when the scope opens, {@link #finish}
 * reads it again when it closes, after the game's call. Examples: Alex puts a map in an item frame (one deposit at the
 * frame), puts a helmet on an armour stand by swapping it with the stand's (one deposit and one withdrawal), gives an
 * allay a diamond or takes it back, puts a harness or body armour on a mob by right click.
 *
 * <p>What it reads, before and after: the item of an {@link ItemFrame} (and its subclasses), every
 * {@link EquipmentSlot} of a {@link LivingEntity} ({@code getItemBySlot}: both hands, the four armour slots and the
 * body slot), and what every registered per-mod reader ({@link EntityHolderReaders}) answers for the entity.</p>
 *
 * <p>Rows only when every guard passes, in this order; any other case writes nothing (when in doubt, no row; the
 * same guards and the same exact balance as GF-DIRECTSTORE part A, with the entity in place of the block entity).
 * At begin: the target is not a player; it is in the player's level, in a loaded chunk, alive, not removed and the
 * level's own entity; survival only; it is a holder (a frame, a living entity, or any reader is registered); no menu
 * open; the exact 41-slot player inventory; a stationary audit location (an entity on a moving frame writes nothing:
 * the entity form names its native block position); the entity binding and every read. At close, from the scope: no
 * other player's nested action and no mod's later-tick ticket work; no item entity joined (a pop-out or a spill is
 * not a balanced move); no container, drop or pickup row by another writer while the scope was open; no block change
 * at all. From the world: the same player, still survival, the same inventory, menu and cursor; the same entity, not
 * removed, alive, still the level's own; every reader that answered at begin answers again. Then the entity's held
 * stacks changed, the player's inventory exactly balances that change (exact components, no cursor escrow), the
 * entity binding still holds, the recording policy per direction, and the counted capture gate last.</p>
 *
 * <p>Not here (step 0 of FU-240, held): the attack side (an item punched out of a frame or a stand that stays up), a
 * creative player's deposit (the player's stack does not go down), an item that falls to the ground (shears, a swap
 * that spawns the old item), and the contents of an entity a player destroys (the kill row carries none). Those write
 * nothing from here.</p>
 *
 * <p>Never throws: every EventTrail failure is caught as a {@link Throwable}, counted and logged under its own rate
 * gate, so the game's call is never affected.</p>
 */
public final class EntityStoreActions {
    /** The provider of this rule's rows. */
    static final String PROVIDER_ID = "eventtrail.entitystore";

    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    private static final AtomicLong NEXT_SESSION = new AtomicLong();

    /** Why a watched action wrote no row; each is counted. */
    enum Refusal {
        /** Rows written. */
        RECORDED,
        /** The entity's held stacks did not change. */
        NO_CHANGE,
        /** No stationary audit location, or the entity binding no longer holds. */
        NO_LOCATION,
        /** The entity is on a moving frame. */
        MOVING,
        FOREIGN_ACTION,
        ITEM_DROPPED,
        OTHER_ITEM_ROWS,
        BLOCK_CHANGED,
        PLAYER_CHANGED,
        MENU_CHANGED,
        ENTITY_CHANGED,
        UNREADABLE,
        UNBALANCED,
        POLICY,
        NOT_ADMITTED,
        FAILED
    }

    private static final Map<Refusal, LongAdder> COUNTS = new EnumMap<>(Refusal.class);

    static {
        for (Refusal refusal : Refusal.values()) COUNTS.put(refusal, new LongAdder());
    }

    /** Why begin's guards opened no watch (not counted: most entity clicks are not item moves). */
    enum BeginRefusal { PLAYER_TARGET, NOT_IN_LEVEL, NOT_SURVIVAL, NOT_LOADED, NOT_PRESENT, NOT_A_HOLDER, MENU_OPEN,
        INVENTORY }

    /** What begin's guards read, asked lazily in {@link #beginGuards}' order. */
    interface BeginView {
        boolean targetIsPlayer();

        boolean sameLevel();

        GameType mode();

        boolean chunkLoaded();

        /** Alive, not removed, and the level's own entity for its UUID. */
        boolean targetPresent();

        /** An item frame, a living entity, or any per-mod reader is registered. */
        boolean holder();

        boolean menuIsInventoryMenu();

        /** The player inventory's exact class, or null when there is none. */
        Class<?> inventoryClass();

        int inventorySize();
    }

    /** Begin's guards in order (pure over the view); null when all pass. */
    static BeginRefusal beginGuards(BeginView view) {
        if (view.targetIsPlayer()) return BeginRefusal.PLAYER_TARGET;
        if (!view.sameLevel()) return BeginRefusal.NOT_IN_LEVEL;
        if (view.mode() != GameType.SURVIVAL) return BeginRefusal.NOT_SURVIVAL;
        if (!view.chunkLoaded()) return BeginRefusal.NOT_LOADED;
        if (!view.targetPresent()) return BeginRefusal.NOT_PRESENT;
        if (!view.holder()) return BeginRefusal.NOT_A_HOLDER;
        if (!view.menuIsInventoryMenu()) return BeginRefusal.MENU_OPEN;
        if (view.inventoryClass() != Inventory.class || view.inventorySize() != DirectStoreActions.PLAYER_SLOTS) {
            return BeginRefusal.INVENTORY;
        }
        return null;
    }

    /** What the scope saw while the watch was open, read at its close (its guard order is {@link #scopeGuards}). */
    record ScopeEvidence(boolean foreign, boolean dropped, boolean itemRows, boolean blockChange) {
    }

    /**
     * The scope's evidence (pure, on the frame alone). Any block change refuses: {@code touchedOnlyAt(null)} holds only
     * when no first touch was kept, masked or left unchecked; {@code blockRowsWritten} is another writer's block row
     * noted while the scope was open. Ticket work run inside the scope at any time is foreign (as GF-DIRECTSTORE).
     */
    static ScopeEvidence scopeEvidence(PlayerActionScopeFrame frame, boolean itemRows, boolean blockRowsWritten) {
        boolean foreign = frame.foreignWrites() > 0 || frame.foreign() || frame.ticketWorkSeen();
        return new ScopeEvidence(foreign, frame.anyDrop(), itemRows, blockRowsWritten || !frame.touchedOnlyAt(null));
    }

    /** The scope's guards in order; null when all pass. */
    static Refusal scopeGuards(ScopeEvidence evidence) {
        if (evidence == null) return Refusal.FAILED;
        if (evidence.foreign()) return Refusal.FOREIGN_ACTION;
        if (evidence.dropped()) return Refusal.ITEM_DROPPED;
        if (evidence.itemRows()) return Refusal.OTHER_ITEM_ROWS;
        if (evidence.blockChange()) return Refusal.BLOCK_CHANGED;
        return null;
    }

    /** What the watch saw at begin, compared by identity at its close ({@link #worldGuards}). */
    record Expected(Object level, Object inventory, Object menu, ItemStack cursor, Object entity) {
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

        /** Removed, or no longer alive. */
        boolean entityGone();

        Object entityLevel();

        /** The level's own entity for the watched UUID now, or null. */
        Object levelEntity();
    }

    /** The world guards in order (pure over the view); null when all pass. */
    static Refusal worldGuards(Expected expected, WorldView now) {
        if (now.playerRemoved() || now.playerLevel() != expected.level() || now.mode() != GameType.SURVIVAL
                || now.inventory() != expected.inventory()) return Refusal.PLAYER_CHANGED;
        if (now.menu() != expected.menu() || !ItemStack.matches(expected.cursor(), now.carried())) {
            return Refusal.MENU_CHANGED;
        }
        if (now.entityGone() || now.entityLevel() != expected.level() || now.levelEntity() != expected.entity()) {
            return Refusal.ENTITY_CHANGED;
        }
        return null;
    }

    /**
     * The stacks the vanilla holders of {@code entity} keep now: an item frame's item, and every equipment slot of a
     * living entity. Copies of the non-empty stacks; an unreadable stack refuses the action.
     */
    static List<ItemStack> vanillaStacks(Entity entity) throws DirectStoreSources.Unreadable {
        List<ItemStack> stacks = new ArrayList<>();
        if (entity instanceof ItemFrame frame) add(stacks, frame.getItem());
        if (entity instanceof LivingEntity living) {
            for (EquipmentSlot slot : EquipmentSlot.values()) add(stacks, living.getItemBySlot(slot));
        }
        return stacks;
    }

    private static void add(List<ItemStack> stacks, ItemStack stack) throws DirectStoreSources.Unreadable {
        if (stack == null || stack.getCount() < 0) throw new DirectStoreSources.Unreadable("entity stack");
        if (!stack.isEmpty()) stacks.add(stack.copy());
    }

    /** Totals per exact item of the vanilla stacks and the readers' stacks together (pure). */
    static Map<InventoryItemIdentity, Long> holderTotals(List<ItemStack> vanilla, List<ItemStack> readers)
            throws DirectStoreSources.Unreadable {
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (List<ItemStack> part : List.of(vanilla, readers)) {
            for (ItemStack stack : part) {
                if (stack == null || stack.getCount() < 0) throw new DirectStoreSources.Unreadable("holder stack");
                if (stack.isEmpty()) continue;
                try {
                    totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
                } catch (ArithmeticException overflow) {
                    throw new DirectStoreSources.Unreadable("holder total");
                }
            }
        }
        return totals;
    }

    /**
     * The evidence of each row (pure): one per transfer whose direction {@code enabled} records, in transfer order,
     * numbered from 1, for the proven player, at the entity {@code where}, with the exact item and quantity. The
     * normalizer maps a DEPOSIT to CONTAINER_DEPOSIT and a WITHDRAWAL to CONTAINER_WITHDRAWAL.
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

    /** One watched click: everything read at begin. */
    static final class Watch {
        final ServerPlayer player;
        final ServerLevel level;
        final Entity entity;
        final Inventory inventory;
        final AbstractContainerMenu menu;
        final Expected expected;
        final List<ItemStack> vanillaBefore;
        final EntityHolderReaders.Reading readersBefore;
        final Map<InventoryItemIdentity, Long> playerBefore;
        final PhysicalContainerLocationBinding location;
        final long when = System.currentTimeMillis();
        boolean ended;

        Watch(ServerPlayer player, ServerLevel level, Entity entity, Inventory inventory, AbstractContainerMenu menu,
              ItemStack cursor, List<ItemStack> vanillaBefore, EntityHolderReaders.Reading readersBefore,
              Map<InventoryItemIdentity, Long> playerBefore, PhysicalContainerLocationBinding location) {
            this.player = player;
            this.level = level;
            this.entity = entity;
            this.inventory = inventory;
            this.menu = menu;
            this.expected = new Expected(level, inventory, menu, cursor, entity);
            this.vanillaBefore = vanillaBefore;
            this.readersBefore = readersBefore;
            this.playerBefore = playerBefore;
            this.location = location;
        }
    }

    /** Begin's view of the live player, level and target. */
    private record LiveBegin(ServerPlayer player, ServerLevel level, Entity target) implements BeginView {
        @Override public boolean targetIsPlayer() { return target instanceof Player; }

        @Override public boolean sameLevel() { return target.level() == level && player.level() == level; }

        @Override public GameType mode() { return player.gameMode.getGameModeForPlayer(); }

        @Override public boolean chunkLoaded() { return level.hasChunkAt(target.blockPosition()); }

        @Override public boolean targetPresent() {
            return target.isAlive() && !target.isRemoved() && level.getEntity(target.getUUID()) == target;
        }

        @Override public boolean holder() {
            return target instanceof ItemFrame || target instanceof LivingEntity || EntityHolderReaders.any();
        }

        @Override public boolean menuIsInventoryMenu() { return player.containerMenu == player.inventoryMenu; }

        @Override public Class<?> inventoryClass() {
            Inventory inventory = player.getInventory();
            return inventory == null ? null : inventory.getClass();
        }

        @Override public int inventorySize() { return player.getInventory().getContainerSize(); }
    }

    /** The world guards' view of the watched player, level and entity now. */
    private record LiveWorld(Watch watch) implements WorldView {
        @Override public boolean playerRemoved() { return watch.player.isRemoved(); }

        @Override public Object playerLevel() { return watch.player.level(); }

        @Override public GameType mode() { return watch.player.gameMode.getGameModeForPlayer(); }

        @Override public Object inventory() { return watch.player.getInventory(); }

        @Override public Object menu() { return watch.player.containerMenu; }

        @Override public ItemStack carried() { return watch.menu.getCarried(); }

        @Override public boolean entityGone() { return watch.entity.isRemoved() || !watch.entity.isAlive(); }

        @Override public Object entityLevel() { return watch.entity.level(); }

        @Override public Object levelEntity() { return watch.level.getEntity(watch.entity.getUUID()); }
    }

    private EntityStoreActions() {
    }

    /** Opens a watch on the clicked entity, or null when a begin guard refuses. Never throws. */
    static Watch begin(ServerPlayer player, Entity target) {
        try {
            if (player == null || target == null) return null;
            ServerLevel level = player.serverLevel();
            if (beginGuards(new LiveBegin(player, level, target)) != null) return null;
            BlockPos position = target.blockPosition().immutable();
            Optional<AuditBlockLocations.Frame> frame = AuditBlockLocations.capture(level, position);
            if (frame.isEmpty()) {
                count(Refusal.NO_LOCATION);
                return null;
            }
            if (frame.get().moving()) {
                count(Refusal.MOVING);
                return null;
            }
            UUID uuid = target.getUUID();
            ContainerTarget nativeTarget = ContainerTarget.entity(level.dimension().location().toString(), position,
                    ContainerTarget.entityLabel(target.getName().getString()), uuid);
            BooleanSupplier guard = EntityBackingGuard.capture(nativeTarget, level, target,
                    UniversalContainerTracker::runtimeGeneration, () -> true,
                    () -> !player.isRemoved() && player.isAlive() && player.level() == level, () -> true,
                    failure -> warn("entity guard", failure));
            Optional<PhysicalContainerLocationBinding> location =
                    PhysicalContainerLocationBinding.captureEntity(level, nativeTarget, guard);
            if (location.isEmpty()) {
                count(Refusal.NO_LOCATION);
                return null;
            }
            List<ItemStack> vanilla = vanillaStacks(target);
            EntityHolderReaders.Reading readers = EntityHolderReaders.read(target);
            if (readers.stackCount() > EntityHolderReaders.MAX_STACKS) {
                throw new DirectStoreSources.Unreadable("reader stacks");
            }
            Inventory inventory = player.getInventory();
            AbstractContainerMenu menu = player.containerMenu;
            Map<InventoryItemIdentity, Long> playerBefore = DirectStoreActions.playerTotals(inventory);
            return new Watch(player, level, target, inventory, menu, menu.getCarried().copy(), vanilla, readers,
                    playerBefore, location.get());
        } catch (DirectStoreSources.Unreadable unreadable) {
            count(Refusal.UNREADABLE);
            return null;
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
            refusal = scopeGuards(evidence);
            if (refusal == null) refusal = record(watch);
        } catch (Throwable failure) {
            warn("finish", failure); // counted once, below
            refusal = Refusal.FAILED;
        }
        count(refusal);
        return refusal;
    }

    private static Refusal record(Watch watch) {
        ServerPlayer player = watch.player;
        Refusal world = worldGuards(watch.expected, new LiveWorld(watch));
        if (world != null) return world;
        Map<InventoryItemIdentity, Long> before;
        Map<InventoryItemIdentity, Long> after;
        Map<InventoryItemIdentity, Long> playerAfter;
        try {
            List<ItemStack> vanillaAfter = vanillaStacks(watch.entity);
            EntityHolderReaders.Reading readersAfter = EntityHolderReaders.read(watch.entity);
            if (!watch.readersBefore.answeredAgainIn(readersAfter)
                    || readersAfter.stackCount() > EntityHolderReaders.MAX_STACKS) {
                return Refusal.UNREADABLE;
            }
            before = holderTotals(watch.vanillaBefore, watch.readersBefore.stacksAnsweredHere(watch.readersBefore));
            after = holderTotals(vanillaAfter, watch.readersBefore.stacksAnsweredHere(readersAfter));
            playerAfter = DirectStoreActions.playerTotals(watch.inventory);
        } catch (DirectStoreSources.Unreadable unreadable) {
            return Refusal.UNREADABLE;
        }
        if (before.equals(after)) return Refusal.NO_CHANGE;
        List<PhysicalInventoryActionCorrelator.Transfer> transfers =
                DirectStoreActions.balance(before, watch.playerBefore, after, playerAfter);
        if (transfers == null) return Refusal.UNBALANCED;
        if (transfers.isEmpty()) return Refusal.NO_CHANGE;
        Optional<ContainerTarget> target = watch.location.currentTarget();
        if (target.isEmpty()) return Refusal.NO_LOCATION;
        if (!DirectStoreActions.anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) {
            return Refusal.POLICY;
        }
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
                    "[EVENTTRAIL_ENTITYSTORE] {} failed ({}); the click's entity store rows were not recorded; "
                            + "suppressed {} such failure(s) since the last warning", site,
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (Throwable ignored) {
            // A warning must never affect the game's call.
        }
    }
}
