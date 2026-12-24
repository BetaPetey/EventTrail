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
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.decoration.GlowItemFrame;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * GF-VANILLA-ENTITY (FU-240), the interact side: one right click of a survival or creative player (FU-338, Owner
 * D5: creative logs what survival logs, the same way) on an entity that moves items between their inventory and what
 * the entity holds, with no menu, writes its deposit and withdrawal rows at that entity (ENTITY_BOUND,
 * {@link ContainerTarget#entity}, the label rule {@link ContainerTarget#entityLabel}). It runs
 * inside the GF-SCOPE entity-interact scope: {@link #begin} reads the entity when the scope opens, {@link #finish}
 * reads it again when it closes, after the game's call. Examples: Alex puts a map in an item frame (one deposit at the
 * frame), puts a helmet on an armour stand by swapping it with the stand's (one deposit and one withdrawal), gives an
 * allay a diamond or takes it back, saddles a donkey, or puts a harness or body armour on a mob by right click.
 *
 * <p>What it reads, before and after: the item of an {@link ItemFrame} (and its subclasses), every
 * {@link EquipmentSlot} of a {@link LivingEntity} ({@code getItemBySlot}: both hands, the four armour slots and the
 * body slot), the saddle cell of an {@link AbstractHorse}, and what every registered per-mod reader
 * ({@link EntityHolderReaders}) answers for the entity.</p>
 *
 * <p>Rows only when every guard passes, in this order; any other case writes nothing (when in doubt, no row; the
 * same guards and the same exact balance as GF-DIRECTSTORE part A, with the entity in place of the block entity).
 * At begin: the target is not a player; it is in the player's level, in a loaded chunk, alive, not removed and the
 * level's own entity; survival or creative only ({@link CreativeStoreMoves#admitsMode}; adventure and spectator
 * never); it is a holder (a frame, a living entity, or any reader is registered); no menu open; the exact 41-slot
 * player inventory; a stationary audit location (an entity on a moving frame writes nothing: the entity form names
 * its native block position); the entity binding and every read. At close, from the scope: no other player's nested
 * action and no mod's later-tick ticket work; no item entity joined (a pop-out or a spill is not a balanced move); no
 * container, drop or pickup row by another writer while the scope was open; no block change at all. From the world:
 * the same player, still in the game mode of begin, the same inventory, menu and cursor; the same entity, not
 * removed, alive, still the level's own; every reader that answered at begin answers again. Then the entity's held
 * stacks changed, the player's inventory exactly balances that change (exact components, no cursor escrow), the
 * entity binding still holds, the recording policy per direction, and the counted capture gate last.</p>
 *
 * <p>When an infinite-materials interaction leaves some movement out of the inventory change, the same exact
 * balance uses the changes recorded by the game's skip hooks. The per-mod reader guard still applies.</p>
 *
 * <p>9141, the attack side of an exact vanilla item frame (ItemFrame or GlowItemFrame, {@link #FRAME_TAKE_ENTITIES}):
 * Alice punches map #12 out of a frame. That take is decided by the frame's own change alone, never by what enters an
 * inventory (Owner 12-08 frame rule): {@link #beginFrameTake} binds the frame when Alice's own admitted attack opens,
 * {@link FrameTakeWitness} witnesses the frame's own clear, and {@link #finishFrameTake} writes ONE withdrawal of the
 * witnessed stack after the identity guards ({@link #attackWorldGuards}). No inventory total, cursor content, scope
 * evidence or holder reading is read on that route. It is the one route here that also admits an adventure player
 * (vanilla lets them punch an item out; Owner 12-09): {@link #admitsMode(GameType, boolean)}. A player's own proven
 * arrow, trident, snowball or egg that knocks the item out is the same one take, credited to that player wherever they
 * are by then ({@link FrameTakeWitness#enterShot}): only the frame's own guards are asked.</p>
 *
 * <p>Not here: any other attack (an item knocked off a stand that stays up) and a modded frame. The interaction watch
 * does not balance an item that falls to the ground or the contents of a destroyed entity.</p>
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
        /** 9141: a frame take with no sealed witness for its watch (none, replayed or another watch's). */
        NO_WITNESS,
        /** 9141: a sealed witness with no item identity or a count below one. */
        BAD_WITNESS,
        /** 9141: a frame take at an entity whose exact class is not in {@link #FRAME_TAKE_ENTITIES}. */
        NOT_A_FRAME,
        /** A command ran inside the click or the punch, so the move may be the command's; also reported as a gap. */
        COMMAND,
        /** 9141: a projectile that names a player took the item, and nothing proves the launch; reported as a gap. */
        UNPROVEN_SHOT,
        /** 9141: a real player's hit that is not their own attack packet took the item; reported as a gap. */
        UNPROVEN_PUNCH,
        FAILED
    }

    private static final Map<Refusal, LongAdder> COUNTS = new EnumMap<>(Refusal.class);

    static {
        for (Refusal refusal : Refusal.values()) COUNTS.put(refusal, new LongAdder());
    }

    /**
     * 9141: the exact classes whose punch-out take the frame witness proves. GlowItemFrame extends ItemFrame with no
     * dropItem or setItem of its own (ItemFrameTakeWitnessMixinContractTest checks it); any other subclass (a modded
     * frame) gets no take until its own adapter.
     */
    static final Set<Class<?>> FRAME_TAKE_ENTITIES = Set.of(ItemFrame.class, GlowItemFrame.class);

    /**
     * FU-338: why a creative watch's entity-side proof gave no row, by {@link CreativeStoreMoves} outcome;
     * {@link #CREATIVE_NOT_AUDITED} counts a watch with no recorded skip; {@link #CREATIVE_READER_CHANGED} counts
     * a per-mod reader's stacks that changed in the click. Each is
     * also counted UNBALANCED.
     */
    private static final Map<CreativeStoreMoves.Outcome, LongAdder> CREATIVE_REFUSALS =
            new EnumMap<>(CreativeStoreMoves.Outcome.class);
    private static final LongAdder CREATIVE_NOT_AUDITED = new LongAdder();
    private static final LongAdder CREATIVE_READER_CHANGED = new LongAdder();

    static {
        for (CreativeStoreMoves.Outcome outcome : CreativeStoreMoves.Outcome.values()) {
            CREATIVE_REFUSALS.put(outcome, new LongAdder());
        }
    }

    /** Why begin's guards opened no watch (not counted: most entity clicks are not item moves). */
    enum BeginRefusal { PLAYER_TARGET, NOT_IN_LEVEL, GAME_MODE, NOT_LOADED, NOT_PRESENT, NOT_A_HOLDER, MENU_OPEN,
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
        return beginGuards(view, false);
    }

    /**
     * Begin's guards in order (pure over the view); null when all pass. {@code frameTake} (9141, the punch-out of an
     * exact vanilla frame) also admits an adventure player, as {@link #admitsMode(GameType, boolean)} says.
     */
    static BeginRefusal beginGuards(BeginView view, boolean frameTake) {
        if (view.targetIsPlayer()) return BeginRefusal.PLAYER_TARGET;
        if (!view.sameLevel()) return BeginRefusal.NOT_IN_LEVEL;
        if (!admitsMode(view.mode(), frameTake)) return BeginRefusal.GAME_MODE;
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

    /**
     * What the watch saw at begin, compared by identity at its close ({@link #worldGuards}); {@code mode} is the
     * player's game mode at begin (survival or creative).
     */
    record Expected(Object level, GameType mode, Object inventory, Object menu, ItemStack cursor, Object entity) {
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

    /**
     * The world guards in order (pure over the view); null when all pass. The player is still in the game mode of
     * begin (a switch between survival and creative, or to any other mode, inside the action refuses).
     */
    static Refusal worldGuards(Expected expected, WorldView now) {
        Refusal player = playerGuards(expected, now, false);
        if (player != null) return player;
        if (now.menu() != expected.menu() || !ItemStack.matches(expected.cursor(), now.carried())) {
            return Refusal.MENU_CHANGED;
        }
        return entityGuards(expected, now);
    }

    /**
     * 9141: the frame take's world guards in order (pure over the view); null when all pass. The identity guards of
     * {@link #worldGuards} only (the same {@link #playerGuards} and {@link #entityGuards}): they compare objects, never
     * contents, so what Alice carries on her cursor never decides, widens or cancels a take (the cursor is never
     * asked).
     */
    static Refusal attackWorldGuards(Expected expected, WorldView now) {
        Refusal player = playerGuards(expected, now, true);
        if (player != null) return player;
        if (now.menu() != expected.menu()) return Refusal.MENU_CHANGED;
        return entityGuards(expected, now);
    }

    /** 9141: a shot's world guards: the shooter is still a player of the server, and the frame's own identity guards. */
    static Refusal shotWorldGuards(Expected expected, WorldView now) {
        if (now.playerRemoved()) return Refusal.PLAYER_CHANGED;
        return entityGuards(expected, now);
    }

    /**
     * The game modes a watch admits: survival and creative ({@link CreativeStoreMoves#admitsMode}); the frame take
     * ({@code frameTake}, 9141) also adventure, because vanilla 1.21.1 lets an adventure player punch an item out of a
     * frame (ItemFrame.hurt, BlockAttachedEntity.skipAttackInteraction: no game-mode check), and the Owner decided to
     * log it (12-09). Spectator is never admitted, and every other route keeps survival and creative only.
     */
    static boolean admitsMode(GameType mode, boolean frameTake) {
        return CreativeStoreMoves.admitsMode(mode) || (frameTake && mode == GameType.ADVENTURE);
    }

    /** The player half of the world guards: still there, in the level, the mode of begin and the same inventory. */
    private static Refusal playerGuards(Expected expected, WorldView now, boolean frameTake) {
        if (now.playerRemoved() || now.playerLevel() != expected.level()) return Refusal.PLAYER_CHANGED;
        GameType mode = now.mode();
        if (mode != expected.mode() || !admitsMode(mode, frameTake)
                || now.inventory() != expected.inventory()) return Refusal.PLAYER_CHANGED;
        return null;
    }

    /** The entity half of the world guards: still there, in the level, and the level's own entity. */
    private static Refusal entityGuards(Expected expected, WorldView now) {
        if (now.entityGone() || now.entityLevel() != expected.level() || now.levelEntity() != expected.entity()) {
            return Refusal.ENTITY_CHANGED;
        }
        return null;
    }

    /**
     * The stacks the vanilla holders of {@code entity} keep now: an item frame's item, every equipment slot of a
     * living entity, and a horse's saddle cell. Copies of the non-empty stacks; an unreadable stack refuses the action.
     */
    static List<ItemStack> vanillaStacks(Entity entity) throws DirectStoreSources.Unreadable {
        List<ItemStack> stacks = new ArrayList<>();
        if (entity instanceof ItemFrame frame) add(stacks, frame.getItem());
        if (entity instanceof LivingEntity living) {
            for (EquipmentSlot slot : EquipmentSlot.values()) add(stacks, living.getItemBySlot(slot));
        }
        if (entity instanceof AbstractHorse horse) {
            // Vanilla slot access 400 reads the saddle cell; chest cells belong to the menu path.
            add(stacks, horse.getSlot(400).get());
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
        /** FU-338: a copy of the clicking hand's stack at begin (never the other hand); empty for no hand. */
        final ItemStack held;
        final List<ItemStack> vanillaBefore;
        final EntityHolderReaders.Reading readersBefore;
        final Map<InventoryItemIdentity, Long> playerBefore;
        final PhysicalContainerLocationBinding location;
        final long when = System.currentTimeMillis();
        final long commandAtBegin = CommandEntryCount.count();
        final long modCommandsAtBegin = CommandEntryCount.modCommands();
        final boolean commandActiveAtBegin = CommandPresence.inCommand();
        /** Set by the scope when another player's action was nested in it, even one that has closed again. */
        boolean foreignSeen;
        CreativeSkips.Watch creative;
        boolean ended;

        Watch(ServerPlayer player, ServerLevel level, GameType mode, Entity entity, Inventory inventory,
              AbstractContainerMenu menu, ItemStack cursor, ItemStack held, List<ItemStack> vanillaBefore,
              EntityHolderReaders.Reading readersBefore, Map<InventoryItemIdentity, Long> playerBefore,
              PhysicalContainerLocationBinding location) {
            this.player = player;
            this.level = level;
            this.entity = entity;
            this.inventory = inventory;
            this.menu = menu;
            this.expected = new Expected(level, mode, inventory, menu, cursor, entity);
            this.held = held;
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

    /**
     * 9141: one punch at an exact vanilla frame: the identities and the binding read when Alice's own attack opened,
     * and nothing else (no inventory total, no held stack, no holder reading).
     */
    static final class FrameWatch {
        final ServerPlayer player;
        final ServerLevel level;
        final ItemFrame entity;
        final Expected expected;
        final PhysicalContainerLocationBinding location;
        /** The player's projectile, not the player's own punch. */
        final boolean shot;
        final long when = System.currentTimeMillis();
        final long commandAtBegin = CommandEntryCount.count();
        boolean ended;

        FrameWatch(ServerPlayer player, ServerLevel level, GameType mode, ItemFrame entity, Inventory inventory,
                   AbstractContainerMenu menu, PhysicalContainerLocationBinding location, boolean shot) {
            this.player = player;
            this.level = level;
            this.entity = entity;
            // The cursor is never compared on this route (attackWorldGuards): EMPTY stands for "not read".
            this.expected = new Expected(level, mode, inventory, menu, ItemStack.EMPTY, entity);
            this.location = location;
            this.shot = shot;
        }
    }

    /** The frame take's world view of the watched player, level and frame now. */
    private record LiveFrameWorld(FrameWatch watch) implements WorldView {
        @Override public boolean playerRemoved() { return watch.player.isRemoved(); }

        @Override public Object playerLevel() { return watch.player.level(); }

        @Override public GameType mode() { return watch.player.gameMode.getGameModeForPlayer(); }

        @Override public Object inventory() { return watch.player.getInventory(); }

        @Override public Object menu() { return watch.player.containerMenu; }

        /** Never asked on this route ({@link #attackWorldGuards}); a call would fail the take closed. */
        @Override public ItemStack carried() { throw new UnsupportedOperationException("cursor not read"); }

        @Override public boolean entityGone() { return watch.entity.isRemoved() || !watch.entity.isAlive(); }

        @Override public Object entityLevel() { return watch.entity.level(); }

        @Override public Object levelEntity() { return watch.level.getEntity(watch.entity.getUUID()); }
    }

    private EntityStoreActions() {
    }

    /**
     * Opens a watch on the clicked entity, or null when a begin guard refuses. {@code hand}: the scope's clicking hand
     * (its stack is the only one a creative deposit can come from). Never throws.
     */
    static Watch begin(ServerPlayer player, Entity target, InteractionHand hand) {
        try {
            if (player == null || target == null) return null;
            ServerLevel level = player.serverLevel();
            if (beginGuards(new LiveBegin(player, level, target)) != null) return null;
            GameType mode = player.gameMode.getGameModeForPlayer(); // survival or creative, kept for the close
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
                    ContainerTarget.entityLabel(DisplayNameResolver.storedTitle(DisplayNameResolver.entityName(target), target)),
                    uuid);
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
            ItemStack held = hand == null ? ItemStack.EMPTY : player.getItemInHand(hand).copy();
            Watch watch = new Watch(player, level, mode, target, inventory, menu, menu.getCarried().copy(), held, vanilla,
                    readers, playerBefore, location.get());
            if (mode == GameType.CREATIVE) watch.creative = CreativeSkips.open(player);
            return watch;
        } catch (DirectStoreSources.Unreadable unreadable) {
            count(Refusal.UNREADABLE);
            return null;
        } catch (Throwable failure) {
            failed("begin", failure);
            return null;
        }
    }

    /**
     * 9141: binds an exact vanilla frame when Alice's own admitted attack on it opens (called only from
     * {@link FrameTakeWitness#enter}), or null when a begin guard refuses. Begin's guards (survival, adventure or
     * creative: vanilla lets an adventure player punch the item out, and the Owner decided to log it; see
     * {@link #admitsMode(GameType, boolean)}), the stationary audit location and the entity binding, as {@link #begin}
     * reads them, and nothing else. For a {@code shot} (called only from {@link FrameTakeWitness#enterShot}) the player
     * may be anywhere and in any mode by now, so only the frame is asked: in a loaded chunk and the level's own. Never
     * throws.
     */
    static FrameWatch beginFrameTake(ServerPlayer player, ItemFrame frame, boolean shot) {
        try {
            if (player == null || frame == null || !FRAME_TAKE_ENTITIES.contains(frame.getClass())) return null;
            ServerLevel level = shot ? (ServerLevel) frame.level() : player.serverLevel();
            LiveBegin view = new LiveBegin(player, level, frame);
            if (shot ? !view.chunkLoaded() || !view.targetPresent() : beginGuards(view, true) != null) return null;
            GameType mode = player.gameMode.getGameModeForPlayer(); // not spectator, kept for the close
            BlockPos position = frame.blockPosition().immutable();
            Optional<AuditBlockLocations.Frame> located = AuditBlockLocations.capture(level, position);
            if (located.isEmpty()) {
                count(Refusal.NO_LOCATION);
                return null;
            }
            if (located.get().moving()) {
                count(Refusal.MOVING);
                return null;
            }
            UUID uuid = frame.getUUID();
            ContainerTarget nativeTarget = ContainerTarget.entity(level.dimension().location().toString(), position,
                    ContainerTarget.entityLabel(DisplayNameResolver.storedTitle(frame.getName().getString(), frame)), uuid);
            BooleanSupplier guard = EntityBackingGuard.capture(nativeTarget, level, frame,
                    UniversalContainerTracker::runtimeGeneration, () -> true,
                    () -> !player.isRemoved() && (shot || player.isAlive() && player.level() == level), () -> true,
                    failure -> warn("entity guard", failure));
            Optional<PhysicalContainerLocationBinding> location =
                    PhysicalContainerLocationBinding.captureEntity(level, nativeTarget, guard);
            if (location.isEmpty()) {
                count(Refusal.NO_LOCATION);
                return null;
            }
            return new FrameWatch(player, level, mode, frame, player.getInventory(), player.containerMenu,
                    location.get(), shot);
        } catch (Throwable failure) {
            failed("frame take begin", failure);
            return null;
        }
    }

    /** Closes {@code watch} once and writes its rows when every guard passes. Never throws. */
    static Refusal finish(Watch watch, ScopeEvidence evidence) {
        if (watch == null || watch.ended) return null;
        watch.ended = true;
        if (watch.creative != null) watch.creative.close();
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
        Map<InventoryItemIdentity, Long> vanillaBeforeTotals;
        Map<InventoryItemIdentity, Long> vanillaAfterTotals;
        boolean readersUnchanged;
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
            vanillaBeforeTotals = holderTotals(watch.vanillaBefore, List.of());
            vanillaAfterTotals = holderTotals(vanillaAfter, List.of());
            readersUnchanged = holderTotals(List.of(), watch.readersBefore.stacksAnsweredHere(watch.readersBefore))
                    .equals(holderTotals(List.of(), watch.readersBefore.stacksAnsweredHere(readersAfter)));
        } catch (DirectStoreSources.Unreadable unreadable) {
            return Refusal.UNREADABLE;
        }
        if (before.equals(after)) return Refusal.NO_CHANGE;
        if (watch.foreignSeen) {
            UniversalContainerTracker.reportUnattributableAction(null, "Item move at an entity during another player's action");
            return Refusal.FOREIGN_ACTION;
        }
        if (watch.commandActiveAtBegin || CommandPresence.inCommand() || watch.commandAtBegin != CommandEntryCount.count()
                || watch.modCommandsAtBegin != CommandEntryCount.modCommands()) {
            UniversalContainerTracker.reportUnattributableAction(null, "Item move at an entity during command");
            return Refusal.COMMAND;
        }
        List<PhysicalInventoryActionCorrelator.Transfer> balanced =
                DirectStoreActions.balance(before, watch.playerBefore, after, playerAfter);
        if (balanced == null && watch.expected.mode() == GameType.CREATIVE) {
            // FU-338 (Owner D5): the scope's guards passed, so no other player's action and no ticket work ran in it.
            balanced = creativeBalance(CreativeStoreMoves.actor(player, false), watch.held,
                    readersUnchanged, vanillaBeforeTotals, watch.playerBefore, vanillaAfterTotals, playerAfter,
                    watch.creative == null ? Map.of() : watch.creative.changes());
        }
        if (balanced == null) return Refusal.UNBALANCED;
        List<PhysicalInventoryActionCorrelator.Transfer> transfers = balanced;
        if (transfers.isEmpty()) return Refusal.NO_CHANGE;
        return writeRows(player, watch.when, watch.location, transfers);
    }

    /**
     * 9141: closes a frame take's watch once and writes its one take when the sealed witness and every guard pass.
     * Called only from {@link FrameTakeWitness#exit}. Never throws.
     */
    static Refusal finishFrameTake(FrameWatch watch, FrameTakeWitness.Sealed witness) {
        if (watch == null || watch.ended) return null;
        watch.ended = true;
        Refusal refusal;
        try {
            refusal = recordFrameTake(watch, witness);
        } catch (Throwable failure) {
            warn("frame take", failure); // counted once, below
            refusal = Refusal.FAILED;
        }
        count(refusal);
        return refusal;
    }

    /**
     * 9141: a frame was emptied by a projectile that names a player, with no proof of its launch, or by a real player's
     * hit that is not their own attack packet (a mod's own packet): a gap, no row.
     */
    static void unprovenFrameTake(boolean shot) {
        try {
            count(shot ? Refusal.UNPROVEN_SHOT : Refusal.UNPROVEN_PUNCH);
            UniversalContainerTracker.reportUnattributableAction(null, shot
                    ? "Item frame emptied by an unproven shot" : "Item frame emptied by an unproven punch");
        } catch (Throwable failure) {
            warn("unproven frame take", failure);
        }
    }

    /**
     * 9141: the watched frame was emptied, but not by its own clear. A command that ran meanwhile may have written it
     * empty: a gap, no row. Nothing without a command.
     */
    static void commandInFrameTake(FrameWatch watch) {
        try {
            if (!CommandPresence.inCommand() && watch.commandAtBegin == CommandEntryCount.count()) return;
            UniversalContainerTracker.reportUnattributableAction(null, "Item frame emptied during command");
        } catch (Throwable failure) {
            warn("command in frame take", failure);
        }
    }

    /**
     * 9141: the one take of a sealed witness, in order: the witness consumed once, its identity and count, the exact
     * frame class, no command in the punch, the identity guards, then the shared tail (binding, policy, the counted capture gate last). The
     * witness alone decides the item and the count: no inventory, cursor or holder reading here.
     */
    static Refusal recordFrameTake(FrameWatch watch, FrameTakeWitness.Sealed witness) {
        if (witness == null || !witness.consume(watch)) return Refusal.NO_WITNESS;
        InventoryItemIdentity item = witness.item();
        long count = witness.count();
        if (item == null || count <= 0) return Refusal.BAD_WITNESS;
        if (!FRAME_TAKE_ENTITIES.contains(watch.entity.getClass())) return Refusal.NOT_A_FRAME;
        if (CommandPresence.inCommand() || watch.commandAtBegin != CommandEntryCount.count()) {
            UniversalContainerTracker.reportUnattributableAction(null, "Item frame take during command");
            return Refusal.COMMAND;
        }
        LiveFrameWorld now = new LiveFrameWorld(watch);
        Refusal world = watch.shot ? shotWorldGuards(watch.expected, now) : attackWorldGuards(watch.expected, now);
        if (world != null) return world;
        return writeRows(watch.player, watch.when, watch.location,
                List.of(new PhysicalInventoryActionCorrelator.Transfer(TransactionDirection.WITHDRAWAL, item, count)));
    }

    /**
     * The tail both routes share, in order: the binding still holds, the recording policy per direction, the counted
     * capture gate last, then one session and the rows handed once.
     */
    private static Refusal writeRows(ServerPlayer player, long when, PhysicalContainerLocationBinding location,
                                     List<PhysicalInventoryActionCorrelator.Transfer> transfers) {
        Optional<ContainerTarget> target = location.currentTarget();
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
            for (InventoryTransactionEvidence row : rows(when, player.getUUID(), name, session, transfers,
                    where, ContainerTransactionRecordingPolicy::enabled)) {
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()));
            }
        });
        return handed ? Refusal.RECORDED : Refusal.FAILED;
    }

    /** Uses the survival balance with the recorded skips, only when the per-mod readers' stacks stayed unchanged. */
    static List<PhysicalInventoryActionCorrelator.Transfer> creativeBalance(
            CreativeStoreMoves.Actor actor, ItemStack held, boolean readersUnchanged,
            Map<InventoryItemIdentity, Long> vanillaBefore, Map<InventoryItemIdentity, Long> playerBefore,
            Map<InventoryItemIdentity, Long> vanillaAfter, Map<InventoryItemIdentity, Long> playerAfter,
            Map<InventoryItemIdentity, Long> skips) {
        if (skips.isEmpty()) {
            CREATIVE_NOT_AUDITED.increment();
            return null;
        }
        if (!readersUnchanged) {
            CREATIVE_READER_CHANGED.increment();
            return null;
        }
        if (actor == null || actor.mode() != GameType.CREATIVE || !actor.admitted()
                || actor.removed() || !actor.onServerThread() || actor.otherActionOpen()) return null;
        var balanced = DirectStoreActions.balance(vanillaBefore, playerBefore, vanillaAfter,
                CreativeSkips.apply(playerAfter, skips));
        if (balanced == null) {
            var proof = CreativeStoreMoves.prove(actor, held, vanillaBefore, vanillaAfter, playerBefore, playerAfter,
                    item -> skips.getOrDefault(item, 0L) > 0);
            if (!proof.proven()) CREATIVE_REFUSALS.get(proof.outcome()).increment();
            else if (proof.transfer().direction() == TransactionDirection.DEPOSIT
                    && proof.transfer().quantity() > -skips.getOrDefault(proof.transfer().item(), 0L)) {
                CREATIVE_REFUSALS.get(CreativeStoreMoves.Outcome.OVER_COUNT).increment();
            }
        }
        return balanced;
    }

    /** Counted outcomes (tests and status). */
    static long counted(Refusal refusal) {
        return COUNTS.get(refusal).sum();
    }

    /** A creative watch's entity-side refusals by outcome (tests). */
    static long countedCreative(CreativeStoreMoves.Outcome outcome) {
        return CREATIVE_REFUSALS.get(outcome).sum();
    }

    /** Creative entity-side proofs refused because the watch recorded no skip (tests). */
    static long countedCreativeNotAudited() {
        return CREATIVE_NOT_AUDITED.sum();
    }

    /** Creative entity-side proofs refused because a per-mod reader's stacks changed in the click (tests). */
    static long countedCreativeReaderChanged() {
        return CREATIVE_READER_CHANGED.sum();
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
