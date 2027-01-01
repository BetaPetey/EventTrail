package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.core.RecordingGate;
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
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.RollingMill;
import io.github.betapetey.eventtrail.inventory.core.DirectStoreReaders.Rule;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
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
 * begin: survival or creative ({@link CreativeStoreMoves#admitsMode}), with adventure also admitted for the exact
 * Rolling Mill use-on reader; the clicked block entity is loaded and present; no live claim at its position (an exact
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
 * or balances with the clicking player's recorded creative inventory changes. If a generic right-click store is
 * unproven, the clicking player's own observed inventory movement can be logged with an unverified-store mark.
 * The direction policy and the counted capture gate apply to both paths.
 * The Rolling Mill checks every selected output cell (or
 * the input cell when no output was occupied), the same owning handlers and the exact gain in the clicker's inventory.
 * Its overflow retains the item-join refusal until the native delivery has attribution evidence.</p>
 *
 * <p>Never throws: every EventTrail failure is caught as a {@link Throwable}, counted and logged under its own rate
 * gate, so the game's call is never affected.</p>
 */
public final class DirectStoreActions {
    static final String PROVIDER_ID = "eventtrail.directstore";
    /** Exact player inventory size (36 main, 4 armour, 1 offhand). */
    static final int PLAYER_SLOTS = 41;

    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    static final AtomicLong NEXT_SESSION = new AtomicLong();

    /** Why a watched action wrote no row; each is counted. */
    enum Refusal {
        /** Rows written. */
        RECORDED,
        RECORDED_UNVERIFIED,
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
    private static final Map<Refusal, LongAdder> UNVERIFIED_COUNTS = Map.of(
            Refusal.MANY_STORES, new LongAdder(), Refusal.UNPROVEN_STORE, new LongAdder(),
            Refusal.UNBALANCED, new LongAdder());

    static {
        for (Refusal refusal : Refusal.values()) COUNTS.put(refusal, new LongAdder());
    }

    /**
     * FU-300 C1 (own check NIT-2): why a creative watch's store-side proof gave no row, by {@link CreativeStoreMoves}
     * outcome; {@link #CREATIVE_NOT_AUDITED} counts a creative watch with no recorded inventory skip. Each is also counted
     * UNBALANCED, except when {@link #acceptSpill} accepted the watch's spill: {@link #spillBalance} then decides the
     * click after this count, UNBALANCED only when the spill does not balance; so a creative jukebox eject is counted
     * here and, when its spill balances, still logged as the clicking player's withdrawal. A creative take that only its
     * used-up vessel kept from balancing is counted here too and then logged ({@link #servingBalance}).
     */
    private static final Map<CreativeStoreMoves.Outcome, LongAdder> CREATIVE_REFUSALS =
            new EnumMap<>(CreativeStoreMoves.Outcome.class);
    private static final LongAdder CREATIVE_NOT_AUDITED = new LongAdder();
    /** Gives that were still noted as their click closed ({@link Watch#gives}); each was thrown away. */
    private static final LongAdder GIVES_LEFT_OPEN = new LongAdder();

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
        return beginGuards(view, bareCloth, false);
    }

    private static BeginRefusal beginGuards(BeginView view, boolean bareCloth, boolean rollingMill) {
        if (!view.inLevel()) return BeginRefusal.NOT_IN_LEVEL;
        if (!CreativeStoreMoves.admitsMode(view.mode()) && !(rollingMill && view.mode() == GameType.ADVENTURE)) {
            return BeginRefusal.GAME_MODE;
        }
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
        return worldGuards(expected, now, false);
    }

    static Refusal worldGuards(Expected expected, WorldView now, boolean rollingMill) {
        if (now.playerRemoved() || now.playerLevel() != expected.level()) return Refusal.PLAYER_CHANGED;
        GameType mode = now.mode();
        boolean admittedMode = CreativeStoreMoves.admitsMode(mode) || rollingMill && mode == GameType.ADVENTURE;
        if (mode != expected.mode() || !admittedMode || now.inventory() != expected.inventory()) {
            return Refusal.PLAYER_CHANGED;
        }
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
     * makes a DEPOSIT an "added" row and a WITHDRAWAL a "took" row.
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
        RollingMillTake rollingMill;
        final Spills spills = new Spills();
        FrameStore frameStore;
        LecternTakes.AmendmentsTake amendmentsTake;
        final long commandAtBegin;
        final long modCommandsAtBegin = CommandEntryCount.modCommands();
        boolean readerCommandAtBegin;
        boolean chickenNestCommandAtBegin;
        boolean feedingTroughCommandAtBegin;
        /** Set by the scope when another player's action was nested in it, even one that has closed again. */
        boolean foreignSeen;
        final ContainerTarget bareClothTarget;
        final AuditBlockLocations.Frame clothFrame;
        TurbineRotorActions.Witness rotor;
        StovePlacement stove;
        AltarUse altar;
        MysticalPedestalUse mysticalPedestal;
        InteractionHand createHand;
        boolean createCommandAtEntry;
        CreateUse createUse;
        ClothUse clothUse;
        boolean clothUseSeen;
        boolean spillAccepted;
        /** Everything that fell was handed to the clicking player ({@link #acceptHanded}). */
        boolean handed;
        /**
         * The clicked block's own use call, or on a left click its attack, has begun, once, with its store as the click
         * found it ({@link #enterBlockUse}, {@link #enterBlockAttack}).
         */
        boolean ownUse;
        /** Something that is no item joined the level in the click: an item used on the block made it, as a rocket does. */
        boolean otherJoined;
        private boolean ownUseSeen;
        /**
         * That call has begun, once, and found the player with what he had as the click began. A script that charges or gives
         * an item does so before it, and one that cancels the click keeps it from beginning at all.
         */
        private boolean ownClick;
        /** What the player had as that use began; null when it never did, began twice or could not be read. */
        private Map<InventoryItemIdentity, Long> playerAtUse;
        /** Whether NeoForge's last event before that use is canceled by now; null when it never came. */
        private BooleanSupplier useCanceled;
        /** Whether each of this click's events is canceled by now ({@link #movedByAnother}). */
        private final List<BooleanSupplier> canceledEvents = new ArrayList<>(3);
        /** The game posted its event for this right click. */
        private boolean rightClickPosted;
        /** The first use of this click, by the item in the hand or by the block, has begun. */
        private boolean anyUseSeen;
        /** What the player has changed before that use began, or in the last event before the block's own. */
        private boolean movedBeforeUse;
        /** Nothing is wrong but a drop nobody can explain: {@link #record} may write only "not verified" rows. */
        private boolean unprovenDrop;
        /** A "not verified" row was left out because the same kind of item also fell. */
        private boolean keptBack;
        /** One of the block's stores lost a kind of item that also fell, and no row says so. */
        private boolean fallenLost;
        /** The game's own calls that are giving a player an item right now, the innermost first. */
        private final ArrayDeque<Give> gives = new ArrayDeque<>(2);
        /** Something fell where he and another player both stand, and nothing says out of whom ({@link #handedOver}). */
        private boolean sharedPlace;
        /** More than one store of the block changed, or the one that did is not proven to be the block's own. */
        private boolean storeUnproven;
        /** Creative: a store gained the held item and his inventory kept it, so no row says that he put it there. */
        private boolean copiedPut;
        /** Items moved while a command or another player's action ran, and the one gap for that is counted. */
        private boolean commandGap;
        /** Creative: a block that may give nothing for what it loses lost an item, and nothing proves the take. */
        private boolean lostUnseen;
        /** What the block's item handler showed at begin; only for a block with no store that can be read directly. */
        DirectStoreSources.HandlerStore handlerBefore;
        /** At a storage controller: the blocks behind it, as the click found them. */
        ConnectedStores connected;
        /** The hand holds a fluid container and the clicked block shows its fluid; else null. */
        HandPour pour;
        /**
         * The block's fields cannot be listed, so none of its item stores is watched and only {@link #pour} may write. A
         * dedicated server has no client classes, and every Mekanism machine has a field of one.
         */
        boolean pourOnly;
        /** A pour here also asks {@link #pourItems}: no other rule watches the block's item handler. */
        private boolean pourItemsAsked;
        /** Then what the block's item handler showed at begin; null only when the block has none. */
        DirectStoreSources.Reading pourItems;
        /** Then whether it has one that could not be read, which leaves every pour unproven. */
        boolean pourItemsUnread;
        /** Items moved behind that handler in the click: a left click there is an item click too. */
        private boolean handlerMoved;
        /** The block has a creative vending upgrade and gave something out: its number never says how many. */
        private boolean gaveWithoutEnd;
        /** How many whole drawers the click pulled out of the block, less those set back. */
        private int drawersOut;
        /** The block's own data shows an upgrade that came out of the hand. */
        private boolean upgradeIn;
        /** What a Functional Storage drawer's own calls took in this click, less what they gave ({@link #noteDrawerMove}). */
        private final Map<InventoryItemIdentity, Long> drawerMoved = new LinkedHashMap<>();
        boolean vanishing;
        CreativeSkips.Watch creative;
        /** Whether a command was already running when the click began: its moves are never the player's. */
        final boolean commandActiveAtBegin;
        /** The clicker's slots at begin and the stores at the close: they tell a worn tool from a swapped one. */
        List<ItemStack> slotsBefore = List.of();
        List<DirectStoreSources.Reading> storesAfter = List.of();
        /** The same stores at begin; with items moved behind a handler, both lists end with what it showed. */
        List<DirectStoreSources.Reading> storesBefore = List.of();
        final long when = System.currentTimeMillis();
        boolean ended;

        /**
         * The only way to make one. {@code commandAtBegin} and {@code commandActiveAtBegin} are what
         * {@link CommandEntryCount#count()} and {@link CommandPresence#inCommand()} say as the click opens.
         */
        Watch(DirectStoreClaims.Watch claims, ServerPlayer player, ServerLevel level, BlockPos position,
              BlockEntity blockEntity, Block block, GameType mode, Inventory inventory, AbstractContainerMenu menu,
              ItemStack cursor, DirectStoreSources.Layout layout, List<DirectStoreSources.Reading> before,
              Map<InventoryItemIdentity, Long> playerBefore, ItemStack held,
              PhysicalContainerLocationBinding location, BlockPos clicked, DirectStoreReaders.Answer answer,
              ContainerTarget nativeTarget, boolean useOn, long commandAtBegin, boolean commandActiveAtBegin,
              boolean bareCloth, AuditBlockLocations.Frame clothFrame) {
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
            this.target0 = location == null
                    || (answer == null && clothFrame == null && !DirectStoreSources.placedItem(blockEntity))
                    ? Optional.empty() : location.currentTarget();
            this.bareClothTarget = bareCloth ? nativeTarget : null;
            this.clothFrame = clothFrame;
            this.commandAtBegin = commandAtBegin;
            this.commandActiveAtBegin = commandActiveAtBegin;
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

    /** Receipts accepted only inside the exact Create hand use owned by this packet. */
    public static final class CreateUse {
        private final Watch watch;
        private final ItemStack nativeHand;
        private final List<PhysicalInventoryActionCorrelator.Transfer> transfers = new ArrayList<>();
        private boolean open = true;
        private boolean completed;
        private boolean invalid;
        private boolean command;
        private ItemStack returning;
        private final Set<Integer> nativeSpills = new LinkedHashSet<>();
        private int provedSpills;
        private ItemStack withdrawalSource;
        private ItemStack withdrawalReceipt = ItemStack.EMPTY;
        private ItemStack depositOffer = ItemStack.EMPTY;

        private CreateUse(Watch watch, ItemStack nativeHand) {
            this.watch = watch;
            this.nativeHand = nativeHand;
            noteCommand();
        }

        public BlockEntity holder() {
            return watch.blockEntity;
        }

        public DirectStoreReaders.NativeBacking backing() {
            return watch.readerBefore.nativeBacking();
        }

        public boolean clickingStack(ItemStack stack) {
            return stack == nativeHand && watch.player.getItemInHand(watch.createHand) == stack;
        }

        boolean available() {
            if (!open || watch.ended) return false;
            noteCommand();
            if (!watch.level.hasChunkAt(watch.position) || watch.blockEntity.isRemoved()
                    || watch.level.getBlockEntity(watch.position) != watch.blockEntity
                    || watch.level.getBlockState(watch.position).getBlock() != watch.block
                    || watch.blockEntity.getLevel() != watch.level) {
                invalidate();
                return false;
            }
            return true;
        }

        void close(boolean success) {
            open = false;
            completed = success;
            noteCommand();
        }

        public void invalidate() {
            invalid = true;
        }

        private void noteCommand() {
            command |= CommandCreditGuard.active() || CommandPresence.inCommand();
        }

        private boolean commandTainted() {
            noteCommand();
            return command || watch.createCommandAtEntry || watch.commandAtBegin != CommandEntryCount.count();
        }

        /** Invokes the exact native return once and checks its inventory gain and synchronous item joins. */
        public ItemStack handoff(Inventory recipient, ItemStack stack, Runnable original) {
            if (!available() || returning != null || recipient != watch.inventory || stack.isEmpty()) {
                if (recipient != watch.inventory || returning != null) invalidate();
                original.run();
                return ItemStack.EMPTY;
            }
            ItemStack offered = ItemStack.EMPTY;
            Map<InventoryItemIdentity, Long> before = null;
            int firstSpill = watch.spills.entries.size();
            try {
                noteCommand();
                offered = stack.copy();
                before = playerTotals(recipient);
            } catch (Throwable failure) {
                invalidate();
                warn("Create hand return entry", failure);
            }
            returning = stack;
            try {
                original.run();
            } finally {
                returning = null;
            }
            try {
                noteCommand();
                if (!available() || before == null || !provesHandoff(offered, before, firstSpill)) invalidate();
            } catch (Throwable failure) {
                invalidate();
                warn("Create hand return", failure);
            }
            return offered;
        }

        private boolean provesHandoff(ItemStack offered, Map<InventoryItemIdentity, Long> before, int firstSpill)
                throws DirectStoreSources.Unreadable {
            InventoryItemIdentity item = InventoryItemIdentity.of(offered);
            Map<InventoryItemIdentity, Long> after = new HashMap<>(playerTotals(watch.inventory));
            long gain = after.getOrDefault(item, 0L) - before.getOrDefault(item, 0L);
            if (gain < 0 || gain > offered.getCount()) return false;
            if (before.containsKey(item)) after.put(item, before.get(item));
            else after.remove(item);
            if (!before.equals(after) || watch.spills.overflowed) return false;
            long dropped = 0;
            BlockPos playerCell = watch.player.blockPosition();
            for (int i = firstSpill; i < watch.spills.entries.size(); i++) {
                Spill spill = watch.spills.entries.get(i);
                if (!nativeSpills.contains(i) || spill.level() != watch.level
                        || !spill.cell().closerThan(playerCell, 2.0)
                        || !ItemStack.isSameItemSameComponents(offered, spill.stack())) return false;
                dropped += spill.stack().getCount();
            }
            if (gain + dropped != offered.getCount()) return false;
            provedSpills += watch.spills.entries.size() - firstSpill;
            return true;
        }

        /** Binds the native hand return to the adjacent removal of the same stack. */
        public void stageWithdrawal(ItemStack source, ItemStack receipt) {
            withdrawalSource = source;
            withdrawalReceipt = receipt;
        }

        public ItemStack takeWithdrawal(ItemStack source) {
            ItemStack receipt = source == withdrawalSource ? withdrawalReceipt : ItemStack.EMPTY;
            withdrawalSource = null;
            withdrawalReceipt = ItemStack.EMPTY;
            return receipt;
        }

        /** An acceptance receipt is consumed once by the corresponding native hand change. */
        public void stageDeposit(ItemStack offered) {
            depositOffer = offered;
        }

        public ItemStack takeDeposit() {
            ItemStack offered = depositOffer;
            depositOffer = ItemStack.EMPTY;
            return offered;
        }

        /** Called only after the native removal paired with the hand return. */
        public void withdraw(ItemStack returned) {
            add(TransactionDirection.WITHDRAWAL, returned);
        }

        /** The native acceptance must equal the actual loss from the clicking hand. */
        public void deposit(ItemStack offered, ItemStack remainder, ItemStack handBefore) {
            try {
                if (offered.isEmpty() || handBefore.isEmpty()
                        || !ItemStack.isSameItemSameComponents(handBefore, offered)
                        || (!remainder.isEmpty() && !ItemStack.isSameItemSameComponents(offered, remainder))) return;
                int accepted = offered.getCount() - remainder.getCount();
                if (accepted <= 0 || accepted > handBefore.getCount()) return;
                if (!ItemStack.matches(handBefore.copyWithCount(handBefore.getCount() - accepted),
                        watch.player.getItemInHand(watch.createHand))) return;
                add(TransactionDirection.DEPOSIT, offered.copyWithCount(accepted));
            } catch (Throwable failure) {
                invalidate();
                warn("Create deposit receipt", failure);
            }
        }

        private void add(TransactionDirection direction, ItemStack stack) {
            if (!open || stack.isEmpty()) return;
            try {
                noteCommand();
                if (transfers.size() >= DirectStoreReaders.MAX_STACKS) {
                    invalidate();
                    return;
                }
                transfers.add(new PhysicalInventoryActionCorrelator.Transfer(
                        direction, InventoryItemIdentity.of(stack), stack.getCount()));
            } catch (Throwable failure) {
                invalidate();
                warn("Create transfer receipt", failure);
            }
        }

        private boolean explainsSpills() {
            return completed && !invalid && !watch.spills.overflowed && provedSpills > 0
                    && provedSpills == watch.spills.entries.size();
        }

        private List<PhysicalInventoryActionCorrelator.Transfer> confirmed() {
            if (!completed || invalid) return List.of();
            var after = DirectStoreReaders.again(watch.answer, watch.level);
            if (after == null || after.holder() != watch.blockEntity
                    || !watch.position.equals(after.position()) || !backing().same(after.nativeBacking())) {
                return List.of();
            }
            Map<PhysicalInventoryActionCorrelator.Transfer, Long> quantities = new LinkedHashMap<>();
            for (var transfer : transfers) {
                var key = new PhysicalInventoryActionCorrelator.Transfer(transfer.direction(), transfer.item(), 1);
                quantities.merge(key, transfer.quantity(), Long::sum);
            }
            return quantities.entrySet().stream().map(entry -> new PhysicalInventoryActionCorrelator.Transfer(
                    entry.getKey().direction(), entry.getKey().item(), entry.getValue())).toList();
        }
    }

    static CreateUse openCreateUse(Watch watch, InteractionHand hand, ItemStack stack) {
        if (watch == null || watch.ended || watch.createHand != hand || hand == null || stack == null
                || watch.blockEntity.isRemoved() || !watch.level.hasChunkAt(watch.position)
                || watch.level.getBlockEntity(watch.position) != watch.blockEntity
                || watch.player.getItemInHand(hand) != stack || !ItemStack.matches(watch.held, stack)) return null;
        if (watch.createUse != null) {
            watch.createUse.invalidate();
            return null;
        }
        var current = DirectStoreReaders.again(watch.answer, watch.level);
        if (current == null || current.holder() != watch.blockEntity
                || !watch.readerBefore.nativeBacking().same(current.nativeBacking())) return null;
        watch.createUse = new CreateUse(watch, stack);
        return watch.createUse;
    }

    private static Refusal createCommandRefusal(Watch watch) {
        if (watch.createUse == null || watch.createUse.transfers.isEmpty() || !watch.createUse.commandTainted()) {
            return null;
        }
        if (!watch.commandGap) { // one click, one gap: the reader's own check may have counted it already
            watch.commandGap = true;
            UniversalContainerTracker.reportUnattributableAction(null, "Create hand transfer during command");
        }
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
            boolean millCommandAtBegin = commandActiveAtBegin || CommandCreditGuard.active();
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
            boolean millReader = answer != null && answer.key() == AdapterKey.CREATE_ADDITION;
            if (millReader && (!useOn || hand == null || !position.equals(clicked) || answer.store().rollingMill() == null
                    || player.server == null || !player.server.isSameThread()
                    || !NeoForgePlayerProvenance.isAdmittedPlayer(player))) return null;
            BeginRefusal refused = beginGuards(view);
            if (millReader && refused == BeginRefusal.GAME_MODE) refused = beginGuards(view, false, true);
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
            // Without Create's reader, as when its hooks are stopped, the general rule watches these blocks like any other.
            boolean createHand = answer != null && answer.key() == AdapterKey.CREATE;
            if (createHand && (!useOn || hand == null || !position.equals(clicked)
                    || answer.store().nativeBacking() == null)) return null;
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
                    // Null (a machine whose storage it cannot bind, a wrapped one): the general path watches the click.
                    moduleInstall = McjtylibModuleInstallActions.capture(
                            moduleRoute, player, level, position, state.getBlock(), blockEntity, inventory);
                }
                var pedestal = answer == null ? DirectStoreSources.MysticalPedestal.of(state.getBlock()) : null;
                if (pedestal != null && (!useOn || hand == null || !position.equals(clicked))) {
                    DirectStoreClaims.endWatch(claims);
                    return null;
                }
                DirectStoreSources.Layout layout = null;
                List<DirectStoreSources.Reading> before = null;
                HandPour pourOnly = null;
                ConnectedStores connected = useOn && answer == null && position.equals(clicked)
                        ? connectedStores(level, blockEntity, inventory,
                                hand == null ? ItemStack.EMPTY : player.getItemInHand(hand)) : null;
                if (connected != null) {
                    before = List.of(); // the items are in the blocks behind it
                } else if (answer == null) {
                    // A bare cloth has no holder yet: Create makes it during the use, and the hook reads it there.
                    if (!bareCloth && rotor == null && !stoveHolder && moduleInstall == null) {
                        layout = DirectStoreSources.cachedLayout(blockEntity.getClass(), BlockEntity.class);
                        if (layout.refused()) {
                            if (useOn && hand != null && pedestal == null && position.equals(clicked)) {
                                pourOnly = HandPour.begin(level, position, blockEntity, player.getItemInHand(hand).copy());
                            }
                            if (pourOnly == null) {
                                DirectStoreClaims.endWatch(claims);
                                return null;
                            }
                        } else if (pedestal == null) {
                            before = DirectStoreSources.read(blockEntity, layout);
                        }
                    }
                }
                Map<InventoryItemIdentity, Long> playerBefore =
                        moduleInstall == null ? playerTotals(inventory) : Map.of();
                ContainerTarget nativeTarget = blockTarget(level, position, state.getBlock());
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
                        commandAtBegin, commandActiveAtBegin, bareCloth, clothFrame);
                if (useOn && answer == null && moduleInstall == null) watch.slotsBefore = slots(inventory);
                watch.rotor = rotor;
                watch.readerCommandAtBegin = commandActiveAtBegin;
                watch.chickenNestCommandAtBegin = commandActiveAtBegin && useOn && answer == null
                        && DirectStoreSources.chickenNestHolder(blockEntity);
                watch.feedingTroughCommandAtBegin = commandActiveAtBegin && useOn && answer == null
                        && DirectStoreSources.feedingTroughHolder(blockEntity);
                watch.moduleInstall = moduleInstall;
                if (millReader) {
                    watch.rollingMill = new RollingMillTake(answer.store().rollingMill(), hand, millCommandAtBegin);
                }
                if (createHand) {
                    watch.createHand = hand;
                    watch.createCommandAtEntry = commandActiveAtBegin || CommandCreditGuard.active();
                }
                if (stoveHolder) {
                    watch.stove = new StovePlacement(hand, DirectStoreSources.stoveStore(watch.block, blockEntity));
                }
                if (answer == null && position.equals(clicked)) watch.altar = AltarUse.capture(watch, hand);
                if (pedestal != null) watch.mysticalPedestal = new MysticalPedestalUse(watch, pedestal, hand);
                if (answer == null && position.equals(clicked)
                        && DirectStoreSources.fastItemFramesHolder(state.getBlock(), blockEntity)) {
                    watch.frameStore = new FrameStore(hand, commandAtBegin, frameCommandActive());
                }
                watch.connected = connected;
                // Only where the general rule or Create's hand rule reads the block's item stores.
                if (useOn && (layout != null && before != null || createHand) && position.equals(clicked)) {
                    watch.pour = HandPour.begin(level, position, blockEntity, watch.held);
                }
                if (pourOnly != null) {
                    watch.pour = pourOnly;
                    watch.pourOnly = true;
                    askPourItems(watch);
                }
                if (answer == null && before != null && (connected == null || connected.incomplete())
                        && before.stream().noneMatch(DirectStoreSources.Reading::proven)) {
                    try {
                        watch.handlerBefore = DirectStoreSources.handlerStore(level, position, blockEntity);
                        // A left click at such a block may write marked rows too: a tool worn in it is no move there either.
                        if (watch.handlerBefore != null) watch.slotsBefore = slots(inventory);
                    } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
                        // A mod's own code failed: the click is watched as it was without this reading.
                        watch.handlerBefore = null;
                    }
                    // Null says "no handler" and "one that cannot be read" alike. A pour needs to know which.
                    if (watch.pour != null && watch.handlerBefore == null) askPourItems(watch);
                }
                if (useOn) USE_ON_WATCH.set(watch);
                // Last, so no later failure can leave the skip watch open.
                if (view.mode() == GameType.CREATIVE) watch.creative = CreativeSkips.open(player);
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

    /** Null at any other block, and where the controller cannot be read: the click is then watched like any other. */
    private static ConnectedStores connectedStores(ServerLevel level, BlockEntity blockEntity, Inventory inventory,
                                                   ItemStack hand) {
        if (!ConnectedStores.isController(blockEntity)) return null;
        try {
            return ConnectedStores.read(level, blockEntity, inventory, hand);
        } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /**
     * An upgrade that ticks, put in through a controller, switches its barrel's own state. That is no other block's
     * change as long as the same block stands there. A tier upgrade puts another block there, and still is one.
     */
    static void allowUpgradedStores(Watch watch, PlayerActionScopeFrame frame) {
        if (watch.connected == null) return;
        for (BlockPos position : watch.connected.upgradable()) {
            frame.allowNewState(new PlayerActionScopeFrame.Key(watch.level, position),
                    watch.level.getBlockState(position).getBlock());
        }
    }

    private static ContainerTarget blockTarget(ServerLevel level, BlockPos position, Block block) {
        return ContainerTarget.block(level.dimension().location().toString(), position,
                DisplayNameResolver.blockDisplayName(block), BackingContextKind.WORLD_BLOCK, level.dimension().location()
                        + "|" + position.getX() + "," + position.getY() + "," + position.getZ());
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
        /** Something fell in the click and no item was recorded for it. */
        private boolean unidentified;
        /** How many of the entries were proven, as they joined, to fall to the clicking player ({@link #handedOver}). */
        private int handed;
        /** How many of the entries were proven, as they joined, to fall inside the clicked block's own use call. */
        private int own;

        ItemStack note(Object level, BlockPos cell, ItemStack stack, boolean masked) {
            if (overflowed) return null;
            if (masked || level == null || cell == null || stack == null || entries.size() >= MAX_STACKS) {
                overflowed = true;
                return null;
            }
            entries.add(new Spill(level, cell.immutable(), stack.copy()));
            return stack;
        }

        /** The entry just noted was handed to the clicking player. */
        void lastWasHanded() {
            if (!overflowed) handed++;
        }

        /** The entry just noted fell inside the clicked block's own use call ({@link #ejectedByStore}). */
        void lastWasOwn() {
            if (!overflowed) own++;
        }

        /** Whether anything fell and every stack of it fell inside the clicked block's own use call. */
        boolean allOwn() {
            return !overflowed && !entries.isEmpty() && own == entries.size();
        }

        /** Whether an item of this kind fell. What nobody could identify may be any kind, so it counts as every one. */
        boolean holds(InventoryItemIdentity item) {
            return overflowed || unidentified || entries.stream().anyMatch(entry -> entry.stack().isEmpty()
                    || InventoryItemIdentity.of(entry.stack()).registryId().equals(item.registryId()));
        }

        /** Whether anything fell and every stack of it was handed to the clicking player. */
        boolean allHanded() {
            return !overflowed && !entries.isEmpty() && handed == entries.size();
        }
    }

    /** Runs the exact native Inventory delivery with, at most, one overflow witness for its source cell. */
    public static void observeRollingMillReturn(Inventory inventory, ItemStack supplied, Player actor,
                                                ItemStackHandler handler, int slot, Runnable original)
            throws DirectStoreSources.Unreadable {
        Watch watch = USE_ON_WATCH.get();
        RollingMillTake mill = watch == null || watch.ended ? null : watch.rollingMill;
        if (mill == null || supplied.isEmpty() || inventory != watch.inventory || actor != watch.player
                || actor.level() != watch.level || watch.level.getBlockEntity(watch.position) != watch.blockEntity
                || PlayerActionScopes.launchActor(EnumSet.of(PlayerActionScopeRules.Kind.USE_ON)) != actor) {
            original.run();
            return;
        }
        int cell = handler == mill.before.input() && slot == 0 ? 0
                : handler == mill.before.output() && slot >= 0 && slot < 9 ? slot + 1 : -1;
        DirectStoreReaders.Store live = DirectStoreReaders.again(watch.answer, watch.level);
        if (live == null || live.holder() != watch.blockEntity || !watch.position.equals(live.position())
                || live.rollingMill() == null || live.rollingMill().input() != mill.before.input()
                || live.rollingMill().output() != mill.before.output()
                || !mill.selected.contains(cell) || !mill.delivered.add(cell) || !mill.offered.add(supplied)
                || handler.getStackInSlot(slot) != supplied || !ItemStack.matches(mill.before.cells().get(cell), supplied)) {
            mill.badDelivery = true;
            original.run();
            return;
        }

        InventoryItemIdentity identity = InventoryItemIdentity.of(supplied);
        int offered = supplied.getCount();
        long inventoryBefore = playerTotals(inventory).getOrDefault(identity, 0L);
        var delivery = NeoForgeItemDropAuditBridge.beginRollingMillDelivery(watch.player, watch.level, supplied);
        if (delivery == null) {
            original.run();
            return;
        }
        try {
            original.run();
        } finally {
            NeoForgeItemDropAuditBridge.endRollingMillDelivery(delivery);
        }
        ItemStack spill = delivery.spill();
        long inventoryGain = playerTotals(inventory).getOrDefault(identity, 0L) - inventoryBefore;
        if (delivery.unresolved() || inventoryGain < 0 || inventoryGain + spill.getCount() != offered) {
            mill.badDelivery = true;
        } else if (!spill.isEmpty()) {
            mill.overflow.put(cell, delivery);
        }
    }

    /** The selected cells and exact possession gain for the qualified native return. */
    private static final class RollingMillTake {
        private final RollingMill before;
        private final InteractionHand hand;
        private final boolean commandAtEntry;
        private final List<Integer> selected = new ArrayList<>();
        private final Set<Integer> delivered = new LinkedHashSet<>();
        private final Set<ItemStack> offered = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Integer, NeoForgeItemDropAuditBridge.RollingMillDelivery> overflow = new LinkedHashMap<>();
        private boolean badDelivery;

        RollingMillTake(RollingMill before, InteractionHand hand, boolean commandAtEntry) {
            this.before = before;
            this.hand = hand;
            this.commandAtEntry = commandAtEntry;
            for (int cell = 1; cell < before.cells().size(); cell++) {
                if (!before.cells().get(cell).isEmpty()) selected.add(cell);
            }
            if (selected.isEmpty() && !before.cells().getFirst().isEmpty()) selected.add(0);
        }

        boolean commandTainted(Watch watch) {
            return commandAtEntry || CommandPresence.inCommand() || CommandCreditGuard.active()
                    || watch.commandAtBegin != CommandEntryCount.count();
        }

        List<PhysicalInventoryActionCorrelator.Transfer> balance(Watch watch, RollingMill after)
                throws DirectStoreSources.Unreadable {
            if (after == null || after.input() != before.input() || after.output() != before.output()) return null;
            ItemStack heldAfter = watch.player.getItemInHand(hand);
            if (!watch.held.isEmpty() && (!ItemStack.isSameItemSameComponents(watch.held, heldAfter)
                    || heldAfter.getCount() < watch.held.getCount())) return null;

            Map<InventoryItemIdentity, Long> returned = new LinkedHashMap<>();
            for (int cell = 0; cell < before.cells().size(); cell++) {
                ItemStack original = before.cells().get(cell);
                ItemStack remaining = after.cells().get(cell);
                if (selected.contains(cell)) {
                    if (!remaining.isEmpty()) return null;
                    returned.merge(InventoryItemIdentity.of(original), (long) original.getCount(), Long::sum);
                } else if (!ItemStack.matches(original, remaining)) {
                    return null;
                }
            }

            if (badDelivery) return null;
            Map<InventoryItemIdentity, Long> received = new LinkedHashMap<>(playerTotals(watch.inventory));
            for (var entry : overflow.entrySet()) {
                ItemStack spill = entry.getValue().spill();
                ItemStack original = before.cells().get(entry.getKey());
                if (spill.isEmpty() || spill.getCount() > original.getCount()
                        || !ItemStack.isSameItemSameComponents(original, spill)) return null;
                received.merge(InventoryItemIdentity.of(spill), (long) spill.getCount(), Long::sum);
            }
            return DirectStoreActions.balance(returned, watch.playerBefore, Map.of(), received);
        }

        boolean changed(Watch watch) {
            var after = DirectStoreReaders.again(watch.answer, watch.level);
            if (after == null || after.holder() != watch.blockEntity || after.rollingMill() == null) return false;
            for (int cell : selected) {
                if (!ItemStack.matches(before.cells().get(cell), after.rollingMill().cells().get(cell))) return true;
            }
            return false;
        }
    }


    private static Refusal rollingMillCommandRefusal(Watch watch) {
        RollingMillTake mill = watch.rollingMill;
        if (mill == null || !mill.commandTainted(watch) || !mill.changed(watch)) return null;
        UniversalContainerTracker.reportUnattributableAction(null, "Rolling Mill take during command");
        return Refusal.FOREIGN_ACTION;
    }

    /** Keeps the item join for the spill proof. A command, a masked join or an unreadable stack fails closed. */
    static void noteSpill(Watch watch, ItemEntity item, Object level, BlockPos cell, boolean masked) {
        if (watch == null || watch.ended || watch.spills.overflowed) return;
        try {
            if (watch.rollingMill != null) NeoForgeItemDropAuditBridge.noteRollingMillJoin(item, level, masked);
            // At an altar, only its own native ejection may join; any other join fails the spill closed.
            if (watch.altar != null && !watch.altar.ownsJoin(watch, item, level, cell)) masked = true;
            if (watch.mysticalPedestal != null && !watch.mysticalPedestal.ownsJoin(watch, item, level, cell)) {
                masked = true;
            }
            ItemStack stack = watch.spills.note(level, cell, masked || item == null ? null : item.getItem(), masked);
            // A coincident equal stack is not the stack the exact native handoff dropped.
            if (stack != null && watch.createUse != null && stack == watch.createUse.returning) {
                watch.createUse.nativeSpills.add(watch.spills.entries.size() - 1);
            }
            if (!watch.spills.overflowed
                    && (watch.useOn ? handedOver(watch, item, level) : attackDrop(watch, item, level, cell))) {
                watch.spills.lastWasHanded();
            }
            if (!watch.spills.overflowed && ejectedByStore(watch)) watch.spills.lastWasOwn();
            if (watch.amendmentsTake != null) watch.amendmentsTake.itemJoined(item, level, masked);
        } catch (Throwable failure) {
            watch.spills.overflowed = true;
            failed("spill", failure);
        }
        if (watch.spills.overflowed && watch.amendmentsTake != null) watch.amendmentsTake.invalidate();
    }

    /** Reads who makes an item fall: only the game's own ways of giving a player what his inventory has no room for. */
    private static final StackWalker GIVER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** One call that is giving {@code player} an item; {@code item} is what falls for lack of room, once that is known. */
    private static final class Give {
        private final Player player;
        private ItemEntity item;

        private Give(Player player, ItemEntity item) {
            this.player = player;
            this.item = item;
        }
    }

    /**
     * The game's Player.drop, or NeoForge's giveItemToPlayer, begins to give {@code player} an item inside this click.
     * {@code item} is null while the item is not made yet ({@link #giveFalls} tells it). {@link #giveEnds} ends the note
     * with the call, also one that failed; {@link #finish} throws away what is still noted.
     */
    static void giveBegins(Watch watch, Player player, ItemEntity item) {
        if (!watch.ended) watch.gives.push(new Give(player, item));
    }

    /** {@code item} is what the innermost of those calls lets fall for {@code player}; it has not joined the level yet. */
    static void giveFalls(Watch watch, Player player, ItemEntity item) {
        Give give = watch.gives.peek();
        if (give != null && give.player == player && give.item == null) give.item = item;
    }

    static void giveEnds(Watch watch, Player player) {
        Give give = watch.gives.peek();
        if (give != null && give.player == player) watch.gives.pop();
    }

    /** The player one of those calls is giving this very {@code item}; null when none is. */
    private static Player givenTo(Watch watch, ItemEntity item) {
        for (Give give : watch.gives) if (give.item == item) return give.player;
        return null;
    }

    /**
     * Whether the falling {@code item} is this click's hand-over to the clicking player, read while it joins the level.
     * When the call that gives it is noted ({@link #giveBegins}), its player alone decides, wherever anyone stands. A mod
     * that drops it in its own way leaves no note. Then both must hold: it falls out of that very player, at his exact
     * place between his feet and his eyes, and out of no other player there (a spectator may be looking through his eyes
     * and does not count), and either the game's own give or drop call makes it fall ({@link #givesPlayer})
     * or it is the very stack object the clicked store held when he clicked. An equal item that something else drops
     * beside him is neither. A failed read is "no", so the rule for the block's own drops still stands. A Placed Item can
     * throw its own stack out at that same place, so there the mod's own give must make it fall ({@link #placedItemGiven}).
     */
    private static boolean handedOver(Watch watch, ItemEntity item, Object level) {
        try {
            ServerPlayer player = watch.player;
            if (!plainStore(watch) || player == null || level != watch.level || player.level() != level) return false;
            if (DirectStoreSources.placedItem(watch.blockEntity) && !GIVER.walk(DirectStoreActions::placedItemGiven)) return false;
            Player given = givenTo(watch, item);
            if (given != null) return given == player;
            if (!fallsFrom(item.getX(), item.getY(), item.getZ(), player.getX(), player.getY(), player.getEyeY(),
                    player.getZ())) return false;
            for (ServerPlayer other : watch.level.players()) {
                if (other != player && fallsFrom(item.getX(), item.getY(), item.getZ(), other.getX(), other.getY(),
                        other.getEyeY(), other.getZ()) && !other.isSpectator()) {
                    watch.sharedPlace = true;
                    return false;
                }
            }
            return wasStored(watch.before, item.getItem()) || GIVER.walk(DirectStoreActions::givesPlayer);
        } catch (RuntimeException | LinkageError failure) {
            failed("hand-over", failure);
            return false;
        }
    }

    /** Whether the item joining the level on this stack is one the game gives a player ({@link #givesPlayer}). */
    static boolean gameGivesPlayer() {
        return GIVER.walk(DirectStoreActions::givesPlayer);
    }

    /** Whether a thing at {@code x, y, z} falls out of a player standing at {@code feetX, feetY, feetZ}. */
    static boolean fallsFrom(double x, double y, double z, double feetX, double feetY, double eyeY, double feetZ) {
        return x == feetX && z == feetZ && y >= feetY && y <= eyeY;
    }

    /** Whether {@code stack} is one of the very stack objects the store held at the click's start. */
    private static boolean wasStored(List<DirectStoreSources.Reading> before, ItemStack stack) {
        if (before == null || stack.isEmpty()) return false;
        for (DirectStoreSources.Reading reading : before) {
            for (ItemStack held : reading.refs()) if (held == stack) return true;
        }
        return false;
    }

    /**
     * Whether the innermost entity add on this stack is made by the game giving a player an item: Player.drop (which
     * Inventory.placeItemBackInInventory and most mods use), its toss event, or NeoForge's giveItemToPlayer. Any other
     * caller, a mod's own drop or a listener inside one of these included, is not. Frames of EventTrail's own hooks and
     * of the hook library between them are skipped.
     */
    static boolean givesPlayer(java.util.stream.Stream<StackWalker.StackFrame> stack) {
        var frames = stack.filter(frame -> Level.class.isAssignableFrom(frame.getDeclaringClass())
                || !hookFrame(frame.getClassName())).dropWhile(frame ->
                !Level.class.isAssignableFrom(frame.getDeclaringClass())).iterator();
        String added = null;
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            Class<?> owner = frame.getDeclaringClass();
            String method = frame.getMethodName();
            if (Level.class.isAssignableFrom(owner)) {
                if (added != null && added.isEmpty()) return false;
                added = method;
                continue;
            }
            if (!"addFreshEntity".equals(added) && !"".equals(added)) return false;
            added = "";
            if (Player.class.isAssignableFrom(owner)) {
                if (method.equals("drop")) return true;
            } else if (owner == CommonHooks.class) {
                if (method.equals("onPlayerTossEvent")) return true;
            } else if (owner == ItemHandlerHelper.class) {
                if (method.equals("giveItemToPlayer")) return true;
            } else {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether the innermost entity add on this stack is Brandon's Core giving a player a stack: givePlayerStack, by its own
     * drop call. A Placed Item hands one stack over only this way. A click on its plate throws the stacks out through the
     * block's own drop call (TilePlacedItem.onBroken), and that is no hand-over wherever they land.
     */
    static boolean placedItemGiven(java.util.stream.Stream<StackWalker.StackFrame> stack) {
        var frames = stack.filter(frame -> Level.class.isAssignableFrom(frame.getDeclaringClass())
                || !hookFrame(frame.getClassName())).dropWhile(frame ->
                !Level.class.isAssignableFrom(frame.getDeclaringClass())).dropWhile(frame ->
                Level.class.isAssignableFrom(frame.getDeclaringClass())).limit(2).toList();
        return frames.size() == 2
                && frames.get(0).getClassName().equals(PLACED_ITEM_GIVER) && frames.get(0).getMethodName().equals("dropItemNoDelay")
                && frames.get(1).getClassName().equals(PLACED_ITEM_GIVER) && frames.get(1).getMethodName().equals("givePlayerStack");
    }

    private static final String PLACED_ITEM_GIVER = "com.brandon3055.brandonscore.utils.InventoryUtils";

    /**
     * The game enters the clicked block's own use call: ServerPlayerGameMode asks BlockState.useItemOn and, when that
     * passes, at once BlockState.useWithoutItem, for this player and this cell. Every right-click listener has run
     * before. A store such a listener has already changed, or a second use of the cell in one click, proves nothing.
     */
    static void enterBlockUse(Watch watch, Level level, BlockPos clicked, Player actor) {
        if (watch == null || watch.ended || !watch.useOn || actor != watch.player || level != watch.level
                || !watch.clicked.equals(clicked)) return;
        useBegins(watch);
        boolean first = !watch.ownUseSeen;
        watch.ownUseSeen = true;
        watch.ownUse = false;
        watch.playerAtUse = first ? playerNow(watch) : null;
        watch.ownClick = playerAsBefore(watch, watch.playerAtUse);
        if (!first || watch.answer != null || watch.moduleInstall != null || watch.before == null
                || watch.layout == null || watch.blockEntity == null) return;
        try {
            var now = DirectStoreSources.read(watch.blockEntity, watch.layout);
            watch.ownUse = DirectStoreSources.select(watch.before, now).outcome() == DirectStoreSources.Outcome.NONE;
        } catch (DirectStoreSources.Unreadable unreadable) {
            // Nothing is known about the store: a drop at the block stays unproven.
        }
    }

    /**
     * NeoForge asks its listeners once more inside the block's use call ({@code UseItemOnBlockEvent}, phase BLOCK), after
     * {@link #enterBlockUse}. When one of them canceled the use, or moved the player's items, the click is not the block's
     * alone. What the player had as the block's own use began is what he has now, and nothing is known of a canceled one.
     * A listener of the same priority may run later and cancel it still, so {@code canceled} is asked again at the end
     * ({@link #useCanceledLater}).
     */
    static void blockUseListenersRan(Watch watch, Level level, BlockPos clicked, Player actor, BooleanSupplier canceled) {
        if (watch.ended || !watch.useOn || actor != watch.player || level != watch.level
                || !watch.clicked.equals(clicked)) return;
        watch.canceledEvents.add(canceled);
        if (watch.playerAtUse == null) return;
        var now = playerNow(watch);
        watch.movedBeforeUse |= !watch.playerAtUse.equals(now);
        watch.playerAtUse = canceled.getAsBoolean() ? null : now;
        watch.ownClick = watch.ownClick && playerAsBefore(watch, watch.playerAtUse);
        watch.useCanceled = canceled;
    }

    /** The click's first event, before any other listener. Any of them may cancel it, which is asked at the click's end. */
    static void clickPosted(Watch watch, Level level, BlockPos clicked, Player actor, boolean useOn, BooleanSupplier canceled) {
        if (watch.ended || watch.useOn != useOn || actor != watch.player || level != watch.level
                || !watch.clicked.equals(clicked)) return;
        watch.canceledEvents.add(canceled);
        watch.rightClickPosted |= useOn;
    }

    /** The last listeners before the use of the item in the hand have run: before the block's own use, or after it. */
    static void itemUseListenersRan(Watch watch, Level level, BlockPos clicked, Player actor, BooleanSupplier canceled) {
        if (watch.ended || !watch.useOn || actor != watch.player || level != watch.level
                || !watch.clicked.equals(clicked)) return;
        watch.canceledEvents.add(canceled);
        useBegins(watch);
    }

    private static void useBegins(Watch watch) {
        if (!watch.anyUseSeen) watch.movedBeforeUse = !playerAsBefore(watch, playerNow(watch));
        watch.anyUseSeen = true;
    }

    /**
     * Whether something other than the use of the block or of the item in the hand may have moved the items of this click: it
     * was {@link #canceled}, or what the player has changed before the use. A script that takes one ingot as a fee and puts
     * another into the block leaves the same numbers as a put, so such a row says "store not verified". So does a true row of a
     * mod that cancels its own click, as Sophisticated Storage does when a sneak-click puts an upgrade in: nothing here sees
     * that it was the mod.
     */
    private static boolean movedByAnother(Watch watch) {
        return watch.movedBeforeUse || canceled(watch);
    }

    /** Whether one of the click's events was canceled, or a right click passed its listeners and yet no use of it began. */
    private static boolean canceled(Watch watch) {
        return watch.rightClickPosted && !watch.anyUseSeen
                || watch.canceledEvents.stream().anyMatch(BooleanSupplier::getAsBoolean);
    }

    /** At the click's end: a use that was canceled after {@link #blockUseListenersRan} never began. */
    private static void useCanceledLater(Watch watch) {
        if (watch.useCanceled == null || !watch.useCanceled.getAsBoolean()) return;
        watch.playerAtUse = null;
        watch.ownClick = false;
    }

    /**
     * Whether what is joining the level falls inside the clicked block's own use call. A Cataclysm altar and a Mystical
     * Agriculture pedestal have proven it already (any other join is masked). Where it lies and that it is exactly what
     * the store lost is asked at the click's end ({@link #acceptSpill}, {@link #spillBalance}).
     */
    private static boolean ejectedByStore(Watch watch) {
        if (watch.altar != null || watch.mysticalPedestal != null) return true;
        try {
            return watch.ownUse && GIVER.walk(DirectStoreActions::insideBlockUse);
        } catch (RuntimeException | LinkageError failure) {
            failed("ejection", failure);
            return false;
        }
    }

    /**
     * Whether what is joining the level is what a drawer gives out and the inventory has no room for: on a left click at
     * a block read through its item handler, inside that block's own attack call, which found the block's items as the
     * click did. It falls beside the block, or the game lets it fall for this very player ({@link #handedOver}).
     * Anything else that falls in the click, from another player or a listener, is not his. The balance is asked at
     * the click's end.
     */
    private static boolean attackDrop(Watch watch, ItemEntity item, Object level, BlockPos cell) {
        try {
            return !watch.useOn && watch.ownUse && watch.handlerBefore != null && level == watch.level && plainStore(watch)
                    && GIVER.walk(DirectStoreActions::insideBlockAttack)
                    && (GIVER.walk(DirectStoreActions::givesPlayer) ? handedOver(watch, item, level) : beside(cell, watch.clicked));
        } catch (RuntimeException | LinkageError failure) {
            failed("attack drop", failure);
            return false;
        }
    }

    private static boolean beside(BlockPos cell, BlockPos block) {
        return Math.abs((long) cell.getX() - block.getX()) <= 1 && Math.abs((long) cell.getY() - block.getY()) <= 1
                && Math.abs((long) cell.getZ() - block.getZ()) <= 1;
    }

    /**
     * The game enters the clicked block's own attack, for this player and this cell, after every left-click listener.
     * Items such a listener has already moved, or a second attack in one click, prove nothing.
     */
    static void enterBlockAttack(Watch watch, Level level, BlockPos clicked, Player actor) {
        if (watch == null || watch.ended || watch.useOn || actor != watch.player
                || level != watch.level || !watch.clicked.equals(clicked)) return;
        useBegins(watch);
        if (watch.handlerBefore == null) return;
        boolean first = !watch.ownUseSeen;
        watch.ownUseSeen = true;
        watch.ownUse = false;
        watch.ownClick = first && playerAsBefore(watch, playerNow(watch));
        if (!first) return;
        try {
            var now = DirectStoreSources.handlerStore(watch.level, watch.position, watch.blockEntity);
            watch.ownUse = now != null && !DirectStoreSources.changed(watch.handlerBefore.contents(), now.contents());
        } catch (DirectStoreSources.Unreadable | RuntimeException unreadable) {
            // Nothing is known about the block's items: what falls stays unproven.
        }
    }

    private static boolean playerAsBefore(Watch watch, Map<InventoryItemIdentity, Long> now) {
        return now != null && now.equals(watch.playerBefore);
    }

    private static Map<InventoryItemIdentity, Long> playerNow(Watch watch) {
        try {
            return playerTotals(watch.inventory);
        } catch (DirectStoreSources.Unreadable | RuntimeException unreadable) {
            return null;
        }
    }

    private static final String BLOCK_STATE = "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase";
    private static final String GAME_MODE = "net.minecraft.server.level.ServerPlayerGameMode";
    /** Something other than the block acts: a listener on an event bus, or a CraftTweaker or KubeJS script. */
    private static final List<String> LISTENERS = List.of("net.neoforged.bus.", "com.blamejared.crafttweaker.",
            "org.openzen.", "dev.latvian.mods.kubejs.", "dev.latvian.mods.rhino.");

    /**
     * Whether the innermost entity add on this stack is made in the one block use call the player's game mode makes:
     * exactly one BlockState use on the way out to ServerPlayerGameMode, no item's own use, no listener and no script.
     */
    static boolean insideBlockUse(java.util.stream.Stream<StackWalker.StackFrame> stack) {
        return insideBlockCall(stack, Set.of("useItemOn", "useWithoutItem"));
    }

    /** The same for the one BlockState.attack call a left click makes. */
    static boolean insideBlockAttack(java.util.stream.Stream<StackWalker.StackFrame> stack) {
        return insideBlockCall(stack, Set.of("attack"));
    }

    private static boolean insideBlockCall(java.util.stream.Stream<StackWalker.StackFrame> stack, Set<String> calls) {
        var frames = stack.filter(frame -> Level.class.isAssignableFrom(frame.getDeclaringClass())
                || !hookFrame(frame.getClassName())).dropWhile(frame ->
                !Level.class.isAssignableFrom(frame.getDeclaringClass())).iterator();
        String added = null;
        boolean outside = false;
        int uses = 0;
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            String owner = frame.getClassName();
            String method = frame.getMethodName();
            if (!outside && Level.class.isAssignableFrom(frame.getDeclaringClass())) {
                added = method;
                continue;
            }
            if (!"addFreshEntity".equals(added)) return false;
            outside = true;
            if (owner.equals(GAME_MODE)) return uses == 1;
            if (owner.equals(BLOCK_STATE) && calls.contains(method)) uses++;
            if (uses > 1 || isListener(owner)) return false;
            if (owner.equals("net.minecraft.world.item.ItemStack")
                    && (method.equals("useOn") || method.equals("onItemUseFirst"))) return false;
        }
        return false;
    }

    /** Whether this class calls event listeners, or runs a script, and so does not act for the clicked block. */
    public static boolean isListener(String className) {
        return LISTENERS.stream().anyMatch(className::startsWith);
    }

    static boolean hookFrame(String className) {
        return className.startsWith("com.llamalad7.mixinextras.") || className.startsWith("io.github.betapetey.eventtrail.");
    }

    /** Whether the general rule alone reads this block: no reader of a mod, no block with a proof of its own. */
    private static boolean plainStore(Watch watch) {
        return watch.answer == null && watch.moduleInstall == null && watch.altar == null
                && watch.mysticalPedestal == null && watch.frameStore == null && watch.amendmentsTake == null
                && watch.stove == null && watch.rotor == null && watch.clothFrame == null
                && watch.bareClothTarget == null && watch.block != null && !DirectStoreSources.chickenNestBlock(watch.block)
                && !DirectStoreSources.chickenNestHolder(watch.blockEntity);
    }

    /**
     * Clears only the drop fault for a use-on at a plain store when everything that fell was handed to the clicking
     * player, wherever he stands. {@link #handedBalance} then decides the click.
     */
    static ScopeEvidence acceptHanded(boolean useOn, boolean plainStore, ScopeEvidence evidence, Spills spills) {
        if (!useOn || !plainStore || !onlyDropped(evidence) || spills == null || !spills.allHanded()) return evidence;
        return new ScopeEvidence(false, false, false, false, false, false);
    }

    /** Whether an unexplained drop is the scope's one fault. */
    private static boolean onlyDropped(ScopeEvidence evidence) {
        return evidence != null && evidence.dropped() && !evidence.foreign() && !evidence.itemRows()
                && !evidence.blockRows() && !evidence.bridgeOwned() && !evidence.otherBlockChange();
    }

    /**
     * Clears only the drop fault for a generic use-on whose every spill fell inside the clicked block's own use call
     * ({@link #ejectedByStore}), within a one-block cube.
     */
    static ScopeEvidence acceptSpill(boolean useOn, boolean genericStore, Object level, BlockPos position,
                                    ScopeEvidence evidence, Spills spills) {
        if (!useOn || !genericStore || level == null || position == null || evidence == null
                || !evidence.dropped() || evidence.foreign() || evidence.itemRows() || evidence.blockRows()
                || evidence.bridgeOwned() || evidence.otherBlockChange()
                || spills == null || spills.overflowed || spills.entries.isEmpty() || !spills.allOwn()) {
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
        if (watch.creative != null) watch.creative.close();
        Refusal refusal;
        try {
            GIVES_LEFT_OPEN.add(watch.gives.size());
            watch.gives.clear();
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
            if (watch.rollingMill != null && !watch.rollingMill.badDelivery && !watch.rollingMill.overflow.isEmpty()
                    && evidence != null && evidence.dropped()) {
                evidence = new ScopeEvidence(evidence.foreign(), false, evidence.itemRows(),
                        evidence.blockRows(), evidence.bridgeOwned(), evidence.otherBlockChange());
            }
            if (!claimed && evidence != null && evidence.dropped() && watch.createUse != null
                    && watch.createUse.explainsSpills()) {
                evidence = new ScopeEvidence(evidence.foreign(), false, evidence.itemRows(),
                        evidence.blockRows(), evidence.bridgeOwned(), evidence.otherBlockChange());
            }
            var pedestal = watch.mysticalPedestal;
            if (pedestal != null && pedestal.complete && pedestal.admitted != null) {
                // Native ejection is at the player's feet. The direct-store target stays at the clicked block.
                evidence = acceptSpill(watch.useOn, true, watch.level, pedestal.spawnCell, evidence, watch.spills);
            }
            // A drawer gives its items out on a left click, so there what falls may be part of a left click's take too.
            ScopeEvidence handed = acceptHanded(watch.useOn || watch.handlerBefore != null, plainStore(watch), evidence,
                    watch.spills);
            watch.handed = handed != evidence;
            evidence = handed;
            ScopeEvidence accepted = acceptSpill(watch.useOn, watch.answer == null && watch.moduleInstall == null,
                    watch.level, watch.position, evidence, watch.spills);
            watch.spillAccepted = accepted != evidence;
            evidence = accepted;
            refusal = claimed ? null : rollingMillCommandRefusal(watch);
            if (refusal == null) refusal = scopeGuards(claimed, evidence);
            if (refusal == null) refusal = readerCommandRefusal(watch);
            if (refusal == null) refusal = record(watch);
            else if (refusal == Refusal.ITEM_DROPPED && (watch.useOn || watch.handlerBefore != null) && onlyDropped(evidence)
                    && plainStore(watch) && !watch.spills.overflowed) {
                watch.spills.unidentified = watch.spills.entries.isEmpty();
                watch.unprovenDrop = true;
                if (record(watch) == Refusal.RECORDED_UNVERIFIED) refusal = Refusal.RECORDED_UNVERIFIED;
            } else if (!claimed) {
                Refusal stoveCommand = stoveCommandRefusal(watch);
                if (stoveCommand != null) refusal = stoveCommand;
                amendmentsCommandRefusal(watch);
                Refusal createCommand = createCommandRefusal(watch);
                if (createCommand != null) refusal = createCommand;
            }
            if (refusal == Refusal.ITEM_DROPPED && pedestal != null && pedestal.commandTainted(watch)
                    && pedestal.storeChanged(watch)) {
                refuseMysticalPedestalCommand();
            }
            // Something was taken out and something fell, but nothing proves it fell to him: one counted gap.
            if ((watch.useOn || watch.handlerBefore != null) && !watch.spills.overflowed && gapOwed(watch, refusal, evidence)) {
                UniversalContainerTracker.reportUnattributableAction(null, watch.copiedPut
                        ? "Creative put that leaves the item in the hand" : watch.lostUnseen
                        ? "Creative take that gives nothing" : "Take with an unproven drop");
            } else if (!claimed && pourUnproven(watch, refusal)) {
                UniversalContainerTracker.reportUnattributableAction(null, "Fluid moved without a matching container");
            }
            // What a command or another player's action lets fall is masked, so the count above never sees it.
            if (refusal == Refusal.ITEM_DROPPED && watch.spills.overflowed && watch.handlerBefore == null && plainStore(watch)
                    && !DirectStoreSources.feedingTroughHolder(watch.blockEntity)
                    && (watch.foreignSeen || commandInClick(watch)) && storeLost(watch)) {
                UniversalContainerTracker.reportUnattributableAction(null, watch.foreignSeen
                        ? "Item dropped from a block during another player's action" : "Item dropped from a block during command");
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

    /**
     * Whether this click hides an item no row speaks of. That is asked item by item, so a row and a gap never speak of the
     * same item. With no row at the one proven store, any other loss beside an unproven drop counts too.
     */
    private static boolean gapOwed(Watch watch, Refusal refusal, ScopeEvidence evidence) {
        if (watch.commandGap) return false;
        if (watch.keptBack || watch.fallenLost || watch.copiedPut || watch.lostUnseen) return true;
        if (refusal == Refusal.RECORDED_UNVERIFIED || watch.storeUnproven) return false;
        return (watch.handed ? refusal == Refusal.UNBALANCED
                : (refusal == Refusal.ITEM_DROPPED || watch.unprovenDrop) && onlyDropped(evidence)) && storeLost(watch);
    }

    /** Whether the same store, still there, holds less of some item than at the click's start. False when unread. */
    private static boolean storeLost(Watch watch) {
        try {
            if ((watch.answer == null && !plainStore(watch)) || watch.vanishing
                    || worldGuards(watch.expected, new LiveWorld(watch)) != null) return false;
            Map<InventoryItemIdentity, Long> before;
            Map<InventoryItemIdentity, Long> after;
            if (watch.answer == null) {
                var now = DirectStoreSources.read(watch.blockEntity, watch.layout);
                var selection = DirectStoreSources.select(watch.before, now);
                if (selection.outcome() == DirectStoreSources.Outcome.ONE) {
                    before = DirectStoreSources.totals(watch.before.get(selection.index()));
                    after = DirectStoreSources.totals(now.get(selection.index()));
                } else {
                    var handler = watch.handlerBefore == null ? null
                            : DirectStoreSources.handlerStore(watch.level, watch.position, watch.blockEntity);
                    if (handler == null) return false;
                    before = DirectStoreSources.totals(watch.handlerBefore.contents());
                    after = DirectStoreSources.totals(handler.contents());
                }
            } else {
                var now = DirectStoreReaders.again(watch.answer, watch.level);
                if (now == null) return false;
                before = storeTotals(watch.readerBefore, false);
                after = storeTotals(now, false);
            }
            for (Map.Entry<InventoryItemIdentity, Long> had : before.entrySet()) {
                if (after.getOrDefault(had.getKey(), 0L) < had.getValue()) return true;
            }
            return false;
        } catch (DirectStoreSources.Unreadable | RuntimeException unreadable) {
            return false;
        }
    }

    /** Whether a use-on watch owns the withdrawal when its store vanishes before the observer runs. */
    static boolean watchesVanishedStore(Watch watch, boolean use, boolean hadBreakSession) {
        if (watch == null || watch.ended) return false;
        Set<Rule> rules = watch.readerBefore != null ? watch.readerBefore.rules()
                : watch.answer == null && DirectStoreSources.placedItem(watch.blockEntity) ? Set.of(Rule.VANISH_OWNER) : Set.of();
        return vanishedOwner(watch.useOn, use, hadBreakSession, rules) && storeGone(watch.expected, new LiveWorld(watch));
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
        boolean placedItem = watch.answer == null;
        // A click on the plate itself throws everything out: only the one stack the game handed to him is his take.
        if (placedItem && !watch.spills.entries.isEmpty()
                && (watch.spills.entries.size() > 1 || !watch.spills.allHanded())) watch.spills.overflowed = true;
        Refusal result = finish(watch, evidence);
        if (placedItem && lastItemUnproven(watch, result)) {
            UniversalContainerTracker.reportUnattributableAction(null, "Last item of a block that went with it");
        }
        return vanishedLocation(result, watch.target0);
    }

    /** Whether the items of a block that went with them left without a row, and no gap has been counted for them yet. */
    private static boolean lastItemUnproven(Watch watch, Refusal result) {
        if (watch.commandGap || watch.keptBack || watch.fallenLost || watch.copiedPut || watch.lostUnseen) return false;
        return result == Refusal.ITEM_DROPPED || result == Refusal.UNBALANCED || result == Refusal.NO_LOCATION
                || result == Refusal.FOREIGN_ACTION;
    }

    static AuditLocation vanishedLocation(Refusal result, Optional<ContainerTarget> target) {
        return result == Refusal.RECORDED || result == Refusal.RECORDED_UNVERIFIED ? target.map(where ->
                AuditLocation.of(where.dimensionId(), where.x(), where.y(), where.z())).orElse(null) : null;
    }

    /**
     * A command was running when a click on a registered reader's store began, or ran in it: the move may be its. When the
     * store did change, that is one counted gap.
     */
    private static Refusal readerCommandRefusal(Watch watch) {
        if (watch.answer == null || !watch.readerCommandAtBegin && !CommandPresence.inCommand()
                && watch.commandAtBegin == CommandEntryCount.count()) return null;
        if (readerStoreChanged(watch)) {
            watch.commandGap = true;
            UniversalContainerTracker.reportUnattributableAction(null, "Reader store change during command");
        }
        return Refusal.FOREIGN_ACTION;
    }

    /** Whether the clicked block's reader shows other items than at the click's start. False when it cannot be read. */
    private static boolean readerStoreChanged(Watch watch) {
        try {
            Map<InventoryItemIdentity, Long> before = storeTotals(watch.readerBefore, false);
            if (watch.vanishing) return !before.isEmpty();
            DirectStoreReaders.Store now = DirectStoreReaders.again(watch.answer, watch.level);
            return now != null && now.holder() == watch.blockEntity && !before.equals(storeTotals(now, false));
        } catch (RuntimeException unreadable) {
            return false;
        }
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

    /**
     * A click that no number in the block shows. A full drawer or barrel with a void upgrade swallowed what he put in; a
     * drawer with the creative vending upgrade swallows and gives without end. Everything in the block is as it was, its
     * look included, and all that moved is of the kinds it holds and went one way.
     */
    private static boolean unseenMove(Watch watch, DirectStoreSources.HandlerStore after,
                                      Map<InventoryItemIdentity, Long> playerAfter) {
        if (watch.otherJoined || !watch.handlerBefore.sameWithEndlessUpgrade(after)) return false;
        boolean vending = watch.handlerBefore.vending();
        Set<InventoryItemIdentity> kinds = DirectStoreSources.totals(after.contents()).keySet();
        var moved = UnverifiedMoves.net(watch.playerBefore, CreativeSkips.apply(playerAfter,
                watch.creative == null ? Map.of() : watch.creative.changes()), Map.of());
        // With no room at all everything fell, and only what fell shows the take.
        TransactionDirection way = moved.isEmpty() ? TransactionDirection.WITHDRAWAL : moved.getFirst().direction();
        if (way == TransactionDirection.WITHDRAWAL && !vending || moved.isEmpty() && !watch.handed) return false;
        if (!moved.stream().allMatch(transfer -> transfer.direction() == way && kinds.contains(transfer.item()))) {
            return false;
        }
        watch.gaveWithoutEnd = way == TransactionDirection.WITHDRAWAL;
        return true;
    }

    /** In creative Storage Drawers handles a left click in a listener and cancels it, just as a script would. */
    private static boolean ownClickAlone(Watch watch) {
        return watch.ownClick || !watch.useOn && watch.expected.mode() == GameType.CREATIVE;
    }

    /**
     * Whether the block itself moved what {@code moved} says. One that voids, or gives without end, never shows the whole
     * number, also when it had a little room left: a fee or a gift of a script would be counted in. An upgrade put in and a
     * pulled drawer show in the block's own data.
     */
    private static boolean blockMovedIt(Watch watch, List<PhysicalInventoryActionCorrelator.Transfer> moved) {
        if (!watch.handlerMoved || watch.handlerBefore == null || watch.handlerBefore.whole() == null
                || watch.upgradeIn || watch.drawersOut != 0) return true;
        return watch.handlerBefore.tellsWhatMoved() ? toldByDrawer(watch, moved)
                : moved.isEmpty() || ownClickAlone(watch);
    }

    /** Items that no block shows left or reached the player, and the block's own click did not move them, or not alone. */
    private static Refusal unseenGap(Watch watch) {
        watch.commandGap = true;
        UniversalContainerTracker.reportUnattributableAction(null, "Items moved in a click that the block did not move");
        return Refusal.UNPROVEN_STORE;
    }

    /** Whether the ME network may have a part in what {@code moved} says of the item in the clicking hand. */
    private static boolean filledUp(Watch watch, List<PhysicalInventoryActionCorrelator.Transfer> moved) {
        return RestockSwitch.installed() && watch.useOn && RestockSwitch.mayHaveFilled(watch.player, watch.held,
                held -> moved.stream().anyMatch(transfer -> transfer.item().stackWithCount(1).is(held)));
    }

    /** One gap for the click, and no row at all. */
    private static Refusal filledUpGap(Watch watch, Refusal refusal) {
        watch.commandGap = true;
        UniversalContainerTracker.reportUnattributableAction(null, "Items moved in a click with Restock on");
        return refusal;
    }

    /** The clicked drawer's own insert took, or its own extract gave, {@code count} of {@code item}. */
    static void noteDrawerMove(Watch watch, Object drawer, TransactionDirection direction, ItemStack item, long count) {
        if (watch == null || watch.ended || drawer != watch.blockEntity || item.isEmpty() || count <= 0) return;
        watch.drawerMoved.merge(InventoryItemIdentity.of(item),
                direction == TransactionDirection.DEPOSIT ? count : -count, Long::sum);
    }

    /** Whether {@code moved} is exactly what the drawer's own calls took and gave: not a fee or a gift of a script. */
    private static boolean toldByDrawer(Watch watch, List<PhysicalInventoryActionCorrelator.Transfer> moved) {
        Map<InventoryItemIdentity, Long> left = new LinkedHashMap<>(watch.drawerMoved);
        for (var transfer : moved) {
            left.merge(transfer.item(), transfer.direction() == TransactionDirection.DEPOSIT
                    ? -transfer.quantity() : transfer.quantity(), Long::sum);
        }
        return left.values().stream().allMatch(count -> count == 0);
    }

    /** The block's item handler after a click that moved something behind it, and how many upgrades came out of the hand. */
    private record HandlerMove(DirectStoreSources.HandlerStore after, long upgrades) { }

    /** Null when nothing moved behind the handler seen at begin. One that is missing now, or fails, is unreadable. */
    private static HandlerMove handlerMove(Watch watch, Map<InventoryItemIdentity, Long> playerAfter)
            throws DirectStoreSources.Unreadable {
        DirectStoreSources.HandlerStore after;
        try {
            after = DirectStoreSources.handlerStore(watch.level, watch.position, watch.blockEntity);
        } catch (RuntimeException | LinkageError failed) {
            throw new DirectStoreSources.Unreadable("handler");
        }
        if (after == null) throw new DirectStoreSources.Unreadable("handler");
        watch.drawersOut = after.missing() - watch.handlerBefore.missing();
        boolean shownChanged = DirectStoreSources.changed(watch.handlerBefore.contents(), after.contents());
        long upgrades = 0;
        // The creative vending upgrade itself changes the number of what the drawer already holds.
        if (!watch.held.isEmpty() && (!shownChanged || DirectStoreSources.vendingUpgrade(watch.held))) {
            upgrades = watch.handlerBefore.upgradesGained(watch.held, after);
        }
        watch.upgradeIn = upgrades != 0;
        // An empty drawer pulled out or set back: only the block's own note that it is missing shows it.
        return shownChanged || upgrades != 0 || watch.drawersOut != 0 || unseenMove(watch, after, playerAfter)
                ? new HandlerMove(after, upgrades) : null;
    }

    private static Refusal record(Watch watch) {
        useCanceledLater(watch);
        Refusal createCommand = createCommandRefusal(watch);
        if (createCommand != null) return createCommand;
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
        if (watch.rollingMill != null && world == Refusal.PLAYER_CHANGED) {
            world = worldGuards(watch.expected, new LiveWorld(watch), true);
        }
        if (watch.vanishing) world = vanishedGuards(watch.expected, new LiveWorld(watch), world);
        if (world == Refusal.BLOCK_CHANGED && !firstClothPut && watch.clothFrame != null) {
            WorldView now = new LiveWorld(watch);
            clothItem = finalClothTake(watch, provenClothUse(watch), now);
            if (!clothItem.isEmpty()) world = now.lootPending() ? Refusal.LOOT_PENDING : null;
        }
        if (world != null) return world;
        boolean chickenNest = watch.answer == null && (DirectStoreSources.chickenNestBlock(watch.block)
                || DirectStoreSources.chickenNestHolder(watch.blockEntity));
        boolean feedingTrough = watch.answer == null && (DirectStoreSources.feedingTroughBlock(watch.block)
                || DirectStoreSources.feedingTroughHolder(watch.blockEntity));
        List<PhysicalInventoryActionCorrelator.Transfer> poured = provenPour(watch);
        List<PhysicalInventoryActionCorrelator.Transfer> transfers;
        List<DestroyedPart> destroyed;
        if (watch.rollingMill != null) {
            DirectStoreReaders.Store after = DirectStoreReaders.again(watch.answer, watch.level);
            if (after == null || !watch.position.equals(after.position()) || after.holder() != watch.blockEntity) {
                return Refusal.READER_GONE;
            }
            try {
                transfers = watch.rollingMill.balance(watch, after.rollingMill());
            } catch (DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
            destroyed = List.of();
        } else if (watch.moduleInstall != null) {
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
        } else if (poured != null) {
            transfers = poured;
            destroyed = List.of();
        } else if (watch.pourOnly) {
            return watch.pour.moved() ? Refusal.UNBALANCED : Refusal.NO_CHANGE;
        } else if (watch.createHand != null) {
            transfers = watch.createUse == null ? List.of() : watch.createUse.confirmed();
            if (transfers.isEmpty() && readerStoreChanged(watch)) {
                watch.commandGap = true; // one click, one gap
                UniversalContainerTracker.reportUnattributableAction(null, "Create hand transfer without proof");
                return Refusal.UNBALANCED;
            }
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
                if (watch.connected != null) after = List.of();
                else after = DirectStoreSources.read(watch.blockEntity, watch.layout);
                selection = DirectStoreSources.select(watch.before, after);
                watch.storesBefore = watch.before;
                watch.storesAfter = after;
                playerAfter = playerTotals(watch.inventory);
            } catch (DirectStoreSources.Unreadable unreadable) {
                return Refusal.UNREADABLE;
            }
            // Altar, nest, trough, Amendments' lectern and a cloth's first and last item have a check of their own below.
            boolean ownCheck = watch.altar != null || chickenNest || feedingTrough || watch.amendmentsTake != null
                    || !clothItem.isEmpty();
            boolean itemsMoved = selection.outcome() == DirectStoreSources.Outcome.ONE
                    || (selection.outcome() == DirectStoreSources.Outcome.NONE && !playerAfter.equals(watch.playerBefore)
                    && watch.before.stream().anyMatch(DirectStoreSources.Reading::proven));
            if (!ownCheck && itemsMoved && (watch.foreignSeen || commandInClick(watch))) {
                watch.commandGap = true;
                UniversalContainerTracker.reportUnattributableAction(null, watch.foreignSeen
                        ? "Item move at a block during another player's action" : "Item move at a block during command");
                return watch.foreignSeen ? Refusal.FOREIGN_ACTION : Refusal.BLOCK_CHANGED;
            }
            // No store read directly gave an answer: whether items moved behind the block's item handler instead.
            DirectStoreSources.Outcome outcome = selection.outcome();
            DirectStoreSources.HandlerStore handlerAfter = null;
            long upgrades = 0; // an upgrade out of the hand: no handler shows the places a drawer keeps those in
            if (watch.handlerBefore != null && (outcome == DirectStoreSources.Outcome.NONE
                    || outcome == DirectStoreSources.Outcome.UNPROVEN)) {
                try {
                    HandlerMove move = handlerMove(watch, playerAfter);
                    if (move != null) {
                        handlerAfter = move.after();
                        upgrades = move.upgrades();
                    }
                } catch (DirectStoreSources.Unreadable unreadable) {
                    return Refusal.UNREADABLE;
                }
            }
            List<ConnectedStores.Put> puts = null;
            if (watch.connected != null) {
                try {
                    var moved = leftThePlayer(watch, playerAfter);
                    puts = watch.ownClick ? watch.connected.puts(watch.level, moved, watch.otherJoined)
                            : watch.connected.arrived(watch.level, moved, watch.playerBefore, watch.playerAtUse,
                                    watch.otherJoined);
                } catch (RuntimeException | LinkageError unreadable) {
                    return Refusal.UNREADABLE;
                }
            }
            if (handlerAfter != null || puts != null) {
                watch.handlerMoved = true;
                if (handlerAfter != null) {
                    watch.storesBefore = with(watch.before, watch.handlerBefore.contents());
                    watch.storesAfter = with(after, handlerAfter.contents());
                }
                if (commandInClick(watch)) {
                    watch.commandGap = true;
                    UniversalContainerTracker.reportUnattributableAction(null, "Item handler move during command");
                    return Refusal.BLOCK_CHANGED;
                }
                if (watch.foreignSeen) {
                    watch.commandGap = true;
                    UniversalContainerTracker.reportUnattributableAction(null, "Item handler move during another player's action");
                    return Refusal.FOREIGN_ACTION;
                }
                if (puts != null && watch.connected.tooMany()) {
                    watch.commandGap = true;
                    UniversalContainerTracker.reportUnattributableAction(null, "Put into a controller with too many places");
                    return Refusal.UNREADABLE;
                }
                if (RestockSwitch.installed() && puts != null
                        && puts.stream().anyMatch(put -> filledUp(watch, put.marked()))) {
                    return filledUpGap(watch, Refusal.UNPROVEN_STORE);
                }
                boolean leftOver = puts != null && watch.connected.leftOver();
                Refusal gap = leftOver ? unseenGap(watch) : null;
                if (puts != null && !puts.isEmpty() && !watch.handed && !watch.spillAccepted && !watch.unprovenDrop) {
                    Refusal recorded = recordConnected(watch, puts);
                    if (recorded != null) return recorded;
                }
                if (leftOver) return gap;
                // Items moved, but not this block's own saved ones: they are another block's, as at a controller.
                // An upgrade put into a linked barrel went to the whole group, which this block does not save either.
                outcome = handlerAfter != null
                        && (upgrades > 0 && !handlerAfter.linked() || watch.handlerBefore.ownItemsMoved(handlerAfter))
                        ? DirectStoreSources.Outcome.ONE : DirectStoreSources.Outcome.UNPROVEN;
            }
            watch.storeUnproven = outcome == DirectStoreSources.Outcome.MANY
                    || outcome == DirectStoreSources.Outcome.UNPROVEN;
            switch (outcome) {
                case NONE -> {
                    return Refusal.NO_CHANGE;
                }
                case MANY -> {
                    return clothItem.isEmpty() ? recordUnverified(watch, playerAfter, Refusal.MANY_STORES)
                            : Refusal.MANY_STORES;
                }
                case UNPROVEN -> {
                    return clothItem.isEmpty() ? recordUnverified(watch, playerAfter, Refusal.UNPROVEN_STORE)
                            : Refusal.UNPROVEN_STORE;
                }
                default -> { }
            }
            if (altarCommandTainted(watch)) return refuseAltarCommand();
            Map<InventoryItemIdentity, Long> storeBefore = DirectStoreSources.totals(handlerAfter != null
                    ? watch.handlerBefore.contents() : watch.before.get(selection.index()));
            Map<InventoryItemIdentity, Long> storeAfter = DirectStoreSources.totals(handlerAfter != null
                    ? handlerAfter.contents() : after.get(selection.index()));
            if (upgrades > 0) {
                InventoryItemIdentity upgrade = InventoryItemIdentity.of(watch.held);
                storeBefore = Map.of();
                storeAfter = Map.of(upgrade, upgrades);
                // Creative: Storage Drawers leaves the hand alone, and the upgrade is in the drawer all the same.
                if (watch.expected.mode() == GameType.CREATIVE
                        && playerAfter.getOrDefault(upgrade, 0L).equals(watch.playerBefore.get(upgrade))) {
                    playerAfter = CreativeSkips.apply(playerAfter, Map.of(upgrade, -upgrades));
                }
            }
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
            if (feedingTrough && (!watch.useOn || !DirectStoreSources.feedingTroughBlock(watch.block)
                    || !DirectStoreSources.feedingTroughHolder(watch.blockEntity)
                    || watch.before.size() != 1 || watch.before.getFirst().ownership().isEmpty())) {
                return Refusal.UNPROVEN_STORE;
            }
            if (feedingTrough && watch.foreignSeen) return Refusal.FOREIGN_ACTION;
            if (balanced == null) balanced = servingBalance(storeBefore, watch.playerBefore, storeAfter, playerAfter,
                    watch.held, watch.useOn);
            // A listed block leaves a creative hand alone by itself, so the game records no skip.
            if (balanced == null) {
                balanced = CreativeCopyStores.move(player, watch.block, watch.held, storeBefore, watch.playerBefore,
                        storeAfter, playerAfter);
            }
            if (balanced == null && watch.expected.mode() == GameType.CREATIVE) {
                // FU-300 (Owner D5): the scope's guards passed, so no other player's action and no ticket work ran in it.
                balanced = creativeBalance(CreativeStoreMoves.actor(player, false), watch.held,
                        watch.creative == null ? Map.of() : watch.creative.changes(),
                        storeBefore, watch.playerBefore, storeAfter, playerAfter);
                if (balanced == null) balanced = framedShelfBalance(watch, storeBefore, storeAfter, playerAfter);
                // A vessel the click used up stays set aside in creative too, so both modes write the one take.
                if (balanced == null) balanced = servingBalance(storeBefore, watch.playerBefore, storeAfter,
                        CreativeSkips.apply(playerAfter, watch.creative == null ? Map.of() : watch.creative.changes()),
                        watch.held, watch.useOn);
            }
            if (watch.altar != null) {
                try {
                    balanced = watch.altar.balance(watch, after, playerAfter, balanced);
                } catch (IllegalAccessException unreadable) {
                    return Refusal.UNREADABLE;
                }
                // The altar's own proof decides its one store: a move it refuses never becomes an unverified row.
                if (balanced == null) return Refusal.UNBALANCED;
            }
            if (watch.unprovenDrop) balanced = null;
            // What fell to the player is part of his take, so only the balance with it decides.
            Map<InventoryItemIdentity, Long> moved = watch.creative == null ? playerAfter
                    : CreativeSkips.apply(playerAfter, watch.creative.changes());
            if (watch.handed) balanced = handedBalance(storeBefore, watch.playerBefore, storeAfter, moved,
                    watch.spills);
            if (watch.handed && balanced == null) balanced = handedServing(storeBefore, watch.playerBefore, storeAfter,
                    moved, watch.spills, watch.held, watch.useOn);
            // With a spill, the altar's exact list above is a gate only; spillBalance supplies the rows.
            if (watch.spillAccepted) balanced = spillBalance(storeBefore, watch.playerBefore, storeAfter, playerAfter,
                    watch.spills);
            watch.lostUnseen = balanced == null && watch.expected.mode() == GameType.CREATIVE
                    && watch.spills.entries.isEmpty() && CreativeCopyStores.lostUnseen(watch.block, watch.useOn, watch.held,
                    storeBefore, watch.playerBefore, storeAfter, moved);
            if (balanced == null) return clothItem.isEmpty()
                    ? recordUnverified(watch, playerAfter, Refusal.UNBALANCED) : Refusal.UNBALANCED;
            transfers = balanced;
            destroyed = List.of();
        } else {
            DirectStoreReaders.Store after = watch.vanishing ? null : DirectStoreReaders.again(watch.answer, watch.level);
            if (!watch.vanishing && (after == null || !watch.position.equals(after.position())
                    || after.holder() != watch.blockEntity)) return Refusal.READER_GONE;
            ReadBalance reading;
            try {
                Map<InventoryItemIdentity, Long> playerNow = playerTotals(watch.inventory);
                reading = balanceReader(watch, after, playerNow);
                // Creative: what the game left in the hand, or deleted for lack of room, moved as it does in survival.
                Map<InventoryItemIdentity, Long> skips = watch.creative == null ? Map.of() : watch.creative.changes();
                if (reading == null && !skips.isEmpty()) {
                    playerNow = CreativeSkips.apply(playerNow, skips);
                    reading = balanceReader(watch, after, playerNow);
                }
                if (reading == null && after != null) watch.copiedPut = copiedHand(watch,
                        storeTotals(watch.readerBefore, false), storeTotals(after, false), playerNow);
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
        createCommand = createCommandRefusal(watch);
        if (createCommand != null) return createCommand;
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
        if (feedingTrough && (watch.feedingTroughCommandAtBegin || CommandPresence.inCommand()
                || watch.commandAtBegin != CommandEntryCount.count())) {
            UniversalContainerTracker.reportUnattributableAction(null, "Feeding Trough change during command");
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
        Refusal millCommand = rollingMillCommandRefusal(watch);
        if (millCommand != null) return millCommand;
        // A creative hand may keep the bucket it used. Then nothing shows that the block handed over the other one.
        boolean lonePour = poured != null && transfers == poured && poured.size() == 1;
        // These three saw the mod's own code move the items; every other row, a bucket's too, rests on numbers that fit.
        boolean seen = transfers != poured && (watch.createHand != null || watch.rotor != null || watch.moduleInstall != null);
        boolean unsure = lonePour || !seen && movedByAnother(watch);
        if (unsure && !destroyed.isEmpty()) {
            // The rows of an item destroyed for lack of room have no "not verified" form.
            watch.commandGap = true;
            UniversalContainerTracker.reportUnattributableAction(null, "Item destroyed in a canceled click");
            return Refusal.NOT_DESTROYED;
        }
        boolean lossEnabled = !destroyed.isEmpty() && (ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)
                || ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT));
        if (!lossEnabled) {
            if (!anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) return Refusal.POLICY;
        }
        Refusal command = readerCommandRefusal(watch);
        if (command != null) return command;
        RecordingGate manager = RecordingGate.get();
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
        Refusal[] lateCreateRefusal = {null};
        boolean handed = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            // Keep this action's rows local until all row preparation and the final command check finish.
            List<TrailEntry> normalized = new ArrayList<>();
            for (InventoryTransactionEvidence row : rows(watch.when, player.getUUID(), name, session, transfers,
                    where, ContainerTransactionRecordingPolicy::enabled)) {
                normalized.addAll(InventoryTransactionNormalizer.toAuditRecords(
                        unsure ? UnverifiedMoves.marked(row) : row, manager.canAcceptAuditWrite()));
            }
            lateCreateRefusal[0] = createCommandRefusal(watch);
            if (lateCreateRefusal[0] != null) return;
            batch.addAll(normalized);
            for (TrashMoveWriter.Records loss : losses) batch.addAll(loss.records());
        });
        if (lateCreateRefusal[0] != null) return lateCreateRefusal[0];
        if (!handed) return Refusal.FAILED;
        return unsure ? Refusal.RECORDED_UNVERIFIED : Refusal.RECORDED;
    }

    /**
     * A bucket emptied into the block or filled from it, when the block's own fluid proves it and none of its item
     * stores changed. Null otherwise: the other rules then decide the click.
     */
    private static List<PhysicalInventoryActionCorrelator.Transfer> provenPour(Watch watch) {
        if (watch.pour == null || watch.foreignSeen || commandInClick(watch)) return null;
        // An item that fell may be picked up by anyone: no row says who has it.
        if (watch.handed || watch.spillAccepted || watch.unprovenDrop) return null;
        try {
            var playerAfter = playerTotals(watch.inventory);
            var transfers = watch.pour.transfers(watch.playerBefore, playerAfter,
                    watch.expected.mode() == GameType.CREATIVE);
            if (transfers == null) return null;
            boolean itemsMoved = watch.pourOnly ? pourItemsMoved(watch) : watch.createHand != null
                    ? watch.createUse != null && !watch.createUse.transfers.isEmpty() || readerStoreChanged(watch)
                            || DirectStoreReaders.again(watch.answer, watch.level) == null
                    : DirectStoreSources.select(watch.before, DirectStoreSources.read(watch.blockEntity, watch.layout))
                            .outcome() != DirectStoreSources.Outcome.NONE
                            || (watch.handlerBefore != null ? handlerMove(watch, playerAfter) != null : pourItemsMoved(watch));
            return itemsMoved ? null : transfers;
        } catch (DirectStoreSources.Unreadable unreadable) {
            return null;
        }
    }

    private static void askPourItems(Watch watch) {
        watch.pourItemsAsked = true;
        try {
            watch.pourItems = DirectStoreSources.handlerItems(watch.level, watch.position, watch.blockEntity);
        } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
            watch.pourItemsUnread = true;
        }
    }

    /** Whether the item handler that no other rule watches shows other items now, or cannot say. */
    private static boolean pourItemsMoved(Watch watch) {
        if (!watch.pourItemsAsked) return false;
        if (watch.pourItemsUnread) return true;
        try {
            var now = DirectStoreSources.handlerItems(watch.level, watch.position, watch.blockEntity);
            return watch.pourItems == null || now == null ? watch.pourItems != now
                    : DirectStoreSources.changed(watch.pourItems, now);
        } catch (DirectStoreSources.Unreadable | RuntimeException | LinkageError unreadable) {
            return true;
        }
    }

    /** Whether fluid and an item both moved, the click wrote no row for it, and no gap has been counted yet. */
    private static boolean pourUnproven(Watch watch, Refusal refusal) {
        if (watch.pour == null || watch.commandGap || refusal == Refusal.RECORDED || refusal == Refusal.RECORDED_UNVERIFIED
                || refusal == Refusal.POLICY || refusal == Refusal.NOT_ADMITTED || refusal == Refusal.FAILED) return false;
        try {
            return watch.pour.moved() && (!watch.spills.entries.isEmpty() || watch.spills.overflowed
                    || !playerTotals(watch.inventory).equals(watch.playerBefore));
        } catch (DirectStoreSources.Unreadable unreadable) {
            return false;
        }
    }

    /** Whether a command was running when the click began, is running now, or ran in between: what moved may be its. */
    private static boolean commandInClick(Watch watch) {
        return watch.commandActiveAtBegin || CommandPresence.inCommand()
                || watch.commandAtBegin != CommandEntryCount.count()
                || watch.modCommandsAtBegin != CommandEntryCount.modCommands();
    }

    /** What the player has less or more of since the click began; what creative kept in the hand counts, a worn tool not. */
    private static List<PhysicalInventoryActionCorrelator.Transfer> leftThePlayer(
            Watch watch, Map<InventoryItemIdentity, Long> playerAfter) {
        Map<InventoryItemIdentity, Long> moved = CreativeSkips.apply(playerAfter,
                watch.creative == null ? Map.of() : watch.creative.changes());
        return UnverifiedMoves.net(UnverifiedMoves.settled(watch.playerBefore, moved, watch.slotsBefore,
                slots(watch.inventory), (was, became) -> false), moved, Map.of());
    }

    /**
     * One put at each block behind the clicked controller that received items, none at the controller. Null, with nothing
     * written, when one of those blocks cannot be named: the one marked put at the controller then stands for all.
     */
    private static Refusal recordConnected(Watch watch, List<ConnectedStores.Put> puts) {
        List<ContainerTarget> targets = new ArrayList<>(puts.size());
        for (ConnectedStores.Put put : puts) {
            if (DirectStoreClaims.claimed(watch.level, put.position())) return Refusal.CLAIMED;
            ContainerTarget block = blockTarget(watch.level, put.position(),
                    watch.level.getBlockState(put.position()).getBlock());
            var target = PhysicalContainerLocationBinding.capture(watch.level, block, List.of(put.holder()), () -> true)
                    .flatMap(PhysicalContainerLocationBinding::currentTarget);
            if (target.isEmpty()) return null;
            targets.add(target.get());
        }
        if (!ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)) return Refusal.POLICY;
        RecordingGate manager = RecordingGate.get();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        UUID player = watch.player.getUUID();
        String name = watch.player.getGameProfile().getName();
        List<InventoryTransactionEvidence> rows = new ArrayList<>();
        boolean unsure = canceled(watch);
        for (int i = 0; i < puts.size(); i++) {
            // Each block's rows, and its marked ones, are an action of their own: rows are numbered from 1 in each.
            var own = rows(watch.when, player, name, NEXT_SESSION.incrementAndGet(), puts.get(i).own(), targets.get(i),
                    ContainerTransactionRecordingPolicy::enabled);
            rows.addAll(unsure ? own.stream().map(UnverifiedMoves::marked).toList() : own);
            rows.addAll(UnverifiedMoves.rows(watch.when, player, name, NEXT_SESSION.incrementAndGet(),
                    puts.get(i).marked(), targets.get(i), ContainerTransactionRecordingPolicy::enabled));
        }
        boolean handed = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            for (InventoryTransactionEvidence row : rows) {
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()));
            }
        });
        if (!handed) return Refusal.FAILED;
        return !unsure && puts.stream().allMatch(put -> put.marked().isEmpty())
                ? Refusal.RECORDED : Refusal.RECORDED_UNVERIFIED;
    }

    private static Refusal recordUnverified(Watch watch, Map<InventoryItemIdentity, Long> playerAfter, Refusal trigger) {
        // A left click counts only where items moved behind the block's item handler: a drawer gives its items out on one.
        boolean itemClick = watch.useOn || watch.handlerMoved;
        if (!itemClick) return watch.foreignSeen ? Refusal.FOREIGN_ACTION : trigger;
        if (watch.foreignSeen || commandInClick(watch) || altarCommandTainted(watch)) {
            // One of the block's stores did change, and nothing says by whom.
            watch.commandGap = true;
            UniversalContainerTracker.reportUnattributableAction(null, watch.foreignSeen
                    ? "Unverified item move during another player's action" : "Unverified item move during command");
            return watch.foreignSeen ? Refusal.FOREIGN_ACTION : trigger;
        }
        // The items creative kept or discarded count as moved, so creative writes the rows survival writes.
        Map<InventoryItemIdentity, Long> moved = CreativeSkips.apply(playerAfter,
                watch.creative == null ? Map.of() : watch.creative.changes());
        // A tool that only wore in its slot never left the player.
        Map<InventoryItemIdentity, Long> before = UnverifiedMoves.settled(watch.playerBefore, moved, watch.slotsBefore,
                slots(watch.inventory), (was, became) -> throughStore(watch, was, became));
        Map<InventoryItemIdentity, Long> withFallen = new LinkedHashMap<>(moved);
        boolean counted = addFallen(watch, before, withFallen);
        // Every "dropped" row sets the scope's item-row guard, so none can reach this path.
        var all = UnverifiedMoves.net(before, withFallen, Map.of());
        // A kind of item that also fell and is not proven his: the inventory alone cannot say how many of it he moved.
        var known = counted ? all
                : all.stream().filter(transfer -> !watch.spills.holds(transfer.item())).toList();
        // Nobody can tell whether the serving fell to him or to the player beside him. The bowl it used up is no put.
        var transfers = !watch.sharedPlace ? known
                : known.stream().filter(transfer -> !usedUpVessel(watch, transfer)).toList();
        if (!blockMovedIt(watch, transfers)) {
            watch.commandGap = true;
            UniversalContainerTracker.reportUnattributableAction(null, "Items moved in a click that the drawer did not move");
            return trigger;
        }
        if (filledUp(watch, transfers)) return filledUpGap(watch, trigger);
        watch.keptBack = transfers.size() != all.size();
        watch.fallenLost = !counted && storeLostWhatFell(watch);
        for (int i = 0; i < watch.storesAfter.size() && !watch.copiedPut; i++) {
            watch.copiedPut = copiedHand(watch, DirectStoreSources.totals(watch.storesBefore.get(i)),
                    DirectStoreSources.totals(watch.storesAfter.get(i)), moved);
        }
        if (transfers.isEmpty()) return trigger;
        Optional<ContainerTarget> target = watch.location.currentTarget();
        if (target.isEmpty()) return Refusal.NO_LOCATION;
        if (!anyEnabled(transfers, ContainerTransactionRecordingPolicy::enabled)) return Refusal.POLICY;
        RecordingGate manager = RecordingGate.get();
        if (!manager.admitCapture()) return Refusal.NOT_ADMITTED;
        long session = NEXT_SESSION.incrementAndGet();
        if (session <= 0) return Refusal.FAILED;
        ServerPlayer player = watch.player;
        String name = player.getGameProfile().getName();
        boolean handed = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            for (InventoryTransactionEvidence row : UnverifiedMoves.rows(watch.when, player.getUUID(), name,
                    session, transfers, target.get(), ContainerTransactionRecordingPolicy::enabled)) {
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(row, manager.canAcceptAuditWrite()));
            }
        });
        if (!handed) return Refusal.FAILED;
        UNVERIFIED_COUNTS.get(trigger).increment();
        return Refusal.RECORDED_UNVERIFIED;
    }

    /**
     * Adds what fell in this click to what he {@code moved}: only at a block without a proof of its own, when every stack
     * was handed to him or fell in the block's own use, he lost none of them, and his gain and the fall together are
     * exactly what one of the clicked block's stores lost (a vending drawer loses nothing: there the kind must be one it
     * gives, and a drawer pulled out is told by its own name). All of it, and true, or nothing.
     */
    private static boolean addFallen(Watch watch, Map<InventoryItemIdentity, Long> before,
                                     Map<InventoryItemIdentity, Long> moved) {
        if (!plainStore(watch)) return false;
        if (!watch.handed && !watch.spillAccepted) return false;
        Map<InventoryItemIdentity, Long> fallen = new LinkedHashMap<>();
        for (Spill spill : watch.spills.entries) {
            if (spill.stack().isEmpty()) return false;
            fallen.merge(InventoryItemIdentity.of(spill.stack()), (long) spill.stack().getCount(), Long::sum);
        }
        for (var entry : fallen.entrySet()) {
            long gain = moved.getOrDefault(entry.getKey(), 0L) - before.getOrDefault(entry.getKey(), 0L);
            if (watch.drawersOut > 0 && gain + entry.getValue() == watch.drawersOut
                    && DirectStoreSources.PULLED_DRAWERS.contains(entry.getKey().registryId())) continue;
            if (gain < 0 || !(watch.gaveWithoutEnd
                    ? DirectStoreSources.totals(watch.handlerBefore.contents()).containsKey(entry.getKey())
                    : storeLostExactly(watch, entry.getKey(), gain + entry.getValue()))) return false;
        }
        fallen.forEach((item, count) -> moved.merge(item, count, Long::sum));
        return !fallen.isEmpty();
    }

    /**
     * Whether a store gained the exact item a creative player held while he has as many of it as before: the mod left the
     * hand alone and never asked the game to use the item up. A slot that only shows a copy looks the same.
     */
    private static boolean copiedHand(Watch watch, Map<InventoryItemIdentity, Long> before,
                                      Map<InventoryItemIdentity, Long> after, Map<InventoryItemIdentity, Long> moved) {
        if (watch.expected.mode() != GameType.CREATIVE || watch.held.isEmpty()) return false;
        InventoryItemIdentity item = InventoryItemIdentity.of(watch.held);
        return after.getOrDefault(item, 0L) > before.getOrDefault(item, 0L)
                && moved.getOrDefault(item, 0L).equals(watch.playerBefore.getOrDefault(item, 0L));
    }

    private static List<DirectStoreSources.Reading> with(List<DirectStoreSources.Reading> stores,
                                                         DirectStoreSources.Reading behindHandler) {
        List<DirectStoreSources.Reading> all = new ArrayList<>(stores);
        all.add(behindHandler);
        return all;
    }

    /** Whether one of the clicked block's stores, as read, lost an item of a kind that also fell. */
    private static boolean storeLostWhatFell(Watch watch) {
        for (int i = 0; i < watch.storesAfter.size(); i++) {
            Map<InventoryItemIdentity, Long> after = DirectStoreSources.totals(watch.storesAfter.get(i));
            for (var had : DirectStoreSources.totals(watch.storesBefore.get(i)).entrySet()) {
                if (after.getOrDefault(had.getKey(), 0L) < had.getValue() && watch.spills.holds(had.getKey())) return true;
            }
        }
        return false;
    }

    /** Whether one of the clicked block's stores, as read, holds exactly {@code count} of {@code item} less than before. */
    private static boolean storeLostExactly(Watch watch, InventoryItemIdentity item, long count) {
        for (int i = 0; i < watch.storesAfter.size(); i++) {
            if (DirectStoreSources.totals(watch.storesBefore.get(i)).getOrDefault(item, 0L)
                    - DirectStoreSources.totals(watch.storesAfter.get(i)).getOrDefault(item, 0L) == count) return true;
        }
        return false;
    }

    /** Whether a reading of the clicked block's stores gained {@code was} or lost {@code became}: a swap, not wear. */
    private static boolean throughStore(Watch watch, InventoryItemIdentity was, InventoryItemIdentity became) {
        for (int i = 0; i < watch.storesAfter.size(); i++) {
            Map<InventoryItemIdentity, Long> before = DirectStoreSources.totals(watch.storesBefore.get(i));
            Map<InventoryItemIdentity, Long> after = DirectStoreSources.totals(watch.storesAfter.get(i));
            if (after.getOrDefault(was, 0L) > before.getOrDefault(was, 0L)
                    || after.getOrDefault(became, 0L) < before.getOrDefault(became, 0L)) return true;
        }
        return false;
    }

    /** Whether {@code transfer} is one listed vessel gone from the clicking hand that no store of the block gained. */
    private static boolean usedUpVessel(Watch watch, PhysicalInventoryActionCorrelator.Transfer transfer) {
        return watch.useOn && transfer.direction() == TransactionDirection.DEPOSIT && transfer.quantity() == 1
                && !watch.held.isEmpty() && SERVING_VESSELS.contains(watch.held.getItem())
                && transfer.item().equals(InventoryItemIdentity.of(watch.held))
                && !throughStore(watch, transfer.item(), transfer.item());
    }

    /** A copy of every inventory slot, in order. */
    private static List<ItemStack> slots(Inventory inventory) {
        List<ItemStack> slots = new ArrayList<>(PLAYER_SLOTS);
        for (int slot = 0; slot < PLAYER_SLOTS; slot++) slots.add(inventory.getItem(slot).copy());
        return slots;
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

    /**
     * The exact balance with what fell to the player counted as his: a take that partly fits, or a swap whose old item
     * falls because there is no room. Null when any count is off, or when he also lost an item of a kind that fell (a
     * loss is never made up by a drop).
     */
    static List<PhysicalInventoryActionCorrelator.Transfer> handedBalance(Map<InventoryItemIdentity, Long> storeBefore,
                                                                          Map<InventoryItemIdentity, Long> playerBefore,
                                                                          Map<InventoryItemIdentity, Long> storeAfter,
                                                                          Map<InventoryItemIdentity, Long> playerAfter,
                                                                          Spills spills) {
        Map<InventoryItemIdentity, Long> taken = withHanded(playerBefore, playerAfter, spills);
        return taken == null ? null : balance(storeBefore, playerBefore, storeAfter, taken);
    }

    /** E3 with the same count: a serving whose meal fell for lack of room. The one held vessel it uses up is no put. */
    static List<PhysicalInventoryActionCorrelator.Transfer> handedServing(Map<InventoryItemIdentity, Long> storeBefore,
                                                                          Map<InventoryItemIdentity, Long> playerBefore,
                                                                          Map<InventoryItemIdentity, Long> storeAfter,
                                                                          Map<InventoryItemIdentity, Long> playerAfter,
                                                                          Spills spills, ItemStack held, boolean useOn) {
        Map<InventoryItemIdentity, Long> taken = withHanded(playerBefore, playerAfter, spills);
        return taken == null ? null : servingBalance(storeBefore, playerBefore, storeAfter, taken, held, useOn);
    }

    /** The player's inventory with what fell to him added; null as {@link #handedBalance} says. */
    private static Map<InventoryItemIdentity, Long> withHanded(Map<InventoryItemIdentity, Long> playerBefore,
                                                               Map<InventoryItemIdentity, Long> playerAfter,
                                                               Spills spills) {
        if (spills == null || !spills.allHanded()) return null;
        Map<InventoryItemIdentity, Long> taken = new LinkedHashMap<>(playerAfter);
        for (Spill spill : spills.entries) {
            ItemStack stack = spill.stack();
            if (stack.isEmpty()) return null;
            InventoryItemIdentity item = InventoryItemIdentity.of(stack);
            if (playerAfter.getOrDefault(item, 0L) < playerBefore.getOrDefault(item, 0L)) return null;
            taken.merge(item, (long) stack.getCount(), Long::sum);
        }
        return taken;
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

    /** {@link #balanceRead} for the clicked block's own reader; {@code playerNow} is what the player has at the close. */
    private static ReadBalance balanceReader(Watch watch, DirectStoreReaders.Store after,
                                             Map<InventoryItemIdentity, Long> playerNow) {
        return balanceRead(storeTotals(watch.readerBefore, watch.vanishing), watch.playerBefore,
                after == null ? Map.of() : storeTotals(after, false), playerNow,
                watch.readerBefore.rules(), watch.readerBefore.vessels(), watch.held, watch.useOn,
                item -> CreativeStoreMoves.hasRoomFor(watch.inventory, item));
    }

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

    /** Balances the same inventory movement as survival, including what the game skipped for this player. */
    static List<PhysicalInventoryActionCorrelator.Transfer> creativeBalance(
            CreativeStoreMoves.Actor actor, ItemStack held, Map<InventoryItemIdentity, Long> skips,
            Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> playerBefore,
            Map<InventoryItemIdentity, Long> storeAfter, Map<InventoryItemIdentity, Long> playerAfter) {
        if (skips.isEmpty()) {
            CREATIVE_NOT_AUDITED.increment();
            return null;
        }
        if (actor == null || actor.mode() != GameType.CREATIVE || !actor.admitted()
                || actor.removed() || !actor.onServerThread() || actor.otherActionOpen()) return null;
        var balanced = balance(storeBefore, playerBefore, storeAfter, CreativeSkips.apply(playerAfter, skips));
        if (balanced == null) {
            var proof = CreativeStoreMoves.prove(actor, held, storeBefore, storeAfter, playerBefore, playerAfter,
                    item -> skips.getOrDefault(item, 0L) > 0);
            if (!proof.proven()) CREATIVE_REFUSALS.get(proof.outcome()).increment();
        }
        return balanced;
    }

    /**
     * A creative click at FramedBlocks' chiseled bookshelf. Its own code hands a put book straight back, and gives none
     * to a player who already has that book (Utils.giveToPlayer), so the game itself skips nothing that could be noted.
     */
    private static List<PhysicalInventoryActionCorrelator.Transfer> framedShelfBalance(
            Watch watch, Map<InventoryItemIdentity, Long> storeBefore, Map<InventoryItemIdentity, Long> storeAfter,
            Map<InventoryItemIdentity, Long> playerAfter) {
        if (!watch.useOn || !DirectStoreSources.framedShelfHolder(watch.blockEntity) || CommandPresence.inCommand()
                || watch.commandAtBegin != CommandEntryCount.count()) return null;
        var proof = CreativeStoreMoves.prove(CreativeStoreMoves.actor(watch.player, false), watch.held, storeBefore,
                storeAfter, watch.playerBefore, playerAfter, watch.playerBefore::containsKey);
        return proof.proven() ? List.of(proof.transfer()) : null;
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

    static long countedUnverified(Refusal trigger) {
        LongAdder count = UNVERIFIED_COUNTS.get(trigger);
        return count == null ? 0 : count.sum();
    }

    /** A creative watch's store-side refusals by outcome (tests and status; own check NIT-2). */
    static long countedCreative(CreativeStoreMoves.Outcome outcome) {
        return CREATIVE_REFUSALS.get(outcome).sum();
    }

    /** Creative store-side proofs refused because the watch saw no recorded skip. */
    static long countedCreativeNotAudited() {
        return CREATIVE_NOT_AUDITED.sum();
    }

    /** Gives still noted at the end of their click, all thrown away. */
    static long countedGivesLeftOpen() {
        return GIVES_LEFT_OPEN.sum();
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
