package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.inventory.action.DestroyedTakes;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.action.TrashMoveWriter;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Snapshot;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.Rule;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * GF-DIRECTSTORE, part A: one right click (or the start of a left click) of a survival or creative player (FU-300,
 * Owner D5) on a block entity that moves items between their inventory and one plain item store of that block entity,
 * with no menu, writes its deposit and withdrawal rows (ML-4). It runs inside the GF-SCOPE use-on and start-destroy
 * scopes: {@link #begin} reads the stores when the scope opens, {@link #finish} reads them again when it closes, after
 * the game's call.
 *
 * <p>Rows only when every guard passes, in this order; any other case writes nothing (when in doubt, no row). At
 * begin: survival or creative only ({@link CreativeStoreMoves#admitsMode}; adventure and spectator never); the clicked
 * block entity is loaded and present; no live claim at its position (an exact
 * bridge or adapter owns it, Owner Q523); no loot table still to roll; no menu open; the exact 41-slot player
 * inventory; the stores, the inventory, the cursor and the location binding read. At close, from the scope: no claim
 * while the watch was open; no other player's nested action and no mod's later-tick ticket work (Advisor M1); no
 * item entity joined unless a generic use-on spill exactly balances the store's loss; no container, drop or pickup
 * row and no block row by another writer while the scope was open, and no GF-SCOPE row planned at the
 * clicked position (the observer runs first at the close); the clicked position not owned by a bridge; no block change
 * other than at the clicked position, none masked and none unchecked. From the world ({@link #worldGuards}): the same player, still in the game mode of begin, the same
 * inventory and menu and cursor; the same block entity object at the position, not removed, of the same Block; still
 * no loot table. Then exactly one changed store, proven (see {@link DirectStoreSources}), whose change the player's
 * inventory exactly balances (exact components, no cursor escrow) or, on a use-on click, balances exactly once
 * one listed vessel from the clicking hand that the click used up is set aside (E3, {@link #servingBalance})
 * or, for a creative player only, whose change
 * {@link CreativeStoreMoves#prove} proves on the store side (the game skips the hand's shrink, or deletes a take-out
 * into a full inventory), only at a block entity of an audited vanilla class ({@link #CREATIVE_PUT_STORES},
 * {@link #CREATIVE_DELETED_TAKE_STORES}; Advisor M1: every other block entity keeps the exact balance); the recording
 * policy per direction; and the counted capture gate last.</p>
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
        READER_CONFLICT,
        NO_HOLDER,
        FAR_STORE,
        READER_GONE,
        NOT_DESTROYED,
        FAILED
    }

    private static final Map<Refusal, LongAdder> COUNTS = new EnumMap<>(Refusal.class);

    static {
        for (Refusal refusal : Refusal.values()) COUNTS.put(refusal, new LongAdder());
    }

    /**
     * FU-300 C1 (Advisor M1): the block entities, by exact class (never a subclass), where a creative player's deposit
     * with no hand loss is accepted. Each is vanilla 1.21.1 (NeoForge 21.1.247 sources, read as text): its click puts
     * one copy of the held stack into the named field, the block entity's real store, through
     * {@code ItemStack.consumeAndReturn(1, player)}, whose {@code consume} skips the shrink for a player with infinite
     * materials (ItemStack.java:1061-1071).
     * <ul>
     *     <li>{@link ChiseledBookShelfBlockEntity}: {@code items} (ChiseledBookShelfBlockEntity.java:27, the list
     *     getItem reads, :87-88); ChiseledBookShelfBlock.java:159 {@code setItem(slot, stack.consumeAndReturn(1,
     *     player))}.</li>
     *     <li>{@link DecoratedPotBlockEntity}: {@code item} (DecoratedPotBlockEntity.java:30); DecoratedPotBlock.java:119
     *     {@code consumeAndReturn(1, player)}, then :122 {@code setTheItem} or :125 {@code grow(1)} of the stored
     *     stack.</li>
     *     <li>{@link JukeboxBlockEntity}: {@code item} (JukeboxBlockEntity.java:26); JukeboxPlayable.java:71
     *     {@code consumeAndReturn(1, player)}, :73 {@code setTheItem}.</li>
     *     <li>{@link LecternBlockEntity}: {@code book} (LecternBlockEntity.java:124); LecternBlock.java:176
     *     {@code setBook(stack.consumeAndReturn(1, entity))}.</li>
     *     <li>{@link CampfireBlockEntity}: {@code items} (CampfireBlockEntity.java:35); CampfireBlockEntity.java:168
     *     {@code items.set(i, stack.consumeAndReturn(1, entity))} in placeFood, called with the hand's stack
     *     (CampfireBlock.java:95, :98).</li>
     * </ul>
     * Every other block entity (any mod's, or a subclass of one of these) keeps the exact survival balance for a
     * creative player too: a creative put the hand does not show is then not logged there (KL).
     */
    static final Set<Class<?>> CREATIVE_PUT_STORES = Set.of(ChiseledBookShelfBlockEntity.class,
            DecoratedPotBlockEntity.class, JukeboxBlockEntity.class, LecternBlockEntity.class, CampfireBlockEntity.class);

    /**
     * FU-300 C1 (Advisor M1): the block entities, by exact class, where a creative player's take-out with no gain into
     * a full inventory is accepted. {@link ChiseledBookShelfBlockEntity} only: ChiseledBookShelfBlock.java:166 takes the
     * book out of {@code items} (ChiseledBookShelfBlockEntity.java:92-94) and :171 gives it through
     * {@code Inventory.add}, which for a player with infinite materials deletes a stack none of which fits and returns
     * true (Inventory.java:248-250 for a damaged stack, :265-267 otherwise), so :172's drop does not run. The other put
     * stores give nothing to the player by a click: the record pops out as an item entity (JukeboxBlockEntity.java:57-59,
     * logged as the clicking player's withdrawal in either game mode when {@link #acceptSpill} accepts the spill and
     * {@link #spillBalance} balances it; an unaccepted spill keeps the ITEM_DROPPED fault, and an accepted one that
     * does not balance is UNBALANCED), the lectern's book leaves through its menu (LecternBlock.java:291), and the pot
     * and the campfire have no take-out click (DecoratedPotBlock.java:157-162).
     */
    static final Set<Class<?>> CREATIVE_DELETED_TAKE_STORES = Set.of(ChiseledBookShelfBlockEntity.class);

    /**
     * FU-300 C1 (own check NIT-2): why a creative watch's store-side proof gave no row, by {@link CreativeStoreMoves}
     * outcome; {@link #CREATIVE_NOT_AUDITED} counts a block entity outside the audited classes. Each is also counted
     * UNBALANCED, except when {@link #acceptSpill} accepted the watch's spill: {@link #spillBalance} then decides the
     * click after this count, UNBALANCED only when the spill does not balance; so a creative jukebox eject is counted
     * here and, when its spill balances, still logged as the clicking player's withdrawal.
     */
    private static final Map<CreativeStoreMoves.Outcome, LongAdder> CREATIVE_REFUSALS =
            new EnumMap<>(CreativeStoreMoves.Outcome.class);
    private static final LongAdder CREATIVE_NOT_AUDITED = new LongAdder();

    static {
        for (CreativeStoreMoves.Outcome outcome : CreativeStoreMoves.Outcome.values()) {
            CREATIVE_REFUSALS.put(outcome, new LongAdder());
        }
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
    enum BeginRefusal { NOT_IN_LEVEL, GAME_MODE, NOT_LOADED, NO_BLOCK_ENTITY, LOOT_PENDING, MENU_OPEN, INVENTORY }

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
        return beginGuards(view, false);
    }

    private static BeginRefusal beginGuards(BeginView view, boolean bareCloth) {
        if (!view.inLevel()) return BeginRefusal.NOT_IN_LEVEL;
        if (!CreativeStoreMoves.admitsMode(view.mode())) return BeginRefusal.GAME_MODE;
        if (!view.chunkLoaded()) return BeginRefusal.NOT_LOADED;
        if (!bareCloth && (view.blockEntity() == null || view.blockEntityRemoved())) return BeginRefusal.NO_BLOCK_ENTITY;
        // A loot table still to roll: reading a store would roll it; never read.
        if (view.lootPending()) return BeginRefusal.LOOT_PENDING;
        if (!view.menuIsInventoryMenu()) return BeginRefusal.MENU_OPEN;
        if (view.inventoryClass() != Inventory.class || view.inventorySize() != PLAYER_SLOTS) {
            return BeginRefusal.INVENTORY;
        }
        return null;
    }

    /**
     * What the watch saw at begin, compared by identity at its close ({@link #worldGuards}); {@code mode} is the
     * player's game mode at begin (survival or creative).
     */
    record Expected(Object level, GameType mode, Object inventory, Object menu, ItemStack cursor, Object blockEntity,
                    Block block) {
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
     * in the game mode of begin (a switch between survival and creative, or to any other mode, inside the action
     * refuses), with the same inventory object; the same menu and cursor; the chunk loaded and the very block entity
     * object seen at begin at the position (a replaced object, the Cobblemon lectern's case, refuses), not removed,
     * of the same Block in the level and in the block entity; still no loot table to roll.
     */
    static Refusal worldGuards(Expected expected, WorldView now) {
        if (now.playerRemoved() || now.playerLevel() != expected.level()) return Refusal.PLAYER_CHANGED;
        GameType mode = now.mode();
        if (mode != expected.mode() || !CreativeStoreMoves.admitsMode(mode)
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
        /** With expected, layout and before: set at begin, and set again once only by bindClothHolder. */
        BlockEntity blockEntity;
        final Block block;
        final Inventory inventory;
        final AbstractContainerMenu menu;
        Expected expected;
        DirectStoreSources.Layout layout;
        List<DirectStoreSources.Reading> before;
        final Map<InventoryItemIdentity, Long> playerBefore;
        /** A copy of the scope's hand's stack at begin (FU-300: a creative deposit's held stack). */
        final ItemStack held;
        final PhysicalContainerLocationBinding location;
        final BlockPos clicked;
        final DirectStoreReaders.Answer answer;
        final DirectStoreReaders.Store readerBefore;
        final Optional<ContainerTarget> target0;
        final String blockId;
        final String blockName;
        final String blockTranslationKey;
        final boolean useOn;
        McjtylibModuleInstallActions.Witness moduleInstall;
        final Spills spills = new Spills();
        FrameStore frameStore;
        LecternTakes.AmendmentsTake amendmentsTake;
        final long commandAtBegin;
        boolean chickenNestCommandAtBegin;
        final ContainerTarget bareClothTarget;
        final AuditBlockLocations.Frame clothFrame;
        TurbineRotorActions.Witness rotor;
        StovePlacement stove;
        AltarUse altar;
        MysticalPedestalUse mysticalPedestal;
        ClothUse clothUse;
        boolean clothUseSeen;
        boolean spillAccepted;
        boolean vanishing;
        final long when = System.currentTimeMillis();
        boolean ended;

        Watch(DirectStoreClaims.Watch claims, ServerPlayer player, ServerLevel level, BlockPos position,
              BlockEntity blockEntity, Block block, GameType mode, Inventory inventory, AbstractContainerMenu menu,
              ItemStack cursor, DirectStoreSources.Layout layout, List<DirectStoreSources.Reading> before,
              Map<InventoryItemIdentity, Long> playerBefore, ItemStack held,
              PhysicalContainerLocationBinding location, BlockPos clicked, DirectStoreReaders.Answer answer,
              ContainerTarget nativeTarget, boolean useOn) {
            this(claims, player, level, position, blockEntity, block, mode, inventory, menu, cursor, layout, before,
                    playerBefore, held, location, clicked, answer, nativeTarget, useOn, 0, false, null);
        }

         Watch(DirectStoreClaims.Watch claims, ServerPlayer player, ServerLevel level, BlockPos position,
              BlockEntity blockEntity, Block block, GameType mode, Inventory inventory, AbstractContainerMenu menu,
              ItemStack cursor, DirectStoreSources.Layout layout, List<DirectStoreSources.Reading> before,
              Map<InventoryItemIdentity, Long> playerBefore, ItemStack held,
              PhysicalContainerLocationBinding location, BlockPos clicked, DirectStoreReaders.Answer answer,
              ContainerTarget nativeTarget, boolean useOn, long commandAtBegin, boolean bareCloth,
              AuditBlockLocations.Frame clothFrame) {
            this.claims = claims;
            this.player = player;
            this.level = level;
            this.position = position;
            this.blockEntity = blockEntity;
            this.block = block;
            this.inventory = inventory;
            this.menu = menu;
            this.expected = new Expected(level, mode, inventory, menu, cursor, blockEntity, block);
            this.layout = layout;
            this.before = before;
            this.playerBefore = playerBefore;
            this.held = held;
            this.location = location;
            this.clicked = clicked;
            this.answer = answer;
            this.readerBefore = answer == null ? null : answer.store();
            this.target0 = location == null || (answer == null && clothFrame == null)
                    ? Optional.empty() : location.currentTarget();
            this.bareClothTarget = bareCloth ? nativeTarget : null;
            this.clothFrame = clothFrame;
            this.commandAtBegin = commandAtBegin;
            this.blockId = answer == null ? null : BuiltInRegistries.BLOCK.getKey(block).toString();
            this.blockName = answer == null ? null : nativeTarget.label();
            this.blockTranslationKey = answer == null ? null : block.getDescriptionId();
            this.useOn = useOn;
        }

        /**
         * A proven first put on a bare cloth: the cloth had no holder at begin, so the watch takes the holder Create
         * made during the use, with the layout and empty store the hook read at its head. The close's guards and
         * reads then run on that holder exactly as on any other watched block entity.
         */
        void bindClothHolder(BlockEntity holder, DirectStoreSources.Layout headLayout,
                             List<DirectStoreSources.Reading> headStore) {
            this.blockEntity = holder;
            this.layout = headLayout;
            this.before = headStore;
            this.expected = new Expected(expected.level(), expected.mode(), expected.inventory(), expected.menu(),
                    expected.cursor(), holder, expected.block());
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

    private static final String CLOTH_BLOCK = "com.simibubi.create.content.logistics.tableCloth.TableClothBlock";
    private static final String CLOTH_HOLDER = CLOTH_BLOCK + "Entity";

    private static boolean isClothHolder(BlockEntity holder) {
        return holder != null && holder.getClass().getName().equals(CLOTH_HOLDER);
    }

    private static boolean clothState(BlockState state, boolean hasHolder) {
        if (!state.getBlock().getClass().getName().equals(CLOTH_BLOCK)) return false;
        for (var property : state.getProperties()) {
            if (property instanceof BooleanProperty flag && flag.getName().equals("entity")) {
                return state.getValue(flag) == hasHolder;
            }
        }
        return false;
    }

    private static final ThreadLocal<Watch> USE_ON_WATCH = new ThreadLocal<>();

    private static final class StovePlacement {
        final InteractionHand hand;
        final DirectStoreSources.StoveStore before;
        boolean seen;
        boolean repeated;
        boolean command;
        boolean nativeOpen;
        boolean confirmed;
        int cell = -1;
        ItemStack written;

        StovePlacement(InteractionHand hand, DirectStoreSources.StoveStore before) {
            this.hand = hand;
            this.before = before;
            this.command = CommandPresence.inCommand();
        }

        boolean commandTainted(Watch watch) {
            return command || CommandPresence.inCommand() || watch.commandAtBegin != CommandEntryCount.count();
        }
    }

    /**
     * Brackets the pinned Stove's placeFood invocation from native tryToPlaceFoodItem.
     * The hook supplies the handler captured at construction and invokes this only at that native call.
     * The original game operation runs once, including when evidence gathering fails.
     */
    public static boolean observeStovePlacement(BlockEntity holder, Entity actor, ItemStack supplied,
                                                ItemStackHandler constructedBacking, BooleanSupplier original) {
        Watch watch = USE_ON_WATCH.get();
        StovePlacement stove = watch == null || watch.ended ? null : watch.stove;
        boolean observing = false;
        if (stove != null && holder == watch.blockEntity && actor == watch.player) {
            try {
                observing = openStovePlacement(watch, stove, supplied, constructedBacking);
            } catch (Throwable failure) {
                warn("start stove placement", failure);
            }
        }
        boolean placed;
        if (observing) stove.nativeOpen = true;
        try {
            placed = original.getAsBoolean();
        } finally {
            if (observing) stove.nativeOpen = false;
        }
        if (observing) {
            try {
                stove.command |= CommandPresence.inCommand();
                if (placed && !stove.repeated && !stove.commandTainted(watch)) {
                    confirmStovePlacement(watch, stove, supplied);
                }
            } catch (Throwable failure) {
                warn("confirm stove placement", failure);
            }
        }
        return placed;
    }

    /** Receives the exact stack after the setter inside the pinned native placeFood call has returned. */
    public static void noteStoveCell(ItemStackHandler backing, int cell, ItemStack stack) {
        Watch watch = USE_ON_WATCH.get();
        StovePlacement stove = watch == null || watch.ended ? null : watch.stove;
        if (stove == null || !stove.nativeOpen) return;
        if (stove.written != null || stove.before.backing() != backing || stove.cell != cell || stack == null) {
            stove.repeated = true;
        } else {
            stove.written = stack;
        }
    }

    private static boolean openStovePlacement(Watch watch, StovePlacement stove, ItemStack supplied,
                                              ItemStackHandler constructedBacking)
            throws DirectStoreSources.Unreadable {
        if (stove.seen) {
            stove.repeated = true;
            return false;
        }
        stove.seen = true;
        stove.command |= CommandPresence.inCommand();
        if (stove.commandTainted(watch) || stove.hand == null || watch.held.isEmpty() || stove.before == null
                || stove.before.backing() != constructedBacking
                || PlayerActionScopes.useOnPlayerAt(watch.level, watch.position) != watch.player) return false;
        var store = liveStoveStore(watch);
        if (!stove.before.sameBacking(store)) return false;
        var hand = watch.player.getItemInHand(stove.hand);
        boolean creative = watch.expected.mode() == GameType.CREATIVE;
        if (!ItemStack.matches(watch.held, hand) || !ItemStack.matches(watch.held, supplied)
                || (creative ? supplied == hand : supplied != hand)
                || creative != watch.player.getAbilities().instabuild) return false;

        var before = stove.before.reading();
        var atNative = store.reading();
        for (int slot = 0; slot < before.copies().size(); slot++) {
            if (before.refs().get(slot) != atNative.refs().get(slot)
                    || !ItemStack.matches(before.copies().get(slot), atNative.copies().get(slot))) return false;
            if (stove.cell == -1 && before.copies().get(slot).isEmpty()) stove.cell = slot;
        }
        return stove.cell != -1;
    }

    private static void confirmStovePlacement(Watch watch, StovePlacement stove, ItemStack supplied)
            throws DirectStoreSources.Unreadable {
        var store = liveStoveStore(watch);
        if (!stove.before.sameBacking(store) || stove.written == null
                || PlayerActionScopes.useOnPlayerAt(watch.level, watch.position) != watch.player
                || !ItemStack.matches(watch.held.copyWithCount(watch.held.getCount() - 1), supplied)
                || !ItemStack.matches(stoveHandAfter(watch), watch.player.getItemInHand(stove.hand))) return;

        var before = stove.before.reading();
        var after = store.reading();
        for (int slot = 0; slot < before.copies().size(); slot++) {
            if (slot == stove.cell) {
                if (after.refs().get(slot) != stove.written || stove.written == supplied
                        || !ItemStack.matches(watch.held.copyWithCount(1), after.copies().get(slot))) return;
            } else if (before.refs().get(slot) != after.refs().get(slot)
                    || !ItemStack.matches(before.copies().get(slot), after.copies().get(slot))) return;
        }
        stove.confirmed = true;
    }

    private static ItemStack stoveHandAfter(Watch watch) {
        return watch.expected.mode() == GameType.CREATIVE ? watch.held
                : watch.held.copyWithCount(watch.held.getCount() - 1);
    }

    private static DirectStoreSources.StoveStore liveStoveStore(Watch watch) throws DirectStoreSources.Unreadable {
        if (!watch.level.hasChunkAt(watch.position) || watch.blockEntity.getLevel() != watch.level
                || !watch.position.equals(watch.blockEntity.getBlockPos()) || watch.blockEntity.isRemoved()
                || watch.level.getBlockEntity(watch.position) != watch.blockEntity
                || watch.level.getBlockState(watch.position).getBlock() != watch.block) return null;
        return DirectStoreSources.stoveStore(watch.block, watch.blockEntity);
    }

    private static List<PhysicalInventoryActionCorrelator.Transfer> stoveBalance(Watch watch)
            throws DirectStoreSources.Unreadable {
        var stove = watch.stove;
        if (watch.spillAccepted || !stove.confirmed || stove.repeated
                || !ItemStack.matches(stoveHandAfter(watch), watch.player.getItemInHand(stove.hand))) return null;
        var store = liveStoveStore(watch);
        if (!stove.before.sameBacking(store)
                || store.reading().refs().get(stove.cell) != stove.written
                || !ItemStack.matches(watch.held.copyWithCount(1), store.reading().copies().get(stove.cell))
                || store.reading().refs().stream().filter(stack -> stack == stove.written).count() != 1) return null;
        Map<InventoryItemIdentity, Long> placed = Map.of(InventoryItemIdentity.of(stove.written), 1L);
        var playerAfter = playerTotals(watch.inventory);
        if (watch.expected.mode() != GameType.CREATIVE) {
            return balance(Map.of(), watch.playerBefore, placed, playerAfter);
        }
        var proof = CreativeStoreMoves.prove(CreativeStoreMoves.actor(watch.player, false), watch.held,
                Map.of(), placed, watch.playerBefore, playerAfter, item -> false);
        return proof.proven() ? List.of(proof.transfer()) : null;
    }

    private static Refusal stoveCommandRefusal(Watch watch) {
        if (watch.stove == null || !watch.stove.seen || !watch.stove.commandTainted(watch)) return null;
        UniversalContainerTracker.reportUnattributableAction(null, "Farmer's Delight Stove put during command");
        return Refusal.BLOCK_CHANGED;
    }

    public static boolean hasClothWatch() {
        return PlayerActionScopes.scopeOpenOnThread() && USE_ON_WATCH.get() != null;
    }

    /** The Create hook joins only this thread's watch, at the holder's actual cell. */
    public static ClothUse openClothUse(BlockEntity holder, Player actor, BlockPos hit) {
        Watch watch = USE_ON_WATCH.get();
        if (watch == null || watch.ended || holder.getLevel() != watch.level
                || !watch.position.equals(holder.getBlockPos()) || !watch.position.equals(hit)) return null;
        return new ClothUse(watch, holder, actor);
    }

    public record ClothMoment(boolean shop, List<ItemStack> items, ItemStack hand, BlockEntity atCell,
                              boolean removed, BlockState state, boolean commandCredit, boolean commandPresence,
                              long commandCount) {
    }

    public static final class ClothUse {
        private final Watch watch;
        private final BlockEntity holder;
        private final Player actor;
        private ClothMoment head;
        private ClothMoment tail;
        private DirectStoreSources.Layout layout;
        private List<DirectStoreSources.Reading> headStore;

        private ClothUse(Watch watch, BlockEntity holder, Player actor) {
            this.watch = watch;
            this.holder = holder;
            this.actor = actor;
        }

        public void atHead(boolean shop, List<ItemStack> items) {
            head = snapshot(shop, items);
            if (watch.bareClothTarget != null && isClothHolder(holder) && !shop && head.atCell() == holder) {
                try {
                    layout = DirectStoreSources.cachedLayout(holder.getClass(), BlockEntity.class);
                    headStore = DirectStoreSources.read(holder, layout);
                } catch (DirectStoreSources.Unreadable unreadable) {
                    headStore = null;
                }
            }
        }

        public void atReturn(boolean shop, List<ItemStack> items) {
            tail = snapshot(shop, items);
        }

        private ClothMoment snapshot(boolean shop, List<ItemStack> items) {
            return new ClothMoment(shop, items.stream().map(ItemStack::copy).toList(), actor.getMainHandItem().copy(),
                    watch.level.getBlockEntity(watch.position), holder.isRemoved(), watch.level.getBlockState(watch.position),
                    CommandCreditGuard.active(), CommandPresence.inCommand(), CommandEntryCount.count());
        }
    }

    /** A missing return or a second use makes the witness unusable for either special transition. */
    public static void noteClothUse(ClothUse use) {
        Watch watch = USE_ON_WATCH.get();
        if (watch != use.watch || watch.ended) return;
        if (watch.clothUseSeen || use.head == null || use.tail == null) {
            watch.clothUse = null;
        } else {
            watch.clothUse = use;
        }
        watch.clothUseSeen = true;
    }

    private static final String CATACLYSM = "com.github.L_Ender.cataclysm.";
    private static final StackWalker ALTAR_POP_CALLER = StackWalker.getInstance();
    private static final String BLOCK_USE_DESCRIPTOR =
            "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;"
            + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;";
    private static final String POSITIONAL_POP_DESCRIPTOR =
            "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V";

    private enum AltarKind {
        FIRE("AltarOfFire_Block_Entity"),
        ABYSS("AltarOfAbyss_Block_Entity"),
        AMETHYST("AltarOfAmethyst_Block_Entity");

        final String holderClass;

        AltarKind(String holderClass) {
            this.holderClass = CATACLYSM + "blockentities." + holderClass;
        }

        static AltarKind of(Block block) {
            return switch (block.getClass().getName()) {
                case CATACLYSM + "blocks.Altar_Of_Fire_Block" -> FIRE;
                case CATACLYSM + "blocks.Altar_Of_Abyss_Block" -> ABYSS;
                case CATACLYSM + "blocks.Altar_Of_Amethyst_Block" -> AMETHYST;
                default -> null;
            };
        }

        Field backingField(Watch watch) {
            if (!watch.blockEntity.getClass().getName().equals(holderClass) || watch.layout == null
                    || watch.layout.candidates().size() != 1 || altarSlot(watch.before) == null) return null;
            Field field = watch.layout.candidates().getFirst().field();
            boolean handler = this == AMETHYST;
            return field.getDeclaringClass() == watch.blockEntity.getClass() && Modifier.isPrivate(field.getModifiers())
                    && field.getName().equals(handler ? "inventory" : "items")
                    && field.getType() == (handler ? ItemStackHandler.class : NonNullList.class)
                    ? field : null;
        }
    }

    private static ItemStack altarSlot(List<DirectStoreSources.Reading> readings) {
        if (readings == null || readings.size() != 1) return null;
        var reading = readings.getFirst();
        return reading.proven() && reading.copies().size() == 1 ? reading.copies().getFirst() : null;
    }

    /** Proof of one committed native useItemOn, bracketed by the packet watch's own snapshots. */
    static final class AltarUse {
        private final AltarKind kind;
        private final InteractionHand hand;
        private final Field field;
        private final Object backing;
        private final int selected;
        private final boolean commandAtEntry;
        private boolean seen;
        private boolean repeated;
        private ItemStack slotAfter;
        private ItemStack handAfter;
        private Map<InventoryItemIdentity, Long> inventoryAfter;
        private int spillsAfter;
        private boolean observing;
        private boolean commandSeen;
        private ItemEntity ejection;

        private AltarUse(Watch watch, AltarKind kind, InteractionHand hand) throws IllegalAccessException {
            this.kind = kind;
            this.hand = hand;
            this.field = kind.backingField(watch);
            this.backing = field == null ? null : field.get(watch.blockEntity);
            this.selected = watch.inventory.selected;
            this.commandAtEntry = frameCommandActive();
        }

        static AltarUse capture(Watch watch, InteractionHand hand) throws IllegalAccessException {
            AltarKind kind = AltarKind.of(watch.block);
            return kind == null ? null : new AltarUse(watch, kind, hand);
        }

        boolean enter(Watch watch, BlockState state, ItemStack stack, InteractionHand usedHand, boolean admitted)
                throws IllegalAccessException, DirectStoreSources.Unreadable {
            noteCommand();
            if (seen) {
                repeated = true;
                return false;
            }
            seen = true;
            if (!admitted || usedHand == null || usedHand != hand || state.getBlock() != watch.block
                    || !watch.level.hasChunkAt(watch.position) || watch.level.getBlockState(watch.position) != state
                    || watch.spills.overflowed || !watch.spills.entries.isEmpty()
                    || !ItemStack.matches(watch.held, stack) || !ItemStack.matches(watch.held, hand(watch))
                    || !samePlayerAndStore(watch)) return false;
            if (kind != AltarKind.AMETHYST
                    && (watch.player.isShiftKeyDown() || watch.held.getItem() == watch.block.asItem())) return false;
            ItemStack current = altarSlot(DirectStoreSources.read(watch.blockEntity, watch.layout));
            observing = current != null && ItemStack.matches(altarSlot(watch.before), current)
                    && watch.playerBefore.equals(playerTotals(watch.inventory));
            return observing;
        }

        /** Command presence seen at entry, use or join is kept until close. */
        private void noteCommand() {
            if (frameCommandActive() || CommandCreditGuard.active()) commandSeen = true;
        }

        /**
         * Keeps only the altar's own native pop: inside the observed call, at the exact clicked cell, from the pinned
         * popResource in this altar's useItemOn, before the slot is cleared. Every other join is masked.
         */
        boolean ownsJoin(Watch watch, ItemEntity item, Object level, BlockPos cell)
                throws IllegalAccessException, DirectStoreSources.Unreadable {
            noteCommand();
            if (commandSeen || kind == AltarKind.AMETHYST || !observing || ejection != null || item == null
                    || level != watch.level || item.level() != watch.level || !watch.position.equals(cell)
                    || !samePlayerAndStore(watch) || !nativePop(watch)) return false;
            ItemStack before = altarSlot(watch.before);
            ItemStack current = altarSlot(DirectStoreSources.read(watch.blockEntity, watch.layout));
            if (before == null || before.isEmpty() || current == null || !ItemStack.matches(before, current)
                    || !ItemStack.matches(before, item.getItem())) return false;
            ejection = item;
            return true;
        }

        /**
         * The innermost entity add must come directly from the positional pop in this altar's item-use method.
         *
         * <p>The add frame is {@code ServerLevel}'s, or the class of the watch's own level (a level type that is not
         * {@code ServerLevel} itself, such as the test harness's), with the exact {@code (Entity)Z} descriptor; only
         * {@code Block.popResource} frames may follow it, then this altar's own {@code useItemOn}. This fails closed:
         * when another frame wraps {@code popResource} (another mod's mixin, say) or {@code useItemOn}, that frame
         * breaks the chain, the join is masked and the take logs no row (the existing attribution gap), never a row
         * credited to the wrong player.</p>
         */
        private static boolean nativePop(Watch watch) {
            String altarBlock = watch.block.getClass().getName();
            return ALTAR_POP_CALLER.walk(frames -> {
                var chain = frames.dropWhile(frame -> !frame.getMethodName().equals("addFreshEntity")).iterator();
                if (!chain.hasNext()) return false;
                var add = chain.next();
                if ((!add.getClassName().equals(ServerLevel.class.getName())
                        && !add.getClassName().equals(watch.level.getClass().getName()))
                        || !add.getDescriptor().equals("(Lnet/minecraft/world/entity/Entity;)Z")) return false;
                boolean positionalPop = false;
                while (chain.hasNext()) {
                    var frame = chain.next();
                    if (!frame.getClassName().equals(Block.class.getName())
                            || !frame.getMethodName().equals("popResource")) {
                        return positionalPop && frame.getClassName().equals(altarBlock)
                                && frame.getMethodName().equals("useItemOn")
                                && frame.getDescriptor().equals(BLOCK_USE_DESCRIPTOR);
                    }
                    positionalPop |= frame.getDescriptor().equals(POSITIONAL_POP_DESCRIPTOR);
                }
                return false;
            });
        }

        /** The same admitted, live entity still holds the moved stack at the clicked cell when the watch closes. */
        private boolean ejected(Watch watch, ItemStack moved) {
            ItemEntity item = ejection;
            return item != null && item.isAddedToLevel() && !item.isRemoved() && item.level() == watch.level
                    && watch.level.getEntity(item.getUUID()) == item && watch.position.equals(item.blockPosition())
                    && ItemStack.matches(moved, item.getItem());
        }

        void complete(Watch watch, ItemInteractionResult result, boolean admitted)
                throws IllegalAccessException, DirectStoreSources.Unreadable {
            observing = false;
            noteCommand();
            if (repeated || !admitted || result != ItemInteractionResult.SUCCESS || watch.spills.overflowed
                    || !samePlayerAndStore(watch)) return;
            var slot = altarSlot(DirectStoreSources.read(watch.blockEntity, watch.layout));
            if (slot == null) return;
            handAfter = hand(watch).copy();
            inventoryAfter = playerTotals(watch.inventory);
            spillsAfter = watch.spills.entries.size();
            slotAfter = slot;
        }

        private boolean samePlayerAndStore(Watch watch) throws IllegalAccessException {
            return backing != null && worldGuards(watch.expected, new LiveWorld(watch)) == null
                    && watch.blockEntity.getLevel() == watch.level
                    && watch.player.isCreative() == (watch.expected.mode() == GameType.CREATIVE)
                    && (hand != InteractionHand.MAIN_HAND || watch.inventory.selected == selected)
                    && field.get(watch.blockEntity) == backing;
        }

        private boolean storeChanged(Watch watch) throws IllegalAccessException, DirectStoreSources.Unreadable {
            if (!samePlayerAndStore(watch)) return false;
            var current = altarSlot(DirectStoreSources.read(watch.blockEntity, watch.layout));
            return current != null && !ItemStack.matches(altarSlot(watch.before), current);
        }

        private ItemStack hand(Watch watch) {
            return watch.player.getItemInHand(hand);
        }

        private List<PhysicalInventoryActionCorrelator.Transfer> balance(Watch watch,
                List<DirectStoreSources.Reading> after, Map<InventoryItemIdentity, Long> playerAfter,
                List<PhysicalInventoryActionCorrelator.Transfer> ordinary) throws IllegalAccessException {
            ItemStack closedSlot = altarSlot(after);
            if (repeated || slotAfter == null || closedSlot == null || !samePlayerAndStore(watch)
                    || watch.spills.overflowed || watch.spills.entries.size() != spillsAfter
                    || !ItemStack.matches(slotAfter, closedSlot)
                    || !ItemStack.matches(handAfter, hand(watch)) || !inventoryAfter.equals(playerAfter)) return null;

            ItemStack before = altarSlot(watch.before);
            boolean creative = watch.expected.mode() == GameType.CREATIVE;
            boolean amethyst = kind == AltarKind.AMETHYST;
            ItemStack moved;
            ItemStack expectedHand;
            TransactionDirection direction;
            boolean spill = !amethyst && !before.isEmpty();
            if (watch.spillAccepted != spill || spillsAfter != (spill ? 1 : 0) || spill != (ejection != null)) return null;
            if (before.isEmpty()) {
                if (watch.held.isEmpty() || slotAfter.isEmpty()) return null;
                // The pinned handler limits the insertion to the offered item's component-aware maximum.
                int count = amethyst ? Math.min(watch.held.getCount(), watch.held.getMaxStackSize()) : 1;
                if (!ItemStack.matches(watch.held.copyWithCount(count), slotAfter)) return null;
                moved = slotAfter;
                direction = TransactionDirection.DEPOSIT;
                expectedHand = creative ? watch.held
                        : watch.held.copyWithCount(watch.held.getCount() - moved.getCount());
            } else {
                if (amethyst && !watch.held.isEmpty()) return null;
                int count = amethyst ? Math.min(before.getCount(), before.getMaxStackSize()) : before.getCount();
                if (!ItemStack.matches(before.copyWithCount(before.getCount() - count), slotAfter)) return null;
                moved = before.copyWithCount(count);
                direction = TransactionDirection.WITHDRAWAL;
                expectedHand = amethyst && !creative ? moved : watch.held;
            }
            if (!ItemStack.matches(expectedHand, handAfter)) return null;
            var transfer = new PhysicalInventoryActionCorrelator.Transfer(
                    direction, InventoryItemIdentity.of(moved), moved.getCount());
            var exact = List.of(transfer);
            // The shared spill balance still checks custody after this exact native ejection is admitted.
            if (spill) {
                return ItemStack.matches(moved, watch.spills.entries.getFirst().stack()) && ejected(watch, moved)
                        ? exact : null;
            }
            if (!creative) return exact.equals(ordinary) ? ordinary : null;
            return watch.playerBefore.equals(playerAfter) ? exact : null;
        }
    }

    static final class MysticalPedestalUse {
        final InteractionHand hand;
        private final DirectStoreSources.MysticalPedestal kind;
        private final OwnedBackingProof.Leaf backing;
        private final ItemStack stored;
        private final List<ItemStack> inventory;
        private final int selected;
        private boolean commandSeen;
        private boolean seen;
        private boolean invalid;
        private boolean observing;
        private boolean complete;
        private ItemEntity offered;
        private ItemEntity admitted;
        private boolean joined;
        private BlockPos spawnCell;

        MysticalPedestalUse(Watch watch, DirectStoreSources.MysticalPedestal kind, InteractionHand hand)
                throws ReflectiveOperationException {
            this.kind = kind;
            this.hand = hand;
            this.backing = kind.backing(watch.block, watch.blockEntity, watch.layout);
            this.stored = backing == null ? ItemStack.EMPTY : backing.read(0).copy();
            this.selected = watch.inventory.selected;
            this.inventory = new ArrayList<>(PLAYER_SLOTS);
            for (int cell = 0; cell < PLAYER_SLOTS; cell++) inventory.add(watch.inventory.getItem(cell).copy());
            noteCommand();
        }

        void noteCommand() {
            commandSeen |= CommandPresence.inCommand() || CommandCreditGuard.active();
        }

        void commandAtScopeEntry(boolean present, boolean enteredBeforeWatch) {
            commandSeen |= present || enteredBeforeWatch;
        }

        boolean commandTainted(Watch watch) {
            noteCommand();
            return commandSeen || watch.commandAtBegin != CommandEntryCount.count();
        }

        boolean storeChanged(Watch watch) throws ReflectiveOperationException {
            return current(watch) && !ItemStack.matches(stored, backing.read(0));
        }

        private boolean current(Watch watch) throws ReflectiveOperationException {
            if (backing == null || worldGuards(watch.expected, new LiveWorld(watch)) != null
                    || watch.blockEntity.getLevel() != watch.level || !watch.position.equals(watch.blockEntity.getBlockPos())
                    || watch.player.isCreative() != (watch.expected.mode() == GameType.CREATIVE)
                    || watch.inventory.selected != selected) return false;
            var now = kind.backing(watch.block, watch.blockEntity, watch.layout);
            return now != null && now.identity() == backing.identity()
                    && now.contentsIdentity() == backing.contentsIdentity();
        }

        private boolean inventoryMatches(Watch watch, ItemStack handStack) {
            int handCell = hand == InteractionHand.MAIN_HAND ? selected : PLAYER_SLOTS - 1;
            for (int cell = 0; cell < PLAYER_SLOTS; cell++) {
                ItemStack expected = cell == handCell ? handStack : inventory.get(cell);
                if (!ItemStack.matches(expected, watch.inventory.getItem(cell))) return false;
            }
            return ItemStack.matches(handStack, watch.player.getItemInHand(hand));
        }

        boolean enter(Watch watch, BlockState state, ItemStack stack, InteractionHand usedHand, boolean admittedUse)
                throws ReflectiveOperationException {
            noteCommand();
            if (seen) {
                invalid = true;
                return false;
            }
            seen = true;
            observing = admittedUse && hand != null && usedHand == hand && state.getBlock() == watch.block
                    && current(watch) && watch.level.getBlockState(watch.position) == state
                    && ItemStack.matches(watch.held, stack) && inventoryMatches(watch, watch.held)
                    && ItemStack.matches(stored, backing.read(0))
                    && !watch.spills.overflowed && watch.spills.entries.isEmpty();
            return observing;
        }

        boolean offer(Watch watch, Entity entity, BlockState state) throws ReflectiveOperationException {
            noteCommand();
            if (!observing || invalid || offered != null || admitted != null || commandTainted(watch)
                    || state.getBlock() != watch.block || !current(watch)
                    || watch.level.getBlockState(watch.position) != state || !backing.read(0).isEmpty()
                    || stored.isEmpty() || !(entity instanceof ItemEntity item)
                    || item.level() != watch.level || item.isAddedToLevel() || item.isRemoved()
                    || watch.level.getEntity(item.getUUID()) != null
                    || item.getX() != watch.player.getX() || item.getY() != watch.player.getY()
                    || item.getZ() != watch.player.getZ() || !ItemStack.matches(stored, item.getItem())) {
                invalid = true;
                return false;
            }
            offered = item;
            spawnCell = item.blockPosition().immutable();
            return true;
        }

        boolean ownsJoin(Watch watch, ItemEntity item, Object level, BlockPos cell) {
            noteCommand();
            if (invalid || commandTainted(watch) || joined || offered == null || item != offered || level != watch.level
                    || item.level() != watch.level || !spawnCell.equals(cell)
                    || !ItemStack.matches(stored, item.getItem())) return false;
            joined = true;
            return true;
        }

        void cancelJoin() {
            invalid = true;
        }

        void endAdd(boolean accepted) {
            if (accepted && joined) admitted = offered;
            offered = null;
            noteCommand();
        }

        private boolean ejected(Watch watch) {
            return admitted != null && admitted.isAddedToLevel() && !admitted.isRemoved()
                    && admitted.level() == watch.level && watch.level.getEntity(admitted.getUUID()) == admitted
                    && spawnCell.equals(admitted.blockPosition()) && ItemStack.matches(stored, admitted.getItem());
        }

        void complete(Watch watch, ItemInteractionResult result, boolean admittedUse) throws ReflectiveOperationException {
            observing = false;
            noteCommand();
            complete = !invalid && admittedUse && result == ItemInteractionResult.SUCCESS && current(watch)
                    && matchesTransfer(watch);
        }

        void endUse() {
            observing = false;
        }

        private boolean matchesTransfer(Watch watch) {
            if (watch.spills.overflowed) return false;
            ItemStack now = backing.read(0);
            if (stored.isEmpty()) {
                return !watch.held.isEmpty() && !joined && watch.spills.entries.isEmpty()
                        && ItemStack.matches(watch.held.copyWithCount(1), now)
                        && inventoryMatches(watch, watch.held.copyWithCount(watch.held.getCount() - 1));
            }
            return now.isEmpty() && watch.spills.entries.size() == 1 && inventoryMatches(watch, watch.held)
                    && ejected(watch);
        }

        List<PhysicalInventoryActionCorrelator.Transfer> balance(Watch watch)
                throws ReflectiveOperationException, DirectStoreSources.Unreadable {
            if (!complete || invalid || !current(watch) || !matchesTransfer(watch)) return null;
            Map<InventoryItemIdentity, Long> playerAfter = playerTotals(watch.inventory);
            if (!stored.isEmpty()) {
                return spillBalance(frameTotals(stored), watch.playerBefore, Map.of(), playerAfter, watch.spills);
            }
            return DirectStoreActions.balance(Map.of(), watch.playerBefore, frameTotals(backing.read(0)), playerAfter);
        }
    }

    private static Refusal refuseMysticalPedestalCommand() {
        UniversalContainerTracker.reportUnattributableAction(null, "Mystical Agriculture pedestal transfer during command");
        return Refusal.BLOCK_CHANGED;
    }

    private static boolean altarCommandTainted(Watch watch) {
        return watch.altar != null && (watch.altar.commandAtEntry || watch.altar.commandSeen || frameCommandActive()
                || watch.commandAtBegin != CommandEntryCount.count());
    }

    private static Refusal refuseAltarCommand() {
        UniversalContainerTracker.reportUnattributableAction(null, "Cataclysm altar transfer during command");
        return Refusal.BLOCK_CHANGED;
    }

    private DirectStoreActions() {
    }

    /**
     * Opens a watch at the clicked block entity, or null when a begin guard refuses. {@code hand}: the scope's hand,
     * whose stack is a creative deposit's held stack (null: none). Never throws.
     */
    static Watch begin(ServerPlayer player, ServerLevel level, BlockPos clicked, InteractionHand hand, boolean useOn) {
        try {
            if (player == null || level == null || clicked == null) return null;
            long commandAtBegin = CommandEntryCount.count();
            boolean commandActiveAtBegin = CommandPresence.inCommand();
            BlockPos position = clicked.immutable();
            DirectStoreReaders.Answer answer = null;
            if (DirectStoreReaders.any() && level.hasChunkAt(clicked)) {
                DirectStoreReaders.Lookup lookup = DirectStoreReaders.find(level, clicked,
                        level.getBlockState(clicked), level.getBlockEntity(clicked));
                if (lookup.found() == DirectStoreReaders.Found.CONFLICT) {
                    count(Refusal.READER_CONFLICT);
                    return null;
                }
                if (lookup.found() == DirectStoreReaders.Found.ONE) {
                    answer = lookup.answer();
                    switch (DirectStoreReaders.placement(clicked, answer.store())) {
                        case FAR_STORE -> {
                            count(Refusal.FAR_STORE);
                            return null;
                        }
                        case NO_HOLDER -> {
                            count(Refusal.NO_HOLDER);
                            return null;
                        }
                        case OK -> position = answer.store().position();
                    }
                }
            }
            LiveBegin view = new LiveBegin(player, level, position);
            BeginRefusal refused = beginGuards(view);
            boolean bareCloth = refused == BeginRefusal.NO_BLOCK_ENTITY && view.blockEntity() == null
                    && useOn && hand == InteractionHand.MAIN_HAND && answer == null && position.equals(clicked)
                    && clothState(level.getBlockState(position), false) && !player.getMainHandItem().isEmpty();
            if (bareCloth) refused = beginGuards(view, true);
            if (refused == BeginRefusal.LOOT_PENDING) count(Refusal.LOOT_PENDING);
            if (answer != null && refused == BeginRefusal.NO_BLOCK_ENTITY) count(Refusal.NO_HOLDER);
            if (refused != null) return null;
            BlockEntity blockEntity = view.blockEntity();
            if (answer != null && blockEntity != answer.store().holder()) {
                count(Refusal.NO_HOLDER);
                return null;
            }
            AbstractContainerMenu menu = player.containerMenu;
            Inventory inventory = player.getInventory();
            DirectStoreClaims.Watch claims = DirectStoreClaims.beginWatch(
                    new PlayerActionScopeFrame.Key(level, position),
                    position.equals(clicked) ? null : new PlayerActionScopeFrame.Key(level, clicked.immutable()));
            if (claims == null) {
                // A live claim holds the position, or a watch is still open on this thread (counted and warned
                // by DirectStoreClaims as a leftover): no watch, counted (fix round 1, MINOR-1).
                count(Refusal.CLAIMED);
                return null;
            }
            try {
                TurbineRotorActions.Witness rotor = null;
                if (useOn && answer == null && TurbineRotorActions.isHolder(blockEntity)) {
                    Block block = level.getBlockState(position).getBlock();
                    if (TurbineRotorActions.isRotor(block)) {
                        rotor = TurbineRotorActions.capture(player, level, position, block, hand, inventory);
                        if (rotor == null) {
                            DirectStoreClaims.endWatch(claims);
                            return null;
                        }
                        if (!position.equals(rotor.position())) {
                            if (DirectStoreClaims.endWatch(claims)) {
                                count(Refusal.CLAIMED);
                                return null;
                            }
                            claims = null;
                            claims = DirectStoreClaims.beginWatch(new PlayerActionScopeFrame.Key(level, position),
                                    new PlayerActionScopeFrame.Key(level, rotor.position()));
                            if (claims == null) {
                                count(Refusal.CLAIMED);
                                return null;
                            }
                        }
                    }
                }
                boolean stoveHolder = useOn && answer == null && DirectStoreSources.isStoveHolder(blockEntity);
                BlockState state = level.getBlockState(position);
                var moduleRoute = useOn && answer == null && position.equals(clicked)
                        ? McjtylibModuleInstallActions.route(state.getBlock(), blockEntity) : null;
                McjtylibModuleInstallActions.Witness moduleInstall = null;
                if (moduleRoute != null && hand == InteractionHand.MAIN_HAND && !player.isShiftKeyDown()
                        && !player.getMainHandItem().isEmpty()) {
                    moduleInstall = McjtylibModuleInstallActions.capture(
                            moduleRoute, player, level, position, state.getBlock(), blockEntity, inventory);
                    if (moduleInstall == null) {
                        DirectStoreClaims.endWatch(claims);
                        return null;
                    }
                }
                var pedestal = answer == null ? DirectStoreSources.MysticalPedestal.of(state.getBlock()) : null;
                if (pedestal != null && (!useOn || hand == null || !position.equals(clicked))) {
                    DirectStoreClaims.endWatch(claims);
                    return null;
                }
                DirectStoreSources.Layout layout = null;
                List<DirectStoreSources.Reading> before = null;
                if (answer == null) {
                    // A bare cloth has no holder yet: Create makes it during the use, and the hook reads it there.
                    if (!bareCloth && rotor == null && !stoveHolder && moduleInstall == null) {
                        layout = DirectStoreSources.cachedLayout(blockEntity.getClass(), BlockEntity.class);
                        if (layout.refused()) {
                            DirectStoreClaims.endWatch(claims);
                            return null;
                        }
                        if (pedestal == null) before = DirectStoreSources.read(blockEntity, layout);
                    }
                }
                Map<InventoryItemIdentity, Long> playerBefore =
                        moduleInstall == null ? playerTotals(inventory) : Map.of();
                ContainerTarget nativeTarget = ContainerTarget.block(level.dimension().location().toString(),
                        position, state.getBlock().getName().getString(), BackingContextKind.WORLD_BLOCK,
                        level.dimension().location() + "|" + position.getX() + "," + position.getY() + ","
                                + position.getZ());
                boolean ordinaryClothTake = useOn && hand == InteractionHand.MAIN_HAND && answer == null
                        && position.equals(clicked) && isClothHolder(blockEntity) && clothState(state, true)
                        && player.getMainHandItem().isEmpty();
                AuditBlockLocations.Frame clothFrame = bareCloth || ordinaryClothTake
                        ? AuditBlockLocations.capture(level, position).orElse(null) : null;
                Optional<PhysicalContainerLocationBinding> location = bareCloth ? Optional.empty()
                        : PhysicalContainerLocationBinding.capture(level, nativeTarget, List.of(blockEntity), () -> true);
                if (bareCloth ? clothFrame == null || clothFrame.currentLocation().isEmpty() : location.isEmpty()) {
                    DirectStoreClaims.endWatch(claims);
                    return null;
                }
                Watch watch = new Watch(claims, player, level, position, blockEntity, state.getBlock(), view.mode(), inventory,
                        menu, menu.getCarried().copy(), layout, before, playerBefore,
                        hand == null ? ItemStack.EMPTY : player.getItemInHand(hand).copy(), location.orElse(null),
                        clicked.immutable(), answer, nativeTarget, useOn,
                        commandAtBegin, bareCloth, clothFrame);
                watch.rotor = rotor;
                watch.chickenNestCommandAtBegin = commandActiveAtBegin && useOn && answer == null
                        && DirectStoreSources.chickenNestHolder(blockEntity);
                watch.moduleInstall = moduleInstall;
                if (stoveHolder) {
                    watch.stove = new StovePlacement(hand, DirectStoreSources.stoveStore(watch.block, blockEntity));
                }
                if (answer == null && position.equals(clicked)) watch.altar = AltarUse.capture(watch, hand);
                if (pedestal != null) watch.mysticalPedestal = new MysticalPedestalUse(watch, pedestal, hand);
                if (answer == null && position.equals(clicked)
                        && DirectStoreSources.fastItemFramesHolder(state.getBlock(), blockEntity)) {
                    watch.frameStore = new FrameStore(hand, commandAtBegin, frameCommandActive());
                }
                if (useOn) USE_ON_WATCH.set(watch);
                return watch;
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

    /** The two native methods commit one display change on the holder's own unspawned receiver. */
    static final class FrameStore {
        final InteractionHand hand;
        long actionEntryCount;
        boolean commandAtEntry;
        ItemFrame receiver;
        ItemStack before;
        ItemStack after;
        ItemStack handAfter;
        ItemStack spawnStack;
        ItemEntity nativeSpill;
        ItemEntity joinedSpill;
        boolean breakEventOpen;
        boolean breakCanceled;
        boolean nativeOpen;
        boolean dropSeen;
        boolean dropOpen;
        boolean extraJoin;
        boolean provenSpill;
        boolean invalid;

        FrameStore(InteractionHand hand, long actionEntryCount, boolean commandAtEntry) {
            this.hand = hand;
            this.actionEntryCount = actionEntryCount;
            this.commandAtEntry = commandAtEntry;
        }
    }

    static boolean frameCommandActive() {
        return CommandPresence.inCommand();
    }

    static boolean frameReceiver(Watch watch, ItemFrame receiver) throws DirectStoreSources.Unreadable {
        return receiver != null && receiver.isAlive() && receiver.level() == watch.level
                && watch.level.getEntity(receiver.getUUID()) == null
                && watch.level.hasChunkAt(watch.position)
                && watch.level.getBlockState(watch.position).getBlock() == watch.block
                && watch.level.getBlockEntity(watch.position) == watch.blockEntity && !watch.blockEntity.isRemoved()
                && DirectStoreSources.fastItemFramesReceiver(watch.block, watch.blockEntity) == receiver;
    }

    static FrameStore beginFrameNative(Watch watch, ItemFrame receiver, Player player, InteractionHand hand)
            throws DirectStoreSources.Unreadable {
        FrameStore frame = watch.frameStore;
        if (frame == null || frame.invalid || player != watch.player || watch.useOn != (hand != null)
                || (hand != null ? frame.hand != hand : !frame.breakEventOpen)
                || !frameReceiver(watch, receiver)) return null;
        if (frame.receiver != null) {
            frame.invalid = true;
            return null;
        }
        ItemStack displayed = receiver.getItem();
        if (watch.useOn ? !displayed.isEmpty() || watch.held.isEmpty()
                || !ItemStack.matches(watch.held, player.getItemInHand(hand)) : displayed.isEmpty()) return null;
        frame.receiver = receiver;
        frame.before = displayed.copy();
        frame.nativeOpen = true;
        return frame;
    }

    static void endFrameNative(Watch watch, FrameStore frame, boolean success) {
        frame.nativeOpen = false;
        try {
            if (!success || !frameReceiver(watch, frame.receiver)) {
                frame.invalid = true;
                return;
            }
            frame.after = frame.receiver.getItem().copy();
            if (watch.useOn) frame.handAfter = watch.player.getItemInHand(frame.hand).copy();
        } catch (Throwable failure) {
            frame.invalid = true;
            failed("frame mutation", failure);
        }
    }

    static void noteFrameJoin(Watch watch, ItemEntity item, Object level, boolean maskedByScope) {
        if (watch == null || watch.ended) return;
        FrameStore frame = watch.frameStore;
        if (frame == null) return;
        if (maskedByScope || level != watch.level || frame.joinedSpill != null) {
            frame.extraJoin = true;
        } else {
            frame.joinedSpill = item;
        }
    }

    private static boolean frameSpillProven(Watch watch) {
        FrameStore frame = watch.frameStore;
        if (watch.useOn || frame.invalid || frame.extraJoin || frame.joinedSpill == null
                || frame.nativeSpill != frame.joinedSpill || frame.spawnStack == null
                || frame.before == null || !ItemStack.matches(frame.before, frame.spawnStack)) return false;
        ItemEntity entity = frame.joinedSpill;
        return !entity.isRemoved() && entity.level() == watch.level && watch.level.getEntity(entity.getUUID()) == entity
                && ItemStack.matches(frame.spawnStack, entity.getItem());
    }

    private static List<PhysicalInventoryActionCorrelator.Transfer> frameBalance(Watch watch)
            throws DirectStoreSources.Unreadable {
        FrameStore frame = watch.frameStore;
        if (frame.invalid || frame.after == null || !frameReceiver(watch, frame.receiver)
                || !ItemStack.matches(frame.after, frame.receiver.getItem())) return null;
        Map<InventoryItemIdentity, Long> playerAfter = playerTotals(watch.inventory);
        var actor = CreativeStoreMoves.actor(watch.player, false);
        if (actor == null || !actor.admitted() || actor.removed() || !actor.onServerThread()) return null;
        boolean creative = actor.mode() == GameType.CREATIVE;
        if (watch.useOn) {
            if (frame.extraJoin || frame.joinedSpill != null
                    || !ItemStack.matches(watch.held.copyWithCount(1), frame.after)) return null;
            ItemStack handAfter = watch.held.copyWithCount(watch.held.getCount() - (creative ? 0 : 1));
            if (!ItemStack.matches(handAfter, frame.handAfter)
                    || !ItemStack.matches(handAfter, watch.player.getItemInHand(frame.hand))) return null;
            Map<InventoryItemIdentity, Long> stored = frameTotals(frame.after);
            if (!creative) return balance(Map.of(), watch.playerBefore, stored, playerAfter);
            var proof = CreativeStoreMoves.prove(actor, watch.held, Map.of(), stored, watch.playerBefore,
                    playerAfter, item -> false);
            return proof.proven() ? List.of(proof.transfer()) : null;
        }

        if (!frame.breakCanceled || !frame.dropSeen || frame.before.isEmpty() || !frame.after.isEmpty()) return null;
        Map<InventoryItemIdentity, Long> lost = frameTotals(frame.before);
        if (frame.provenSpill) {
            if (!watch.playerBefore.equals(playerAfter)) return null;
            return balance(lost, Map.of(), Map.of(), frameTotals(frame.joinedSpill.getItem()));
        }
        // ItemFrame.dropItem clears its display before the creative player's no-return branch.
        if (!creative || !watch.player.hasInfiniteMaterials() || frame.spawnStack != null
                || frame.joinedSpill != null || frame.extraJoin || !watch.playerBefore.equals(playerAfter)) return null;
        var proof = CreativeStoreMoves.prove(actor, ItemStack.EMPTY, lost, Map.of(), watch.playerBefore,
                playerAfter, item -> true);
        return proof.proven() ? List.of(proof.transfer()) : null;
    }

    private static Map<InventoryItemIdentity, Long> frameTotals(ItemStack stack) {
        return Map.of(InventoryItemIdentity.of(stack), (long) stack.getCount());
    }

    private static boolean frameCommandTainted(Watch watch) {
        return watch.frameStore.commandAtEntry || frameCommandActive()
                || watch.frameStore.actionEntryCount != CommandEntryCount.count();
    }

    private record Spill(Object level, BlockPos cell, ItemStack stack) {
    }

    /** A bounded snapshot of the item joins during the watch. One refused join invalidates the whole spill. */
    static final class Spills {
        static final int MAX_STACKS = 32;

        private final List<Spill> entries = new ArrayList<>();
        private boolean overflowed;

        void note(Object level, BlockPos cell, ItemStack stack, boolean masked) {
            if (overflowed) return;
            if (masked || level == null || cell == null || stack == null || entries.size() >= MAX_STACKS) {
                overflowed = true;
                return;
            }
            entries.add(new Spill(level, cell.immutable(), stack.copy()));
        }
    }

    /** Keeps the item join for the spill proof. A command, a masked join or an unreadable stack fails closed. */
    static void noteSpill(Watch watch, ItemEntity item, Object level, BlockPos cell, boolean masked) {
        if (watch == null || watch.ended || watch.spills.overflowed) return;
        try {
            // At an altar, only its own native ejection may join; any other join fails the spill closed.
            if (watch.altar != null && !watch.altar.ownsJoin(watch, item, level, cell)) masked = true;
            if (watch.mysticalPedestal != null && !watch.mysticalPedestal.ownsJoin(watch, item, level, cell)) {
                masked = true;
            }
            watch.spills.note(level, cell, masked || item == null ? null : item.getItem(), masked);
            if (watch.amendmentsTake != null) watch.amendmentsTake.itemJoined(item, level, masked);
        } catch (Throwable failure) {
            watch.spills.overflowed = true;
            failed("spill", failure);
        }
        if (watch.spills.overflowed && watch.amendmentsTake != null) watch.amendmentsTake.invalidate();
    }

    /** Clears only the drop fault for a generic use-on that saw all its spills within a one-block cube. */
    static ScopeEvidence acceptSpill(boolean useOn, boolean genericStore, Object level, BlockPos position,
                                    ScopeEvidence evidence, Spills spills) {
        if (!useOn || !genericStore || level == null || position == null || evidence == null
                || !evidence.dropped() || evidence.foreign() || evidence.itemRows() || evidence.blockRows()
                || evidence.bridgeOwned() || evidence.otherBlockChange()
                || spills == null || spills.overflowed || spills.entries.isEmpty()) {
            return evidence;
        }
        for (Spill spill : spills.entries) {
            BlockPos cell = spill.cell();
            if (spill.level() != level || Math.abs((long) cell.getX() - position.getX()) > 1
                    || Math.abs((long) cell.getY() - position.getY()) > 1
                    || Math.abs((long) cell.getZ() - position.getZ()) > 1) {
                return evidence;
            }
        }
        return new ScopeEvidence(false, false, false, false, false, false);
    }

    /** Closes {@code watch} once and writes its rows when every guard passes. Never throws. */
    static Refusal finish(Watch watch, ScopeEvidence evidence) {
        if (watch == null || watch.ended) return null;
        watch.ended = true;
        if (USE_ON_WATCH.get() == watch) USE_ON_WATCH.remove();
        Refusal refusal;
        try {
            boolean claimed = DirectStoreClaims.endWatch(watch.claims)
                    || DirectStoreClaims.claimed(watch.level, watch.position)
                    || (!watch.position.equals(watch.clicked) && DirectStoreClaims.claimed(watch.level, watch.clicked))
                    || (watch.rotor != null && DirectStoreClaims.claimed(watch.level, watch.rotor.position()));
            if (watch.frameStore != null && evidence != null && evidence.dropped() && frameSpillProven(watch)) {
                watch.frameStore.provenSpill = true;
                evidence = new ScopeEvidence(evidence.foreign(), false, evidence.itemRows(),
                        evidence.blockRows(), evidence.bridgeOwned(), evidence.otherBlockChange());
            }
            if (!claimed && watch.amendmentsTake != null && evidence != null && evidence.dropped()
                    && watch.amendmentsTake.provedSpill()) {
                // Clear only the explained drop fault; every independent scope and world guard still runs.
                evidence = new ScopeEvidence(evidence.foreign(), false, evidence.itemRows(),
                        evidence.blockRows(), evidence.bridgeOwned(), evidence.otherBlockChange());
            }
            var pedestal = watch.mysticalPedestal;
            if (pedestal != null && pedestal.complete && pedestal.admitted != null) {
                // Native ejection is at the player's feet. The direct-store target stays at the clicked block.
                evidence = acceptSpill(watch.useOn, true, watch.level, pedestal.spawnCell, evidence, watch.spills);
            }
            ScopeEvidence accepted = acceptSpill(watch.useOn, watch.answer == null && watch.moduleInstall == null,
                    watch.level, watch.position, evidence, watch.spills);
            watch.spillAccepted = accepted != evidence;
            evidence = accepted;
            refusal = scopeGuards(claimed, evidence);
            if (refusal == null) refusal = record(watch); // records only after the take or put is proven
            else if (!claimed) {
                Refusal stoveCommand = stoveCommandRefusal(watch);
                if (stoveCommand != null) refusal = stoveCommand;
                amendmentsCommandRefusal(watch);
            }
            if (refusal == Refusal.ITEM_DROPPED && pedestal != null && pedestal.commandTainted(watch)
                    && pedestal.storeChanged(watch)) {
                refuseMysticalPedestalCommand();
            }
            // A command's masked item join leaves the spill refusal in place and still reports a changed altar.
            if (refusal == Refusal.ITEM_DROPPED && altarCommandTainted(watch) && watch.altar.storeChanged(watch)) {
                UniversalContainerTracker.reportUnattributableAction(null, "Cataclysm altar transfer during command");
            }
        } catch (Throwable failure) {
            warn("finish", failure); // counted once, below
            refusal = Refusal.FAILED;
        }
        count(refusal);
        return refusal;
    }

    /** Whether a use-on watch owns the withdrawal when its store vanishes before the observer runs. */
    static boolean watchesVanishedStore(Watch watch, boolean use, boolean hadBreakSession) {
        return watch != null && !watch.ended && watch.readerBefore != null
                && vanishedOwner(watch.useOn, use, hadBreakSession, watch.readerBefore.rules())
                && storeGone(watch.expected, new LiveWorld(watch));
    }

    static boolean vanishedOwner(boolean useOn, boolean use, boolean hadBreakSession, Set<Rule> rules) {
        return useOn && use && !hadBreakSession && rules.contains(Rule.VANISH_OWNER);
    }

    private static boolean storeGone(Expected expected, WorldView now) {
        return now.chunkLoaded() && (now.blockEntityRemoved() || now.levelBlock() != expected.block());
    }

    static Refusal vanishedGuards(Expected expected, WorldView now, Refusal world) {
        if (world != Refusal.BLOCK_CHANGED || !storeGone(expected, now)) return world;
        return now.lootPending() ? Refusal.LOOT_PENDING : null;
    }

    /** Ends a vanished-store watch and returns the location only when its rows were handed to storage. */
    static AuditLocation finishVanished(Watch watch, ScopeEvidence evidence) {
        if (watch == null || watch.ended) return null;
        watch.vanishing = true;
        return vanishedLocation(finish(watch, evidence), watch.target0);
    }

    static AuditLocation vanishedLocation(Refusal result, Optional<ContainerTarget> target) {
        return result == Refusal.RECORDED ? target.map(where ->
                AuditLocation.of(where.dimensionId(), where.x(), where.y(), where.z())).orElse(null) : null;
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

    private static ClothUse provenClothUse(Watch watch) {
        ClothUse use = watch.clothUse;
        if (use == null || use.actor != watch.player || watch.clothFrame == null
                || watch.spillAccepted || !isClothHolder(use.holder)) return null;
        ClothMoment head = use.head;
        ClothMoment tail = use.tail;
        if (head.shop() || tail.shop() || head.atCell() != use.holder || head.removed()
                || head.state().getBlock() != watch.block || !clothState(head.state(), true)
                || head.commandCredit() || tail.commandCredit() || head.commandPresence() || tail.commandPresence()
                || head.commandCount() != tail.commandCount() || watch.commandAtBegin != head.commandCount()
                || watch.commandAtBegin != CommandEntryCount.count()
                || !ItemStack.matches(watch.held, head.hand())
                || !ItemStack.matches(watch.player.getMainHandItem(), tail.hand())) return null;
        return use;
    }

    private static ItemStack firstClothPut(Watch watch, ClothUse use) {
        if (use == null || use.headStore == null || !use.head.items().isEmpty() || use.tail.items().size() != 1
                || use.tail.atCell() != use.holder || use.tail.removed() || use.tail.state().getBlock() != watch.block
                || !clothState(use.tail.state(), true) || !clothState(watch.level.getBlockState(watch.position), true)) {
            return ItemStack.EMPTY;
        }
        ItemStack hand = use.head.hand();
        ItemStack moved = use.tail.items().getFirst();
        return !hand.isEmpty() && moved.getCount() == 1 && ItemStack.isSameItemSameComponents(hand, moved)
                && ItemStack.matches(hand.copyWithCount(hand.getCount() - 1), use.tail.hand()) ? moved : ItemStack.EMPTY;
    }

    private static ItemStack finalClothTake(Watch watch, ClothUse use, WorldView now) {
        if (use == null || watch.answer != null || use.holder != watch.blockEntity || !storeGone(watch.expected, now)
                || now.blockEntityAt() != null || now.levelBlock() != watch.block || now.blockEntityBlock() != watch.block
                || !clothState(watch.level.getBlockState(watch.position), false)
                || !use.head.hand().isEmpty() || use.head.items().size() != 1 || !use.tail.items().isEmpty()
                || !use.tail.removed() || use.tail.atCell() != null || use.tail.state().getBlock() != watch.block
                || !clothState(use.tail.state(), false)) return ItemStack.EMPTY;
        ItemStack moved = use.head.items().getFirst();
        return moved.getCount() == 1 && ItemStack.matches(moved, use.tail.hand()) ? moved : ItemStack.EMPTY;
    }

    private static boolean exactClothTransfer(List<PhysicalInventoryActionCorrelator.Transfer> transfers,
                                             ItemStack moved, TransactionDirection direction,
                                             DirectStoreSources.Layout layout, DirectStoreSources.Reading before,
                                             int index) {
        if (transfers == null || transfers.size() != 1 || index >= layout.candidates().size()) return false;
        var field = layout.candidates().get(index).field();
        if (!field.getName().equals("manuallyAddedItems") || !field.getDeclaringClass().getName().equals(CLOTH_HOLDER)) {
            return false;
        }
        if (direction == TransactionDirection.DEPOSIT ? !before.copies().isEmpty()
                : before.copies().size() != 1 || !ItemStack.matches(moved, before.copies().getFirst())) return false;
        var transfer = transfers.getFirst();
        return transfer.direction() == direction && transfer.quantity() == 1
                && transfer.item().equals(InventoryItemIdentity.of(moved));
    }

    private static Refusal amendmentsCommandRefusal(Watch watch) {
        // finish, record and the write all reach this refusal for one take; the take counts its gap once.
        if (watch.amendmentsTake == null || !watch.amendmentsTake.refusesForCommand()) return null;
        return Refusal.BLOCK_CHANGED;
    }

    private static Refusal record(Watch watch) {
        Refusal stoveCommand = stoveCommandRefusal(watch);
        if (stoveCommand != null) return stoveCommand;
        Refusal amendmentsCommand = amendmentsCommandRefusal(watch);
        if (amendmentsCommand != null) return amendmentsCommand;
        ServerPlayer player = watch.player;
        ItemStack clothItem = ItemStack.EMPTY;
        boolean firstClothPut = watch.bareClothTarget != null;
        if (firstClothPut) {
            ClothUse use = provenClothUse(watch);
            clothItem = firstClothPut(watch, use);
            if (clothItem.isEmpty()) return Refusal.BLOCK_CHANGED;
            watch.bindClothHolder(use.holder, use.layout, use.headStore);
        }

        Refusal world = worldGuards(watch.expected, new LiveWorld(watch));
        if (watch.vanishing) world = vanishedGuards(watch.expected, new LiveWorld(watch), world);
        if (world == Refusal.BLOCK_CHANGED && !firstClothPut && watch.clothFrame != null) {
            WorldView now = new LiveWorld(watch);
            clothItem = finalClothTake(watch, provenClothUse(watch), now);
            if (!clothItem.isEmpty()) world = now.lootPending() ? Refusal.LOOT_PENDING : null;
        }
        if (world != null) return world;
        boolean chickenNest = watch.answer == null && (DirectStoreSources.chickenNestBlock(watch.block)
                || DirectStoreSources.chickenNestHolder(watch.blockEntity));
        List<PhysicalInventoryActionCorrelator.Transfer> transfers;
        List<DestroyedPart> destroyed;
        if (watch.moduleInstall != null) {
            try {
                var transfer = watch.moduleInstall.transfer();
                if (transfer == null) return Refusal.UNPROVEN_STORE;
                transfers = List.of(transfer);
                destroyed = List.of();
            } catch (IllegalAccessException unreadable) {
                return Refusal.UNREADABLE;
            }
        } else if (watch.rotor != null) {
            if (watch.spillAccepted) return Refusal.ITEM_DROPPED;
            transfers = List.of(watch.rotor.transfer());
            destroyed = List.of();
        } else if (watch.stove != null) {
            try {
                transfers = stoveBalance(watch);
            } catch (DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
            destroyed = List.of();
        } else if (watch.frameStore != null) {
            try {
                transfers = frameBalance(watch);
            } catch (DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
            destroyed = List.of();
        } else if (watch.mysticalPedestal != null) {
            var pedestal = watch.mysticalPedestal;
            try {
                if (pedestal.backing == null || !pedestal.current(watch)) return Refusal.UNPROVEN_STORE;
                if (!pedestal.storeChanged(watch)) return Refusal.NO_CHANGE;
                if (pedestal.commandTainted(watch)) return refuseMysticalPedestalCommand();
                transfers = pedestal.balance(watch);
                destroyed = List.of();
            } catch (ReflectiveOperationException | DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
        } else if (watch.answer == null) {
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
            if (altarCommandTainted(watch)) return refuseAltarCommand();
            Map<InventoryItemIdentity, Long> storeBefore = DirectStoreSources.totals(watch.before.get(selection.index()));
            Map<InventoryItemIdentity, Long> storeAfter = DirectStoreSources.totals(after.get(selection.index()));
            List<PhysicalInventoryActionCorrelator.Transfer> balanced = balance(storeBefore, watch.playerBefore,
                    storeAfter, playerAfter);
            if (watch.amendmentsTake != null) {
                balanced = watch.amendmentsTake.balance(storeBefore, storeAfter, playerAfter, balanced);
                if (balanced == null) {
                    return Refusal.UNBALANCED;
                }
            }
            if (!clothItem.isEmpty()) {
                TransactionDirection direction = firstClothPut ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
                if (!exactClothTransfer(balanced, clothItem, direction, watch.layout,
                        watch.before.get(selection.index()), selection.index())) return Refusal.UNBALANCED;
            }
            if (chickenNest) {
                if (!watch.useOn || !DirectStoreSources.chickenNestBlock(watch.block)
                        || !DirectStoreSources.chickenNestHolder(watch.blockEntity)
                        || watch.before.size() != 1 || watch.before.getFirst().ownership().isEmpty()) {
                    return Refusal.UNPROVEN_STORE;
                }
                if (watch.spillAccepted) return Refusal.ITEM_DROPPED;
                // Native use takes one from slot zero. Creative overflow needs a native delivery receipt.
                if (balanced == null || balanced.size() != 1
                        || balanced.getFirst().direction() != TransactionDirection.WITHDRAWAL
                        || balanced.getFirst().quantity() != 1) return Refusal.UNBALANCED;
            }
            if (balanced == null) balanced = servingBalance(storeBefore, watch.playerBefore, storeAfter, playerAfter,
                    watch.held, watch.useOn);
            if (balanced == null && watch.expected.mode() == GameType.CREATIVE) {
                // FU-300 (Owner D5): the scope's guards passed, so no other player's action and no ticket work ran in it.
                balanced = creativeBalance(CreativeStoreMoves.actor(player, false), watch.held,
                        watch.blockEntity.getClass(), storeBefore, watch.playerBefore, storeAfter, playerAfter,
                        item -> !CreativeStoreMoves.hasRoomFor(watch.inventory, item));
            }
            if (watch.altar != null) {
                try {
                    balanced = watch.altar.balance(watch, after, playerAfter, balanced);
                } catch (IllegalAccessException unreadable) {
                    return Refusal.UNREADABLE;
                }
                if (watch.spillAccepted && balanced == null) return Refusal.UNBALANCED;
            }
            // With a spill, the altar's exact list above is a gate only; spillBalance supplies the rows.
            if (watch.spillAccepted) balanced = spillBalance(storeBefore, watch.playerBefore, storeAfter, playerAfter,
                    watch.spills);
            if (balanced == null) return Refusal.UNBALANCED;
            transfers = balanced;
            destroyed = List.of();
        } else {
            DirectStoreReaders.Store after = watch.vanishing ? null : DirectStoreReaders.again(watch.answer, watch.level);
            if (!watch.vanishing && (after == null || !watch.position.equals(after.position())
                    || after.holder() != watch.blockEntity)) return Refusal.READER_GONE;
            ReadBalance reading;
            try {
                reading = balanceRead(storeTotals(watch.readerBefore, watch.vanishing), watch.playerBefore,
                        after == null ? Map.of() : storeTotals(after, false), playerTotals(watch.inventory),
                        watch.readerBefore.rules(), watch.readerBefore.vessels(), watch.held, watch.useOn,
                        item -> CreativeStoreMoves.hasRoomFor(watch.inventory, item));
            } catch (DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
            if (reading == null) {
                if (watch.useOn && watch.readerBefore.rules().contains(Rule.DESTROYED_TAKE)) count(Refusal.NOT_DESTROYED);
                return Refusal.UNBALANCED;
            }
            transfers = reading.transfers();
            destroyed = reading.destroyed();
        }
        if (transfers == null) return Refusal.UNBALANCED;
        if (destroyed.isEmpty()) {
            if (transfers.isEmpty()) return Refusal.NO_CHANGE;
        }
        Optional<ContainerTarget> target;
        if (watch.rotor != null) {
            target = watch.rotor.resolve(player);
            if (target.isEmpty()) return Refusal.UNPROVEN_STORE;
            // Commands can enter after native use returned and before the click's row is written.
            if (CommandPresence.inCommand() || watch.commandAtBegin != CommandEntryCount.count()) {
                return Refusal.BLOCK_CHANGED;
            }
        } else if (!clothItem.isEmpty()) {
            target = firstClothPut
                    ? PhysicalContainerLocationBinding.capture(watch.level, watch.bareClothTarget,
                            List.of(watch.blockEntity), () -> true).flatMap(PhysicalContainerLocationBinding::currentTarget)
                    : watch.target0;
            var frameLocation = watch.clothFrame.currentLocation();
            if (target.isEmpty() || frameLocation.isEmpty()
                    || !target.get().accessPosition().equals(frameLocation.get().position())
                    || !target.get().dimensionId().equals(frameLocation.get().dimensionId().toString())) {
                return Refusal.NO_LOCATION;
            }
        } else {
            target = watch.vanishing ? watch.target0 : watch.location.currentTarget();
        }
        if (target.isEmpty()) return Refusal.NO_LOCATION;
        stoveCommand = stoveCommandRefusal(watch);
        if (stoveCommand != null) return stoveCommand;
        amendmentsCommand = amendmentsCommandRefusal(watch);
        if (amendmentsCommand != null) return amendmentsCommand;
        if (watch.amendmentsTake != null && !watch.amendmentsTake.validAtWrite()) return Refusal.UNBALANCED;
        if (!clothItem.isEmpty() && watch.commandAtBegin != CommandEntryCount.count()) return Refusal.BLOCK_CHANGED;
        if (chickenNest && (watch.chickenNestCommandAtBegin || CommandPresence.inCommand()
                || watch.commandAtBegin != CommandEntryCount.count())) {
            UniversalContainerTracker.reportUnattributableAction(null, "Chicken Nest take during command");
            return Refusal.BLOCK_CHANGED;
        }
        if (altarCommandTainted(watch)) return refuseAltarCommand();
        if (watch.mysticalPedestal != null && watch.mysticalPedestal.commandTainted(watch)) {
            return refuseMysticalPedestalCommand();
        }
        if (watch.moduleInstall != null && watch.moduleInstall.commandTainted(watch.commandAtBegin)) {
            UniversalContainerTracker.reportUnattributableAction(null, "RFTools module install during command");
            return Refusal.BLOCK_CHANGED;
        }
        if (watch.frameStore != null && frameCommandTainted(watch)) {
            UniversalContainerTracker.reportUnattributableAction(null,
                    watch.useOn ? "FastItemFrames put during command" : "FastItemFrames take during command");
            return Refusal.BLOCK_CHANGED;
        }
        boolean lossEnabled = !destroyed.isEmpty() && (ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)
                || ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT));
        if (!lossEnabled) {
            if (!anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) return Refusal.POLICY;
        }
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        long session = NEXT_SESSION.incrementAndGet();
        if (session <= 0) return Refusal.FAILED;
        ContainerTarget where = target.get();
        List<TrashMoveWriter.Records> losses = new ArrayList<>(destroyed.size());
        for (DestroyedPart part : destroyed) {
            Optional<TrashMoveWriter.Records> loss = DestroyedTakes.lossPair(watch.answer.key(), watch.answer.site(),
                    player, PROVIDER_ID, watch.level, watch.position, where, watch.answer.key().modId(), watch.blockId,
                    watch.blockName, watch.blockTranslationKey, part.item(), part.count());
            if (loss.isEmpty()) return Refusal.NOT_DESTROYED;
            losses.add(loss.get());
        }
        String name = player.getGameProfile().getName();
        boolean handed = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            for (InventoryTransactionEvidence row : rows(watch.when, player.getUUID(), name, session, transfers,
                    where, ContainerTransactionRecordingPolicy::enabled)) {
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()));
            }
            for (TrashMoveWriter.Records loss : losses) batch.addAll(loss.records());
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

    /** Exact store loss to the spilled stacks, with no gain in the store and no player inventory movement. */
    static List<PhysicalInventoryActionCorrelator.Transfer> spillBalance(Map<InventoryItemIdentity, Long> storeBefore,
                                                                         Map<InventoryItemIdentity, Long> playerBefore,
                                                                         Map<InventoryItemIdentity, Long> storeAfter,
                                                                         Map<InventoryItemIdentity, Long> playerAfter,
                                                                         Spills spills) {
        if (!playerBefore.equals(playerAfter) || spills == null || spills.overflowed || spills.entries.isEmpty()) {
            return null;
        }
        Map<InventoryItemIdentity, Long> spilled = new LinkedHashMap<>();
        for (Spill spill : spills.entries) {
            ItemStack stack = spill.stack();
            if (stack.isEmpty()) return null;
            spilled.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
        }
        return balance(storeBefore, Map.of(), storeAfter, spilled);
    }

    /** E3: the held vessels a serving click may use up (consumption is not custody). */
    static final Set<Item> SERVING_VESSELS = Set.of(Items.BOWL, Items.GLASS_BOTTLE, Items.BUCKET);

    /**
     * E3, the generic path: when the exact balance fails, a use-on click whose clicking hand held a listed vessel
     * may lose exactly one of that very identity; every other identity must balance exactly, with at least one
     * withdrawal, and the store gains no item of the vessel's kind. Null otherwise (no row).
     */
    static List<PhysicalInventoryActionCorrelator.Transfer> servingBalance(
            Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> playerBefore,
            Map<InventoryItemIdentity, Long> storeAfter, Map<InventoryItemIdentity, Long> playerAfter,
            ItemStack held, boolean useOn) {
        if (!useOn || held == null || held.isEmpty() || !SERVING_VESSELS.contains(held.getItem())) return null;
        InventoryItemIdentity vessel = InventoryItemIdentity.of(held);
        if (playerAfter.getOrDefault(vessel, 0L) - playerBefore.getOrDefault(vessel, 0L) != -1L) return null;
        for (Map.Entry<InventoryItemIdentity, Long> gained : storeAfter.entrySet()) {
            if (gained.getKey().registryId().equals(vessel.registryId())
                    && gained.getValue() > storeBefore.getOrDefault(gained.getKey(), 0L)) return null;
        }
        Map<InventoryItemIdentity, Long> restored = new HashMap<>(playerAfter);
        restored.merge(vessel, 1L, Long::sum);
        List<PhysicalInventoryActionCorrelator.Transfer> transfers = balance(storeBefore, playerBefore, storeAfter,
                restored);
        if (transfers == null) return null;
        for (PhysicalInventoryActionCorrelator.Transfer transfer : transfers) {
            if (transfer.direction() == TransactionDirection.WITHDRAWAL) return transfers;
        }
        return null;
    }

    record DestroyedPart(InventoryItemIdentity item, long count) { }

    record ReadBalance(List<PhysicalInventoryActionCorrelator.Transfer> transfers, List<DestroyedPart> destroyed) { }

    /** Balances reader snapshots against the clicker's inventory using only the reader's declared use-on rules. */
    static ReadBalance balanceRead(Map<InventoryItemIdentity, Long> storeBefore,
                                   Map<InventoryItemIdentity, Long> playerBefore,
                                   Map<InventoryItemIdentity, Long> storeAfter,
                                   Map<InventoryItemIdentity, Long> playerAfter,
                                   Set<Rule> rules, Set<Item> vessels, ItemStack held, boolean useOn,
                                   Predicate<InventoryItemIdentity> hasRoom) {
        boolean itemAndCount = useOn && rules.contains(Rule.ITEM_AND_COUNT);
        boolean destroyedTake = useOn && rules.contains(Rule.DESTROYED_TAKE);
        boolean consumedVessel = useOn && rules.contains(Rule.CONSUMED_VESSEL);
        if (!itemAndCount && !destroyedTake && !consumedVessel) {
            var transfers = balance(storeBefore, playerBefore, storeAfter, playerAfter);
            return transfers == null ? null : new ReadBalance(transfers, List.of());
        }

        Map<Object, ItemChanges> changes = new LinkedHashMap<>();
        collectChanges(changes, storeBefore, storeAfter, itemAndCount, true);
        collectChanges(changes, playerBefore, playerAfter, itemAndCount, false);
        List<PhysicalInventoryActionCorrelator.Transfer> transfers = new ArrayList<>();
        List<DestroyedPart> destroyed = new ArrayList<>();
        InventoryItemIdentity heldItem = consumedVessel && held != null && !held.isEmpty()
                && vessels.contains(held.getItem()) ? InventoryItemIdentity.of(held) : null;
        boolean vesselLost = false;
        boolean vesselAddedToStore = false;
        boolean withdrawal = false;
        for (ItemChanges group : changes.values()) {
            if (group.player.size() > 1) return null;
            var playerChange = group.player.entrySet().stream().findFirst().orElse(null);
            long player = playerChange == null ? 0 : playerChange.getValue();
            long store = group.store.values().stream().reduce(0L, Math::addExact);
            if (heldItem != null) {
                for (var change : group.store.entrySet()) {
                    if (change.getValue() > 0 && change.getKey().registryId().equals(heldItem.registryId())) {
                        vesselAddedToStore = true;
                    }
                }
                if (store == 0 && player == -1 && heldItem.equals(playerChange.getKey())) {
                    vesselLost = true;
                    continue;
                }
            }
            if (store == -player) {
                if (player > 0) {
                    withdrawal = true;
                    transfers.add(new PhysicalInventoryActionCorrelator.Transfer(
                            TransactionDirection.WITHDRAWAL, playerChange.getKey(), player));
                } else if (player < 0) {
                    transfers.add(new PhysicalInventoryActionCorrelator.Transfer(
                            TransactionDirection.DEPOSIT, playerChange.getKey(), -player));
                }
                continue;
            }
            if (!destroyedTake || store >= 0 || player < 0 || player >= -store || group.store.size() != 1) return null;
            InventoryItemIdentity lost = group.store.keySet().iterator().next();
            if (hasRoom.test(lost)) return null;
            if (player > 0) {
                withdrawal = true;
                transfers.add(new PhysicalInventoryActionCorrelator.Transfer(
                        TransactionDirection.WITHDRAWAL, playerChange.getKey(), player));
            }
            destroyed.add(new DestroyedPart(lost, -store - player));
        }
        if (vesselLost && (!withdrawal || vesselAddedToStore)) return null;
        return new ReadBalance(List.copyOf(transfers), List.copyOf(destroyed));
    }

    private static final class ItemChanges {
        final Map<InventoryItemIdentity, Long> store = new LinkedHashMap<>();
        final Map<InventoryItemIdentity, Long> player = new LinkedHashMap<>();
    }

    private static void collectChanges(Map<Object, ItemChanges> changes,
                                       Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after,
                                       boolean byItem, boolean store) {
        Set<InventoryItemIdentity> identities = new LinkedHashSet<>(before.keySet());
        identities.addAll(after.keySet());
        for (InventoryItemIdentity identity : identities) {
            long delta = Math.subtractExact(after.getOrDefault(identity, 0L), before.getOrDefault(identity, 0L));
            if (delta == 0) continue;
            Object key = byItem ? identity.registryId() : identity;
            ItemChanges group = changes.computeIfAbsent(key, ignored -> new ItemChanges());
            (store ? group.store : group.player).put(identity, delta);
        }
    }

    static Map<InventoryItemIdentity, Long> storeTotals(DirectStoreReaders.Store store, boolean vanishing) {
        Map<InventoryItemIdentity, Long> totals = new LinkedHashMap<>();
        for (ItemStack stack : store.stacks()) {
            totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
        }
        if (vanishing && store.handedOnVanish() != null) {
            totals.merge(InventoryItemIdentity.of(new ItemStack(store.handedOnVanish())), 1L, Math::addExact);
        }
        return totals;
    }

    /**
     * FU-300 (Owner D5): a creative player's own move that {@link #balance} cannot see, proven on the store side by
     * {@link CreativeStoreMoves#prove} with {@code held}, the scope's hand's stack at begin. Advisor M1: only at a block
     * entity whose exact class {@code store} is audited; a deposit only at {@link #CREATIVE_PUT_STORES}, a take-out with
     * no gain only at {@link #CREATIVE_DELETED_TAKE_STORES} and only where {@code full} says the game deleted it (a full
     * inventory). Null (counted by cause) when it does not prove.
     */
    static List<PhysicalInventoryActionCorrelator.Transfer> creativeBalance(
            CreativeStoreMoves.Actor actor, ItemStack held, Class<?> store,
            Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> playerBefore,
            Map<InventoryItemIdentity, Long> storeAfter, Map<InventoryItemIdentity, Long> playerAfter,
            Predicate<InventoryItemIdentity> full) {
        boolean puts = store != null && CREATIVE_PUT_STORES.contains(store);
        boolean deletes = store != null && CREATIVE_DELETED_TAKE_STORES.contains(store);
        if (!puts && !deletes) {
            CREATIVE_NOT_AUDITED.increment();
            return null;
        }
        CreativeStoreMoves.Proof proof = CreativeStoreMoves.prove(actor, held, storeBefore, storeAfter, playerBefore,
                playerAfter, item -> deletes && full.test(item));
        if (!proof.proven()) {
            CREATIVE_REFUSALS.get(proof.outcome()).increment();
            return null;
        }
        if (proof.transfer().direction() == TransactionDirection.DEPOSIT && !puts) {
            CREATIVE_NOT_AUDITED.increment();
            return null;
        }
        return List.of(proof.transfer());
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

    /** A creative watch's store-side refusals by outcome (tests and status; own check NIT-2). */
    static long countedCreative(CreativeStoreMoves.Outcome outcome) {
        return CREATIVE_REFUSALS.get(outcome).sum();
    }

    /** Creative store-side proofs refused because the block entity's exact class is not audited (Advisor M1). */
    static long countedCreativeNotAudited() {
        return CREATIVE_NOT_AUDITED.sum();
    }

    /** Counts one outcome; also LecternTakes' begin and watchLectern (FU-398). */
    static void count(Refusal refusal) {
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
