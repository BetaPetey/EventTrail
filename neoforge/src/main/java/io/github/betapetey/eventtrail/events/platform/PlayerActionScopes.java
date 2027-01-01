package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.audit.EntryConverter;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.BlockAuditPreimage;
import io.github.betapetey.eventtrail.events.evidence.DigitalMinerParts;
import io.github.betapetey.eventtrail.events.evidence.ExplosionAuditSession;
import io.github.betapetey.eventtrail.events.evidence.ExplosionSplitLimits;
import io.github.betapetey.eventtrail.events.evidence.PlayerBreakAuditSession.MekanismBreak;
import io.github.betapetey.eventtrail.events.evidence.ScopeBlockEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.inventory.adapters.quark.QuarkSeedPouchPlantingActions;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.graves.api.GraveTakerEvidence;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.LecternMenu;
import io.github.betapetey.eventtrail.events.block.BlockEntityEvidence;
import io.github.betapetey.eventtrail.events.block.CanonicalBlockStateSnapshot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.player.BonemealEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * GF-SCOPE: the player-action scope with a committed block-change observer.
 *
 * <p>A scope opens on the server thread for a real (listed, non-FakePlayer) ServerPlayer around his use, use-on,
 * player-action (start, abort and stop destroy, release), entity-interact (never an attack: review-01 MAJOR-3, Owner
 * One Killer) and destroyBlock calls, and around the tick and the client-sent move (lead ruling 1,
 * {@code handleMoveVehicle}) of a non-living vehicle he steers (Q30; a living mount, pet, summon or dragon is never
 * his scope, P2-K2, P2-K4). Nested scopes of the same player (or of a FakePlayer) join the outermost one; another
 * real player's nested action never joins (review-01 MINOR-8). While it is open, {@code Level#setBlock} hands the
 * first unmasked preimage of every position to the scope; at close every position whose block changed writes a
 * break, place or swap row (GF-BLOCKIDENTITY rule, block families, Q12 fluids, Q21 swaps, R2-1 harvests), credited to
 * the player as an immediate-secondary actor with the held item, clicked block or steered vehicle as detail.</p>
 *
 * <p>Masks (no touch is kept): neighbour-changed callbacks of blocks other than the clicked one (never shape
 * updates, which remove a door's or bed's partner half in a survival break), the blocks that a mod only moves
 * ({@link BlockMovers}), chunk tasks run
 * inside the call, everything after bone meal is used (R2-1) except the blocks that grow in his own USE_ON click
 * with no other mask on (G-BONEMEAL: those growth touches write place and swap rows only), any command execution
 * (Q4), any explosion removing
 * blocks in that level (GF-EXPLOSIONSESSION's flag) and a Building or Mining Gadget in hand (that bridge owns the
 * action). Positions the placement boundary captured and positions another EventTrail writer wrote a block row at while
 * the scope was open are skipped. A FakePlayer's work inside the scope is credited to the scope player, because the
 * scope is the proof (never inside a TICKET scope: there a FakePlayer, or any player object other than the one the
 * ticket was opened for, names no player for a break through the game's break call, a place the game announces as
 * that player's place event, or any other nested scope open it reaches; its other work, which reaches none of these,
 * stays the ticket's, see {@link #openTicket}); with no scope there is no row. A masked write at a position he
 * already touched never becomes his: his row is planned from the state his own writes left, or the position writes
 * no row and is counted (review-01 MAJOR-1).</p>
 *
 * <p>GF-SCOPE-TICKET (Owner Q522): a mod's own later-tick work may run inside a TICKET scope that it opens from the
 * player's own recorded place ({@link #openTicket}); that scope's rows are place and break rows only, and nothing
 * outside it is credited from the ticket. The adapter contract:
 * Direct, immediate completion only; never a machine's list, queue or timer.</p>
 *
 * <p>GF-SCOPE-PAYLOAD: the same scope also opens around the one server-thread task of a real player's server-bound
 * custom payload ({@link #payloadWork}), around a menu's {@code clickMenuButton} from his button click
 * ({@link #openMenuButton}), and around the player's item use tick and release ({@link #openUseTick},
 * {@link #openUseRelease}). Same observer, masks, row cap and rows; none of them is a use scope, and none stays open
 * past its one call: work it queues for later is outside every scope.</p>
 *
 * <p>GF-SCOPEACTOR: an adapter whose store method has no player asks {@link #useOnPlayerAt} which live player's own
 * use-on click is running at that block now (read only).</p>
 *
 * <p>EventTrail's own failures are caught as {@code HookGuard} does ({@link Throwable}), so the game's call and the
 * other writers' offers always run; every failure is counted and logged through its own rate gate.</p>
 */
public final class PlayerActionScopes {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate WARNINGS = new RateLimitedDiagnosticGate(60_000);
    /** Review-01 MINOR-2: failures have their own gate, so a warning never hides a failure. */
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);

    private static final ResourceLocation INFINITY_DRILL =
            ResourceLocation.fromNamespaceAndPath("industrialforegoing", "infinity_drill");
    /** Ordinary scope cap and the maximum number of rows in one Infinity Drill offer. */
    static final int MAX_ROWS = ActionRecordBatch.MAX_ROWS_PER_ACTION - 1;
    /** Bound on the stacks read from one block's storage at its first touch. */
    static final int MAX_HELD_STACKS = 256;
    static final String PROVIDER_ID = "eventtrail.scope";
    /** Graves design r6, 4.1: the scope detail of a sneak take's rows. */
    static final String SNEAK_DETAIL = "sneak retrieval";

    private static final ThreadLocal<Open> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<MekanismDestroy> MEKANISM_DESTROY = new ThreadLocal<>();
    /** The sender of the payload task running on this thread for whom no scope opened (a gadget in hand). */
    private static final ThreadLocal<ServerPlayer> UNSCOPED_SENDER = new ThreadLocal<>();
    /** Open scopes on every thread: the hot paths read this first and return at once when it is zero. */
    private static final AtomicInteger OPEN = new AtomicInteger();
    private static final AtomicLong NEXT_SESSION = new AtomicLong();

    private static final LongAdder RIGHT_CLICK_HARVESTS_REFUSED = new LongAdder();
    private static final LongAdder ROWS_OVER_CAP = new LongAdder();
    private static final LongAdder NOT_CHECKED = new LongAdder();
    private static final LongAdder LOCATION_WITHHELD = new LongAdder();
    private static final LongAdder TICKETS_REFUSED = new LongAdder();
    private static final LongAdder SEQUENCE_STARTS_REFUSED = new LongAdder();
    private static final LongAdder PAYLOAD_SENDERS_REFUSED = new LongAdder();

    private static final StackWalker WALKER = StackWalker.getInstance();

    static {
        // Graves design r6, 1.7 route B: step 0b's scope part answers from this class's open frame.
        GraveTakerEvidence.install(PlayerActionScopes::actingAt);
    }

    /** An open scope; closing it writes its rows once. Never throws. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final Scope NOOP = () -> { };

    /** An open scope's state (package-private for the GF-SCOPE-TICKET tests; nothing outside this class opens one). */
    static final class Open implements Scope {
        final PlayerActionScopeFrame frame;
        final ServerPlayer player;
        final UUID playerId;
        final String playerName;
        final String detail;
        final List<ItemStack> inventoryBefore;
        /** GF-SCOPE-TICKET: the ticket a TICKET scope was opened with (its identity and row limit); null otherwise. */
        final LaterTickPlacements.Stamp ticket;
        final Set<AuditLocation> blockRowsWritten = new HashSet<>();
        final Set<AuditLocation> withdrawalsWritten = new HashSet<>();
        /** GF-DIRECTSTORE: another writer offered a container, drop or pickup row while the scope was open. */
        boolean itemRows;
        /** GF-DIRECTSTORE: the direct-store watch of the clicked block entity, or null. */
        DirectStoreActions.Watch directStore;
        DirectStoreActions.Watch frameBreakStore;
        QuarkPacking quarkPacking;
        QuarkHarvestClick quarkHarvestClick;
        PlayerActionScopeFrame.Key quarkReset;
        InteractionHand useOnHand;
        /** The one gap for items that AE2 Wireless Terminals' Restock may have given in this click is counted. */
        boolean restockGap;
        UseOnContext quarkPlantingContext;
        QuarkSeedPouchPlantingActions quarkPlanting;
        long frameActionCommandCount;
        boolean frameActionInCommand;
        boolean frameDestroyPacket;
        boolean infinityDrillBreak;
        /** GF-VANILLA-ENTITY: the entity-store watch of the clicked entity, or null. */
        EntityStoreActions.Watch entityStore;
        /** The clicked Create Toolbox or Backtank as the item it becomes, or null. */
        CreateHandPickup handPickup;
        /** The clicked flower pot's watch, or null. */
        FlowerPotMoves.Watch flowerPot;
        /** The items that fell into the world while the scope was open, whoever let them fall. */
        final List<ItemEntity> fallen = new ArrayList<>();
        /** The commands entered before the click, and whether it began inside one. */
        long commandsBefore;
        boolean begunInCommand;
        /** GF-PICKUP-DIRECT: the click's kept takes, in order. */
        final List<PlayerActionScopePickups.Taken> taken = new ArrayList<>();
        /** GF-PICKUP-DIRECT: takes over the cap, counted and never credited. */
        int takenNotKept;
        /** The clicked feast's, pie's or cake's watch, or null. */
        BlockServings.Watch servings;
        /**
         * FC-1 (FU-220): the cart a pulled scope ({@link #openPulled}) was opened for, set once right after the open;
         * null for every other scope. A sow permit names it ({@link #pulledActor}).
         */
        Entity pulledVehicle;
        boolean closed;

        Open(PlayerActionScopeFrame frame, ServerPlayer player, String detail, List<ItemStack> inventoryBefore) {
            this.frame = frame;
            this.player = player;
            this.playerId = player.getUUID();
            this.playerName = player.getName().getString();
            this.detail = detail;
            this.inventoryBefore = inventoryBefore;
            this.ticket = null;
        }

        /** GF-SCOPE-TICKET: credits the ticket's own recorded identity and detail, with no inventory snapshot. */
        Open(PlayerActionScopeFrame frame, ServerPlayer player, LaterTickPlacements.Stamp ticket) {
            this.frame = frame;
            this.player = player;
            this.playerId = ticket.actor().playerId();
            this.playerName = ticket.actor().displayName();
            this.detail = ticket.actor().detail();
            this.inventoryBefore = null;
            this.ticket = ticket;
        }

        @Override
        public void close() {
            PlayerActionScopes.close(this);
        }
    }

    /**
     * Review-01 MINOR-8: another real player's action nested inside an open scope. It never joins: the outer frame
     * keeps no touch while it runs and counts its block changes; closing ends that once.
     */
    private static final class Foreign implements Scope {
        private final PlayerActionScopeFrame outer;
        /** GF-SCOPE-TICKET: this handle masks a mod's later-tick ticket work (counted apart), not a player's action. */
        private final boolean ticketWork;
        private boolean closed;

        Foreign(PlayerActionScopeFrame outer) {
            this(outer, false);
        }

        Foreign(PlayerActionScopeFrame outer, boolean ticketWork) {
            this.outer = outer;
            this.ticketWork = ticketWork;
            if (ticketWork) {
                outer.ticketWorkBegin();
            } else {
                outer.foreignBegin();
                Open open = active();
                if (open != null && open.frame == outer) {
                    // A nested action that closes again without writing a block leaves no other mark.
                    if (open.directStore != null) open.directStore.foreignSeen = true;
                    if (open.entityStore != null) open.entityStore.foreignSeen = true;
                }
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                if (ticketWork) {
                    outer.ticketWorkEnd();
                } else {
                    outer.foreignEnd();
                }
            } catch (Throwable failure) {
                report("foreign", failure);
            }
        }
    }

    /**
     * R2-3: a real player's destroyBlock joined to his open scope. While it runs, writes at its position are that
     * break's (a mod's single slab set inside the BreakEvent it cancels); closing ends that once.
     */
    private static final class Destroying implements Scope {
        private final PlayerActionScopeFrame outer;
        private final PlayerActionScopeFrame.Key key;
        private boolean closed;

        Destroying(PlayerActionScopeFrame outer, PlayerActionScopeFrame.Key key) {
            this.outer = outer;
            this.key = key;
            outer.destroyBegin(key);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                outer.destroyEnd(key);
            } catch (Throwable failure) {
                report("destroy", failure);
            }
        }
    }

    /** What a nested open does with the outer scope (review-01 MINOR-8). */
    enum Nesting {
        /**
         * The same player, or a FakePlayer inside a player's own action (the scope is the proof): the inner call joins
         * the outer scope.
         */
        JOIN,
        /**
         * Another real player, or a FakePlayer or any other player object than the ticket's own inside a ticket's
         * later work: never joins; refused and counted.
         */
        FOREIGN
    }

    /**
     * Whether a nested open of {@code inner} joins the scope of {@code outer} (both by UUID), whose frame is of kind
     * {@code outerKind}. A FakePlayer acting inside a TICKET scope is foreign and names no player: a machine's helper
     * is never the player's direct, immediate completion (FU-247; the design's one-line refusal for Kind.TICKET).
     */
    static Nesting nesting(PlayerActionScopeRules.Kind outerKind, UUID outer, UUID inner, boolean innerSynthetic) {
        if (innerSynthetic && outerKind == PlayerActionScopeRules.Kind.TICKET) return Nesting.FOREIGN;
        if (innerSynthetic || inner == null || inner.equals(outer)) return Nesting.JOIN;
        return Nesting.FOREIGN;
    }

    /**
     * FU-247 (own check MINOR-2): inside a TICKET scope, an actor that is not the very player object the ticket was
     * opened for (a ServerPlayer subclass that is no FakePlayer but carries his UUID, or no player at all) is treated
     * like a FakePlayer, so the nesting rule makes it foreign. The ticket's player object is the stamped one, checked
     * still online and still the listed player at the open, so his own object never differs inside one ticket; a
     * respawn inside the ticket's work (a new object) would be foreign too, the stricter side.
     */
    static boolean notTheTicketsPlayer(PlayerActionScopeRules.Kind outerKind, Object ticketPlayer, Object actor) {
        return outerKind == PlayerActionScopeRules.Kind.TICKET && actor != ticketPlayer;
    }

    /**
     * FU-247 (own check MINOR-1): whether a place event heard inside the open scope is owned at once (no row) because
     * it is a TICKET scope and the placing player is a FakePlayer or not the ticket's own player object: a machine's
     * place through the game's item use is never the stamped player's.
     */
    static boolean ticketOwnsPlace(PlayerActionScopeRules.Kind kind, Object ticketPlayer, Object placer,
                                   boolean placerSynthetic) {
        return kind == PlayerActionScopeRules.Kind.TICKET && (placerSynthetic || placer != ticketPlayer);
    }

    private PlayerActionScopes() {
    }

    /**
     * Registers the scope's four listeners. Place ownership and dropped produce skip cancelled events (a cancelled
     * place is undone; a cancelled join dropped nothing). Bone meal hears cancelled events too: a cancelled use may be
     * a mod's own growth, and after bone meal only the blocks that grow in his own USE_ON click are credited, with
     * place and swap rows only (G-BONEMEAL).
     */
    public static void register(IEventBus bus) {
        bus.addListener(EventPriority.LOWEST, false, BlockEvent.EntityPlaceEvent.class, PlayerActionScopes::onPlace);
        bus.addListener(EventPriority.LOWEST, false, EntityJoinLevelEvent.class, PlayerActionScopes::onEntityJoin);
        bus.addListener(EventPriority.LOWEST, false, EntityLeaveLevelEvent.class, PlayerActionScopes::onEntityLeave);
        bus.addListener(EventPriority.LOWEST, true, BonemealEvent.class, PlayerActionScopes::onBoneMeal);
        // D3: the sequence cleanup listeners (the same four events).
        SequenceTickets.register(bus);
        // GF-SCOPE-TICKET: the ticket cleanup listeners (chunk and level unload, logout, server stop).
        ScopeTickets.register(bus);
    }

    // ----- opening --------------------------------------------------------------------------------------------------

    public static Scope openUseOn(ServerPlayer player, ServerboundUseItemOnPacket packet) {
        try {
            BlockPos clicked = packet.getHitResult().getBlockPos();
            Scope scope = open(PlayerActionScopeRules.Kind.USE_ON, player, clicked, packet.getHand(), null);
            if (scope instanceof Open open) open.useOnHand = packet.getHand();
            watchDirectStore(scope, clicked, packet.getHand());
            watchHandPickup(scope, clicked, false);
            watchFlowerPot(scope, clicked, packet.getHand());
            watchServings(scope, clicked, packet.getHand());
            return scope;
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * The game mode begins a use on a block. A script can run another real player's inside an open scope, with no packet
     * of its own: it never joins, as in {@link #openDestroy}, nor does a FakePlayer's, or any player object's other than
     * the ticket's own, inside a ticket's later work. Any other use, an ordinary click above all, changes nothing.
     */
    public static Scope openInnerUse(ServerPlayer player) {
        try {
            if (OPEN.get() == 0 || player == null) return NOOP;
            Open outer = ACTIVE.get();
            if (outer == null || outer.closed || outer.player == player) return NOOP;
            return nesting(outer.frame.kind, outer.playerId, player.getUUID(),
                    NeoForgePlayerProvenance.isSynthetic(player)
                            || notTheTicketsPlayer(outer.frame.kind, outer.player, player)) == Nesting.FOREIGN
                    ? new Foreign(outer.frame) : NOOP;
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /** Brackets the original held stack's mutation, before Quark borrows the hand for its seed copy. */
    public static InteractionResult observeQuarkPlantingUse(UseOnContext context,
                                                            Supplier<InteractionResult> original) {
        Open open = active();
        if (open == null || open.frame.kind != PlayerActionScopeRules.Kind.USE_ON) return original.get();
        if (open.quarkPlantingContext != null) {
            UseOnContext outer = open.quarkPlantingContext;
            open.quarkPlantingContext = null;
            open.frame.suspend();
            try {
                return original.get();
            } finally {
                open.frame.resume();
                open.quarkPlantingContext = outer;
            }
        }
        ItemStack pouch = context.getItemInHand();
        if (open.quarkPlanting != null || open.useOnHand != context.getHand()
                || !open.frame.isClicked(new PlayerActionScopeFrame.Key(context.getLevel(), context.getClickedPos()))
                || !quarkPlantingActor(open, context) || open.player.getItemInHand(context.getHand()) != pouch) {
            return original.get();
        }
        var before = QuarkSeedPouchPlantingActions.Contents.read(pouch);
        if (before == null || before.count() == 0) return original.get();
        var planting = new QuarkSeedPouchPlantingActions(context.getLevel(), pouch, before,
                PlayerActionScopeFrame.MAX_TOUCHES);
        open.quarkPlanting = planting;
        open.quarkPlantingContext = context;
        boolean returned = false;
        try {
            InteractionResult result = original.get();
            returned = true;
            planting.finishUse(open.player.getItemInHand(context.getHand()),
                    QuarkSeedPouchPlantingActions.Contents.read(pouch));
            return result;
        } finally {
            open.quarkPlantingContext = null;
            if (!returned) planting.abortUse();
        }
    }

    public static void observeQuarkPlantingSeed(UseOnContext context, ItemStack representative) {
        Open open = active();
        if (open != null && open.quarkPlantingContext == context
                && QuarkSeedPouchPlantingActions.isSeed(representative)) open.quarkPlanting.seedRead(representative);
    }

    public static void observeQuarkPlantingChestDebit(UseOnContext context, int count) {
        Open open = active();
        if (open != null && open.quarkPlantingContext == context) open.quarkPlanting.chestDebit(count);
    }

    /** Only the real-player native call arrives here, with Quark's offset context and the borrowed seed hand. */
    public static InteractionResult observeQuarkPlantingAttempt(Item item, UseOnContext context,
                                                                Supplier<InteractionResult> original) {
        Open open = active();
        ItemStack seed = context.getItemInHand();
        if (open == null || open.quarkPlantingContext == null || !(item instanceof BlockItem blockItem)
                || context.getPlayer() != open.player || context.getLevel() != open.frame.clickedLevel
                || context.getHand() != open.useOnHand || open.player.getItemInHand(context.getHand()) != seed
                || !open.quarkPlanting.hasSeed()) return original.get();
        var planting = open.quarkPlanting;
        BlockPos target = new BlockPlaceContext(context).getClickedPos();
        var attempt = planting.beginAttempt(target,
                planting.usesSeed(seed) && quarkPlantingActor(open, context), CommandEntryCount.count());
        if (attempt == null) {
            open.frame.suspend();
            try {
                return original.get();
            } finally {
                open.frame.resume();
            }
        }
        InteractionResult result = null;
        try {
            result = original.get();
            return result;
        } finally {
            planting.endAttempt(attempt, result, open.player.getAbilities().instabuild,
                    quarkPlantingActor(open, context), CommandEntryCount.count());
        }
    }

    private static boolean quarkPlantingActor(Open open, UseOnContext context) {
        return context.getPlayer() == open.player && context.getLevel() == open.frame.clickedLevel
                && open.player.level() == context.getLevel() && !open.frame.foreign() && !open.frame.suspended()
                && !CommandPresence.inCommand() && !externallyMasked(context.getLevel());
    }

    private static void watchFlowerPot(Scope scope, BlockPos clicked, InteractionHand hand) {
        if (!(scope instanceof Open open)) return;
        try {
            open.flowerPot = FlowerPotMoves.begin(open.player, clicked, hand);
        } catch (Throwable failure) {
            report("flower pot", failure);
        }
    }

    private static void watchServings(Scope scope, BlockPos clicked, InteractionHand hand) {
        if (!(scope instanceof Open open)) return;
        try {
            open.servings = BlockServings.begin(open.player, clicked, hand);
        } catch (Throwable failure) {
            report("block servings", failure);
        }
    }

    @FunctionalInterface
    public interface BlockItemUse {
        ItemInteractionResult use(BlockState state, ItemStack stack, Level level, Player actor, InteractionHand hand,
                                  BlockHitResult hit);
    }

    /** Runs Create's admitted native click inside the owning packet's open direct-store watch. */
    public static ItemInteractionResult observeCreateUse(Player actor, Level level, BlockPos position,
            InteractionHand hand, ItemStack stack, Supplier<ItemInteractionResult> original) {
        DirectStoreActions.CreateUse use = null;
        try {
            Open open = createUseScope(actor, level, position, hand);
            if (open != null) use = DirectStoreActions.openCreateUse(open.directStore, hand, stack);
        } catch (Throwable failure) {
            report("Create hand use entry", failure);
        }
        if (use == null) return original.get();
        boolean success = false;
        try {
            ItemInteractionResult result = original.get();
            success = result != ItemInteractionResult.FAIL
                    && currentCreateUse(actor, level, position, hand) == use;
            return result;
        } finally {
            use.close(success);
        }
    }

    public static DirectStoreActions.CreateUse currentCreateUse(Player actor, Level level, BlockPos position,
            InteractionHand hand) {
        try {
            Open open = createUseScope(actor, level, position, hand);
            var use = open == null ? null : open.directStore.createUse;
            return use != null && use.available() ? use : null;
        } catch (Throwable failure) {
            report("Create hand receipt", failure);
            return null;
        }
    }

    private static Open createUseScope(Player actor, Level level, BlockPos position, InteractionHand hand) {
        Open open = active();
        if (open == null || open.directStore == null || open.directStore.createHand != hand
                || hand == null || open.player != actor) return null;
        // Keep an exact command-tainted receipt for the existing unattributable gap. It cannot publish a row.
        ServerPlayer admitted = useOnPlayerAt(open.frame, open.player, level, position,
                () -> ExplosionRemovalAudit.removingBlocksNow(level),
                () -> !open.player.isRemoved() && !open.player.hasDisconnected() && open.player.isAlive()
                        && open.player.level() == level
                        && CreativeStoreMoves.admitsMode(open.player.gameMode.getGameModeForPlayer())
                        && !NeoForgePlayerProvenance.isSynthetic(open.player));
        return admitted == actor ? open : null;
    }

    /** Observes the one native install invoked after BaseBlock accepts the held module for the clicked device. */
    public static boolean observeModuleInstall(Player actor, ItemStack stack, InteractionHand hand, BlockPos position,
            int first, int last, BooleanSupplier original) throws IllegalAccessException {
        Open open = active();
        DirectStoreActions.Watch watch = open == null ? null : open.directStore;
        if (watch == null || watch.moduleInstall == null || actor != watch.player || !watch.clicked.equals(position)) {
            return original.getAsBoolean();
        }
        ServerPlayer admitted = useOnPlayerAt(watch.level, position);
        if (admitted == null && McjtylibModuleInstallActions.commandActive()) {
            // Observe this transition only to report a gap for command custody in an otherwise matching click.
            admitted = useOnPlayerAt(open.frame, watch.player, watch.level, position,
                    () -> ExplosionRemovalAudit.removingBlocksNow(watch.level), () -> actor.level() == watch.level);
        }
        return actor == admitted ? watch.moduleInstall.observe(stack, hand, first, last, original)
                : original.getAsBoolean();
    }

    /** Wraps the sole native add call in either Mystical Agriculture pedestal's item use. */
    public static boolean observeMysticalPedestalEjection(Level level, Entity entity, BlockState state,
            BlockPos position, Player actor, InteractionHand hand, BooleanSupplier original) {
        Open open = active();
        DirectStoreActions.Watch watch = open == null ? null : open.directStore;
        DirectStoreActions.MysticalPedestalUse pedestal = watch == null ? null : watch.mysticalPedestal;
        boolean offered = false;
        if (pedestal != null) {
            try {
                pedestal.noteCommand();
                if (actor == watch.player && level == watch.level && hand == pedestal.hand
                        && actor == useOnPlayerAt(level, position)) {
                    offered = pedestal.offer(watch, entity, state);
                }
            } catch (Throwable failure) {
                report("pedestal ejection start", failure);
            }
        }
        boolean accepted = false;
        try {
            accepted = original.getAsBoolean();
            return accepted;
        } finally {
            if (offered) pedestal.endAdd(accepted);
        }
    }

    /** The game's call of BlockState.attack. */
    @FunctionalInterface
    public interface BlockAttack {
        void attack(BlockState state, Level level, BlockPos position, Player actor);
    }

    /** Notes that the clicked block's own attack begins, then makes the game's call: always, once, unchanged. */
    public static void observeBlockAttack(BlockState state, Level level, BlockPos position, Player actor,
            BlockAttack original) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) {
                DirectStoreActions.enterBlockAttack(open.directStore, level, position, actor);
            }
        } catch (Throwable failure) {
            report("block attack start", failure);
        }
        original.attack(state, level, position, actor);
    }

    /** The game's event for a click on a block ({@code useOn}: a right click) reaches its first listener; any may cancel it. */
    public static void blockClickPosted(Player actor, Level level, BlockPos position, boolean useOn, BooleanSupplier canceled) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) {
                DirectStoreActions.clickPosted(open.directStore, level, position, actor, useOn, canceled);
            }
        } catch (Throwable failure) {
            report("block click event", failure);
        }
    }

    /** The last listeners before the use of the item in the hand have run, and may have {@code canceled} it, or still may. */
    public static void itemUseListenersRan(Player actor, Level level, BlockPos position, BooleanSupplier canceled) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) {
                DirectStoreActions.itemUseListenersRan(open.directStore, level, position, actor, canceled);
            }
        } catch (Throwable failure) {
            report("item use listeners", failure);
        }
    }

    /** The last listeners before the clicked block's own use have run, and may have {@code canceled} it, or still may. */
    public static void blockUseListenersRan(Player actor, Level level, BlockPos position, BooleanSupplier canceled) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) {
                DirectStoreActions.blockUseListenersRan(open.directStore, level, position, actor, canceled);
            }
        } catch (Throwable failure) {
            report("block use listeners", failure);
        }
    }

    /**
     * A call that gives {@code player} an item begins: the game's Player.drop, whose item is not made yet (null), or
     * NeoForge's giveItemToPlayer as it adds {@code item}. Only a block click that is open on this thread keeps it.
     */
    public static void giveBegins(Player player, ItemEntity item) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) DirectStoreActions.giveBegins(open.directStore, player, item);
        } catch (Throwable failure) {
            report("give begins", failure);
        }
    }

    /** What that Player.drop lets fall, before it joins the level. */
    public static void giveFalls(Player player, ItemEntity item) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) DirectStoreActions.giveFalls(open.directStore, player, item);
        } catch (Throwable failure) {
            report("give falls", failure);
        }
    }

    /** That call is over, with a result or with a failure. */
    public static void giveEnds(Player player) {
        try {
            Open open = active();
            if (open != null && open.directStore != null) DirectStoreActions.giveEnds(open.directStore, player);
        } catch (Throwable failure) {
            report("give ends", failure);
        }
    }

    /** What a mod's own insert or extract at {@code drawer} moved, for the click that is open on this thread, if any. */
    public static void noteDrawerMove(Object drawer, TransactionDirection direction, ItemStack item, long count) {
        try {
            Open open = active();
            if (open != null) DirectStoreActions.noteDrawerMove(open.directStore, drawer, direction, item, count);
        } catch (Throwable failure) {
            report("drawer move", failure);
        }
    }

    /** Observes native custody around the server game mode's exact call in the packet's own use scope. */
    public static ItemInteractionResult observeRotorBlockUse(BlockState state, ItemStack stack, Level level,
            Player actor, InteractionHand hand, BlockHitResult hit, BlockItemUse original) {
        Open open = active();
        DirectStoreActions.Watch watch = open == null ? null : open.directStore;
        boolean entered = false;
        if (watch != null && watch.rotor != null) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && actor == watch.player && actor == useOnPlayerAt(level, hit.getBlockPos());
                entered = watch.rotor.enter(watch.player, state, stack, hand, admitted, watch.commandAtBegin);
            } catch (Throwable failure) {
                report("rotor use start", failure);
            }
        }
        DirectStoreActions.AltarUse altar = watch == null ? null : watch.altar;
        boolean altarEntered = false;
        if (altar != null) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && actor == watch.player && actor == useOnPlayerAt(level, hit.getBlockPos());
                altarEntered = altar.enter(watch, state, stack, hand, admitted);
            } catch (Throwable failure) {
                report("altar use start", failure);
            }
        }
        var pedestal = watch == null ? null : watch.mysticalPedestal;
        boolean pedestalEntered = false;
        if (pedestal != null) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && actor == watch.player && actor == useOnPlayerAt(level, hit.getBlockPos());
                pedestalEntered = pedestal.enter(watch, state, stack, hand, admitted);
            } catch (Throwable failure) {
                report("pedestal use start", failure);
            }
        }
        try {
            if (watch != null) DirectStoreActions.enterBlockUse(watch, level, hit.getBlockPos(), actor);
        } catch (Throwable failure) {
            report("block use start", failure);
        }
        try {
            if (open != null && open.flowerPot != null) open.flowerPot.enterUse(actor);
        } catch (Throwable failure) {
            report("flower pot use", failure);
        }
        ItemInteractionResult result;
        try {
            result = original.use(state, stack, level, actor, hand, hit);
        } finally {
            if (pedestalEntered) pedestal.endUse();
        }
        if (pedestalEntered) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && open == active() && actor == useOnPlayerAt(level, hit.getBlockPos());
                pedestal.complete(watch, result, admitted);
            } catch (Throwable failure) {
                report("pedestal use completion", failure);
            }
        }
        if (altarEntered) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && open == active() && actor == useOnPlayerAt(level, hit.getBlockPos());
                altar.complete(watch, result, admitted);
            } catch (Throwable failure) {
                report("altar use completion", failure);
            }
        }
        if (entered) {
            try {
                boolean admitted = !level.isClientSide() && !CommandPresence.inCommand()
                        && open == active() && actor == useOnPlayerAt(level, hit.getBlockPos());
                watch.rotor.complete(watch.player, result, admitted, watch.commandAtBegin);
            } catch (Throwable failure) {
                report("rotor use completion", failure);
            }
        }
        return result;
    }

    private static final class QuarkPacking {
        final ShulkerBoxBlockEntity operation;
        final Container source;
        final List<ItemStack> moved = new ArrayList<>();
        boolean invalid;
        boolean removed;
        QuarkPackingReceipt receipt;

        QuarkPacking(ShulkerBoxBlockEntity operation, Container source) {
            this.operation = operation;
            this.source = source;
        }
    }

    private static final String QUARK_HARVEST_MODULE =
            "org.violetmoon.quark.content.tweaks.module.SimpleHarvestModule";
    private static final String QUARK_HARVEST_MESSAGE = "org.violetmoon.quark.base.network.message.HarvestMessage";
    private static final String QUARK_PACKET_REGISTRY = "org.violetmoon.quark.catnip.net.base.CatnipPacketRegistry";
    private static final String QUARK_HARVEST_EVENT = "org.violetmoon.quark.api.event.SimpleHarvestEvent";

    private static final class QuarkHarvestClick {
        final InteractionHand hand;
        QuarkHarvestSite site;

        QuarkHarvestClick(InteractionHand hand) {
            this.hand = hand;
        }
    }

    private static final class QuarkHarvestSite {
        final PlayerActionScopeFrame.Key key;
        final AuditLocation nativeLocation;
        final List<TrailEntry> priorRows = new ArrayList<>();
        Optional<AuditLocation> priorLocation;
        PlayerActionScopeFrame.Touch committed;
        boolean writeSeen;

        QuarkHarvestSite(Level level, BlockPos position) {
            this.key = new PlayerActionScopeFrame.Key(level, position);
            this.nativeLocation = new AuditLocation(level.dimension().location(), key.position());
        }

        void note(Open open, TrailEntry record) {
            if ((record.kind() != ActionKind.BROKE && record.kind() != ActionKind.PLACED)
                    || !open.playerId.equals(record.who().indexedParty().playerId())
                    || priorRows.size() > MAX_ROWS) return;
            if (!nativeLocation.equals(record.where())) {
                if (priorLocation == null) {
                    priorLocation = AuditBlockLocations.capture((Level) key.level(), key.position())
                            .flatMap(AuditBlockLocations.Frame::currentLocation);
                }
                if (priorLocation.filter(record.where()::equals).isEmpty()) return;
            }
            priorRows.add(record);
        }

        void applyPriorRows() {
            if (committed == null) return;
            if (priorRows.size() > MAX_ROWS) {
                committed.quarkHarvestAfter = null;
                return;
            }
            Optional<AuditLocation> auditLocation = location(committed);
            String before = CanonicalBlockStateSnapshot.of(committed.before).storedText();
            String after = CanonicalBlockStateSnapshot.of(committed.quarkHarvestAfter).storedText();
            for (TrailEntry record : priorRows) {
                if (!nativeLocation.equals(record.where()) && auditLocation.filter(record.where()::equals).isEmpty()) {
                    continue;
                }
                String state = record.about().technicalIdentity();
                if (record.kind() == ActionKind.BROKE && before.equals(state)) {
                    committed.quarkBreakWritten = true;
                } else if (record.kind() == ActionKind.PLACED && after.equals(state)) {
                    committed.quarkPlaceWritten = true;
                }
            }
        }
    }

    /** Reuses the ordinary packet scope or the authenticated sender's native harvest payload scope. */
    public static boolean observeQuarkHarvestClick(Player actor, InteractionHand hand, BlockPos position,
            BlockHitResult hit, BooleanSupplier original) {
        Open outer = active();
        Scope local = NOOP;
        Open owner = outer;
        QuarkHarvestClick click = null;
        QuarkHarvestClick previous = outer == null ? null : outer.quarkHarvestClick;
        try {
            if (previous == null && actor instanceof ServerPlayer player && !player.isRemoved()
                    && !player.isSpectator() && hand != null && hit != null && hit.getType() == HitResult.Type.BLOCK
                    && hit.getBlockPos().equals(position) && !externallyMasked(player.level())
                    && (outer == null || quarkHarvestActor(outer, player.level(), player))) {
                boolean useOn = outer != null && outer.frame.kind == PlayerActionScopeRules.Kind.USE_ON
                        && outer.frame.isClicked(new PlayerActionScopeFrame.Key(player.level(), position));
                boolean payload = !useOn && (outer == null || outer.frame.kind == PlayerActionScopeRules.Kind.PAYLOAD)
                        && quarkHarvestPayloadCaller();
                if (outer == null && payload) {
                    local = open(PlayerActionScopeRules.Kind.PAYLOAD, player, position, hand, "quark simple harvest");
                    if (local instanceof Open opened) {
                        owner = opened;
                        owner.frame.quarkHarvestOnly = true;
                    }
                }
                if (owner != null && (useOn || payload)) click = new QuarkHarvestClick(hand);
            }
            if (owner != null) owner.quarkHarvestClick = click;
            return original.getAsBoolean();
        } finally {
            if (owner != null) owner.quarkHarvestClick = previous;
            try {
                if (click != null && click.site != null) click.site.applyPriorRows();
            } finally {
                local.close();
            }
        }
    }

    private static boolean quarkHarvestPayloadCaller() {
        return WALKER.walk(frames -> {
            var callers = frames.dropWhile(frame -> !QUARK_HARVEST_MODULE.equals(frame.getClassName())
                    || !"click".equals(frame.getMethodName())).skip(1).limit(2).toList();
            return callers.size() == 2
                    && QUARK_HARVEST_MESSAGE.equals(callers.get(0).getClassName())
                    && "handle".equals(callers.get(0).getMethodName())
                    && QUARK_PACKET_REGISTRY.equals(callers.get(1).getClassName())
                    && "lambda$registerAllPackets$2".equals(callers.get(1).getMethodName());
        });
    }

    /** Reads the effective target of the exact native event after its listeners returned. */
    public static Event observeQuarkHarvestTarget(Level level, BlockPos position, LivingEntity actor,
            InteractionHand hand, Event event, Supplier<Event> original) throws ReflectiveOperationException {
        Open open = active();
        QuarkHarvestClick click = open == null ? null : open.quarkHarvestClick;
        if (click == null || click.hand != hand || !quarkHarvestActor(open, level, actor)
                || !quarkTryInClick(false)) return original.get();

        QuarkHarvestSite previous = click.site;
        click.site = null;
        if (previous != null) previous.applyPriorRows();
        Event result = original.get();
        if (event instanceof ICancellableEvent cancellable && !cancellable.isCanceled()
                && QUARK_HARVEST_EVENT.equals(event.getClass().getName())
                && position.equals(event.getClass().getMethod("getTargetPos").invoke(event))) {
            click.site = new QuarkHarvestSite(level, position);
        }
        return result;
    }

    /**
     * Only the native try call made by this click can supply a site. At the write and at prior-writer offers,
     * require its direct harvest helper too, excluding a villager or a callback's separate operation.
     */
    private static boolean quarkTryInClick(boolean inHarvest) {
        String nativeMethod = inHarvest ? "harvestAndReplant" : "tryHarvestOrClickCrop";
        return WALKER.walk(frames -> {
            var chain = frames.dropWhile(frame -> !QUARK_HARVEST_MODULE.equals(frame.getClassName())
                    || !nativeMethod.equals(frame.getMethodName())).limit(inHarvest ? 3 : 2).toList();
            int last = inHarvest ? 2 : 1;
            return chain.size() == last + 1 && QUARK_HARVEST_MODULE.equals(chain.get(last).getClassName())
                    && (!inHarvest || (QUARK_HARVEST_MODULE.equals(chain.get(1).getClassName())
                            && "tryHarvestOrClickCrop".equals(chain.get(1).getMethodName())));
        });
    }

    /** Observes a single native write and returns exactly what that write returned. */
    public static boolean observeQuarkHarvestReset(Level level, BlockPos position, BlockState reset,
            BlockState ripe, LivingEntity actor, InteractionHand hand, BooleanSupplier original) {
        Open open = active();
        if (open == null || !(level instanceof ServerLevel)) return original.getAsBoolean();
        PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
        BlockState before = level.getBlockState(position);
        QuarkHarvestClick click = open.quarkHarvestClick;
        QuarkHarvestSite site = click == null ? null : click.site;
        PlayerActionScopeFrame.Touch touch = null;
        if (site != null && !site.writeSeen && site.key.equals(key) && click.hand == hand
                && quarkHarvestActor(open, level, actor) && before == ripe && before != reset
                && !reset.isAir() && before.getBlock() == reset.getBlock() && quarkTryInClick(true)) {
            site.writeSeen = true;
            if (open.frame.wantsTouch(key)) {
                touch = open.frame.touch(key, before);
                touch.quarkReset = true;
                captureTouch(open, level, position, touch);
            }
        }
        if (touch == null && before != reset) open.frame.rewrite(key, true, before);
        PlayerActionScopeFrame.Key previous = open.quarkReset;
        open.quarkReset = key;
        long commandCount = CommandEntryCount.count();
        try {
            boolean wrote = original.getAsBoolean();
            if (wrote && touch != null && !touch.tainted() && level.getBlockState(position) == reset
                    && quarkHarvestActor(open, level, actor) && commandCount == CommandEntryCount.count()) {
                touch.quarkHarvestAfter = reset;
                site.committed = touch;
            }
            return wrote;
        } finally {
            open.quarkReset = previous;
        }
    }

    private static boolean quarkHarvestActor(Open open, Level level, Entity actor) {
        return actor == open.player && !open.player.isRemoved() && open.player.level() == level && !level.isClientSide()
                && !open.frame.foreign() && !open.frame.suspended() && !open.frame.boneMealSeen()
                && !externallyMasked(level);
    }

    private record QuarkPackingReceipt(ItemStack received, ItemStack sample) {
    }

    /** Starts evidence at Quark's native lookup of the clicked chest, before it reads or clears the slots. */
    public static BlockEntity observeQuarkPackingSource(Level level, BlockPos position, Player actor,
            ShulkerBoxBlockEntity operation, Supplier<BlockEntity> lookup) {
        BlockEntity source = lookup.get();
        try {
            Open open = quarkPackingActor(level, position, actor);
            if (open != null && source instanceof Container container
                    && container.getContainerSize() == operation.getContainerSize()
                    && position.equals(source.getBlockPos())
                    && source.getBlockState() == level.getBlockState(position)
                    && actor.isShiftKeyDown() && actor.getMainHandItem().is(Items.SHULKER_SHELL)
                    && actor.getOffhandItem().is(Items.SHULKER_SHELL)) {
                if (open.quarkPacking == null) open.quarkPacking = new QuarkPacking(operation, container);
                else open.quarkPacking.invalid = true;
            }
        } catch (Throwable failure) {
            report("Quark packing source", failure);
        }
        return source;
    }

    /** The original clear follows Quark's successful admission and add of that same slot to its output list. */
    public static void observeQuarkPackingClear(Container source, int slot, ItemStack replacement,
            ShulkerBoxBlockEntity operation, List<ItemStack> gathered, Runnable clear) {
        QuarkPacking packing = quarkPacking(active(), operation);
        if (packing != null) {
            try {
                if (source == packing.source && replacement.isEmpty() && slot == packing.moved.size()
                        && slot < source.getContainerSize() && gathered.size() == slot + 1
                        && ItemStack.matches(source.getItem(slot), gathered.get(slot))
                        && operation.canPlaceItemThroughFace(slot, gathered.get(slot), null)) {
                    packing.moved.add(gathered.get(slot).copy());
                } else {
                    packing.invalid = true;
                }
            } catch (Throwable failure) {
                packing.invalid = true;
                report("Quark packing clear", failure);
            }
        }
        clear.run();
    }

    /** Bind the source evidence to the fresh scope touch made by the native, no-drops chest removal. */
    public static boolean observeQuarkPackingRemoval(Level level, BlockPos position, boolean drops, Entity actor,
            ShulkerBoxBlockEntity operation, List<ItemStack> gathered, BooleanSupplier destroy) {
        Open open = quarkPackingActor(level, position, actor);
        QuarkPacking packing = quarkPacking(open, operation);
        if (packing == null) return destroy.getAsBoolean();
        PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
        boolean observe = false;
        try {
            observe = !drops && !open.frame.touched(key) && level.getBlockEntity(position) == packing.source
                    && packing.moved.size() == gathered.size();
            for (int slot = 0; observe && slot < gathered.size(); slot++) {
                observe = packing.source.getItem(slot).isEmpty()
                        && ItemStack.matches(packing.moved.get(slot), gathered.get(slot));
            }
        } catch (Throwable failure) {
            report("Quark packing removal", failure);
            observe = false;
        }
        boolean removed = destroy.getAsBoolean();
        if (observe && removed && open.frame.touched(key)) packing.removed = true;
        return removed;
    }

    /** NeoForge inserts this whole stack by reference into its preferred free slot or the first free main slot. */
    public static void observeQuarkPackingOffer(Player actor, ItemStack offered, int preferredSlot,
            ShulkerBoxBlockEntity operation, Runnable give) {
        BlockPos position = operation.getBlockPos();
        Level level = actor.level();
        Open open = quarkPackingActor(level, position, actor);
        QuarkPacking packing = quarkPacking(open, operation);
        ItemStack expected = null;
        int slot = -1;
        if (packing != null && packing.removed && packing.receipt == null) {
            try {
                if (offered.is(Items.SHULKER_BOX) && offered.getCount() == 1 && offered.getMaxStackSize() == 1
                        && ItemContainerContents.fromItems(packing.moved).equals(offered.get(DataComponents.CONTAINER))
                        && !hasPackingStack(actor, offered)) {
                    var inventory = actor.getInventory();
                    slot = preferredSlot >= 0 && preferredSlot < inventory.items.size()
                            && inventory.getItem(preferredSlot).isEmpty() ? preferredSlot : inventory.getFreeSlot();
                    if (slot >= 0) expected = offered.copy();
                }
            } catch (Throwable failure) {
                report("Quark packing offer", failure);
            }
        }
        give.run();
        if (expected == null) return;
        try {
            if (!packing.invalid && open == quarkPackingActor(level, position, actor)
                    && ItemStack.matches(expected, offered) && actor.getInventory().getItem(slot) == offered) {
                packing.receipt = new QuarkPackingReceipt(offered, expected);
            }
        } catch (Throwable failure) {
            report("Quark packing receipt", failure);
        }
    }

    private static boolean hasPackingStack(Player player, ItemStack offered) {
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot) == offered) return true;
        }
        return false;
    }

    private static PlayerActionScopeGains.Grant quarkPackingGrant(Open open, PlayerActionScopeFrame.Touch touch) {
        QuarkPacking packing = open.quarkPacking;
        return packing != null && !packing.invalid && packing.receipt != null
                ? new PlayerActionScopeGains.Grant(touch, packing.receipt.sample(), 1) : null;
    }

    /**
     * The stacks Quark packed, one take per stack at the chest, in slot order. Quark's offer was already proven to hold
     * exactly these stacks as the received box's contents ({@link #observeQuarkPackingOffer}), so each is the player's
     * own take; the box row itself stays.
     */
    private static List<PlayerActionScopeGains.Grant> quarkPackingStackGrants(Open open, PlayerActionScopeFrame.Touch touch) {
        QuarkPacking packing = open.quarkPacking;
        if (packing == null || packing.invalid || packing.receipt == null) return List.of();
        List<PlayerActionScopeGains.Grant> grants = new ArrayList<>();
        for (ItemStack stack : packing.moved) {
            if (stack.isEmpty()) continue;
            grants.add(new PlayerActionScopeGains.Grant(touch, stack.copyWithCount(1), stack.getCount()));
        }
        return grants;
    }

    private static boolean quarkReceiptStillHeld(Open open) {
        QuarkPackingReceipt receipt = open.quarkPacking.receipt;
        return ItemStack.matches(receipt.sample(), receipt.received())
                && hasPackingStack(open.player, receipt.received());
    }

    private static Open quarkPackingActor(Level level, BlockPos position, Entity actor) {
        Open open = active();
        return open != null && actor == open.player && open.inventoryBefore != null
                && !open.frame.hadBreakSession() && quarkPackingWithoutCommand(open)
                && useOnPlayerAt(level, position) == actor ? open : null;
    }

    private static boolean quarkPackingWithoutCommand(Open open) {
        return !open.frameActionInCommand && !CommandPresence.inCommand()
                && open.frameActionCommandCount == CommandEntryCount.count();
    }

    private static QuarkPacking quarkPacking(Open open, ShulkerBoxBlockEntity operation) {
        if (open == null) return null;
        QuarkPacking packing = open.quarkPacking;
        return packing != null && packing.operation == operation && !packing.invalid ? packing : null;
    }

    public static Scope openUse(ServerPlayer player, ServerboundUseItemPacket packet) {
        try {
            return open(PlayerActionScopeRules.Kind.USE, player, null, packet.getHand(), null);
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /** Start, abort and stop destroy carry their block; release and the other actions have none. */
    public static Scope openPlayerAction(ServerPlayer player, ServerboundPlayerActionPacket packet) {
        try {
            ServerboundPlayerActionPacket.Action action = packet.getAction();
            boolean destroy = action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
                    || action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                    || action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK;
            Scope scope = open(PlayerActionScopeRules.Kind.PLAYER_ACTION, player, destroy ? packet.getPos() : null,
                    playerActionDetailHand(player, action), null);
            if (scope instanceof Open open) {
                open.frameDestroyPacket = destroy && action != ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK;
            }
            // GF-DIRECTSTORE: a left click's start only (abort and stop destroy never begin a direct store).
            if (action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
                watchDirectStore(scope, packet.getPos(), InteractionHand.MAIN_HAND);
                watchHandPickup(scope, packet.getPos(), true);
            }
            return scope;
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    private static void watchHandPickup(Scope scope, BlockPos clicked, boolean punch) {
        if (!(scope instanceof Open open)) return;
        try {
            open.handPickup = CreateHandPickup.begin(open.player, clicked, punch);
        } catch (Throwable failure) {
            report("hand pickup", failure);
        }
    }

    /** The clicked Toolbox or Backtank that this very click put into the player's inventory; never in a break. */
    private static PlayerActionScopeGains.Grant handPickupGrant(Open open, PlayerActionScopeFrame.Touch touch) {
        if (open.handPickup == null || open.frame.hadBreakSession() || !open.frame.isClicked(touch.key)) return null;
        try {
            ItemStack taken = open.handPickup.taken();
            if (taken != null && open.handPickup.fell(stillFallen(open))) {
                UniversalContainerTracker.reportUnattributableAction(null, "a Toolbox that fell, and one like it in the bag");
                return null;
            }
            return taken == null ? null : new PlayerActionScopeGains.Grant(touch, taken, 1);
        } catch (Throwable failure) {
            report("hand pickup end", failure);
            return null; // the break row stands
        }
    }

    /**
     * GF-DIRECTSTORE: a newly opened outermost scope watches the clicked block entity's own stores (a nested or
     * foreign scope, or no scope, watches nothing). {@code hand}: the scope's hand (FU-300: a creative deposit's held
     * stack is read from it only).
     */
    private static void watchDirectStore(Scope scope, BlockPos clicked, InteractionHand hand) {
        if (!(scope instanceof Open open) || open.closed || open.directStore != null || clicked == null) return;
        try {
            open.directStore = DirectStoreActions.begin(open.player, open.player.serverLevel(), clicked, hand,
                    open.frame.kind == PlayerActionScopeRules.Kind.USE_ON);
            stampFrameWatch(open, open.directStore);
        } catch (Throwable failure) {
            report("direct store", failure);
        }
    }

    private static void stampFrameWatch(Open open, DirectStoreActions.Watch watch) {
        if (watch != null && watch.frameStore != null) {
            watch.frameStore.actionEntryCount = open.frameActionCommandCount;
            watch.frameStore.commandAtEntry |= open.frameActionInCommand;
        }
        if (watch != null && watch.mysticalPedestal != null) {
            watch.mysticalPedestal.commandAtScopeEntry(open.frameActionInCommand,
                    open.frameActionCommandCount != watch.commandAtBegin);
        }
    }

    /** Bracket the native break callback before the existing committed-break decision sees its cancellation. */
    public static BlockEvent.BreakEvent observeFrameBreak(Level level, ServerPlayer player, BlockPos position,
                                                           Supplier<BlockEvent.BreakEvent> original) {
        DirectStoreActions.Watch watch = frameBreakWatch(level, player, position);
        if (watch == null) return original.get();
        var frame = watch.frameStore;
        if (frame.breakEventOpen || frame.breakCanceled) {
            frame.invalid = true;
            return original.get();
        }
        frame.breakEventOpen = true;
        try {
            var event = original.get();
            frame.breakCanceled = event.isCanceled();
            return event;
        } finally {
            frame.breakEventOpen = false;
        }
    }

    private static DirectStoreActions.Watch frameBreakWatch(Level level, ServerPlayer player, BlockPos position) {
        try {
            Open open = active();
            if (open == null || open.player != player || player.serverLevel() != level
                    || open.frame.foreign() || open.frame.suspended()) return null;
            var key = new PlayerActionScopeFrame.Key(level, position);
            if (!open.frame.isClicked(key)) return null;
            boolean delayed = open.frame.kind == PlayerActionScopeRules.Kind.DESTROY;
            if (!delayed && (!open.frameDestroyPacket || !open.frame.destroying(key))) return null;
            var watch = blockStoreWatch(open);
            if (watch == null && (!level.hasChunkAt(position)
                    || !DirectStoreSources.fastItemFramesHolder(level.getBlockState(position).getBlock(),
                            level.getBlockEntity(position)))) return null;
            if (delayed && (DirectStoreActions.frameCommandActive() || !delayedPlayerDestroy())) return null;
            // A stop packet or a later destroy tick may reach the final break callback without a start watch.
            if (watch == null) {
                watch = DirectStoreActions.begin(player, player.serverLevel(), position, InteractionHand.MAIN_HAND, false);
                if (watch == null || watch.frameStore == null) {
                    DirectStoreActions.finish(watch, null);
                    return null;
                }
                open.frameBreakStore = watch;
                stampFrameWatch(open, watch);
                // A late watch never heard the item joins earlier in this scope, so its spill proof must not clear
                // their drop veto.
                if (open.frame.anyDrop()) watch.frameStore.extraJoin = true;
            }
            return watch.frameStore != null && !watch.useOn && watch.level == level
                    && watch.position.equals(position) ? watch : null;
        } catch (Throwable failure) {
            report("frame break", failure);
            return null;
        }
    }

    /**
     * A bare destroy scope proves a frame gesture only for vanilla's continuation of a player's delayed break.
     * Other calls to destroyBlock can supply a player without a player packet or a vanilla destroy tick.
     */
    private static boolean delayedPlayerDestroy() {
        String mode = net.minecraft.server.level.ServerPlayerGameMode.class.getName();
        return FRAME_DESTROY_CALLER.walk(frames -> frames
                .dropWhile(frame -> !frame.getClassName().equals(mode) || !frame.getMethodName().equals("destroyBlock")
                        || !frame.getDescriptor().equals("(Lnet/minecraft/core/BlockPos;)Z"))
                .skip(1)
                .findFirst()
                .filter(frame -> frame.getClassName().equals(mode) && frame.getMethodName().equals("tick")
                        && frame.getDescriptor().equals("()V"))
                .isPresent());
    }

    private static final StackWalker FRAME_DESTROY_CALLER = StackWalker.getInstance();

    public static boolean watchingFastItemFrames() {
        return activeFrameWatch() != null;
    }

    private static DirectStoreActions.Watch activeFrameWatch() {
        try {
            Open open = active();
            if (open == null || open.frame.foreign() || open.frame.suspended() || open.frame.ticketWorkSeen()) {
                return null;
            }
            var watch = blockStoreWatch(open);
            return watch != null && watch.frameStore != null
                    && !ExplosionRemovalAudit.removingBlocksNow(watch.level) ? watch : null;
        } catch (Throwable failure) {
            // Runs inside every vanilla ItemFrame call on the required hooks: no watch, so the original runs unchanged.
            report("frame watch", failure);
            return null;
        }
    }

    /** The ItemFrame hooks' caller check failed inside a vanilla frame call: counted and logged, never thrown. */
    public static void frameCallerFailed(Throwable failure) {
        report("frame caller", failure);
    }

    private static DirectStoreActions.FrameStore startFrameNative(DirectStoreActions.Watch watch, ItemFrame receiver,
                                                                  Player player, InteractionHand hand) {
        if (watch == null) return null;
        try {
            return DirectStoreActions.beginFrameNative(watch, receiver, player, hand);
        } catch (Throwable failure) {
            watch.frameStore.invalid = true;
            report("frame receiver", failure);
            return null;
        }
    }

    /** The original actor and packet hand enter vanilla interaction on the exact frame held by the clicked block. */
    public static InteractionResult observeFrameUse(ItemFrame receiver, Player player, InteractionHand hand,
                                                     Supplier<InteractionResult> original) {
        var watch = activeFrameWatch();
        var frame = startFrameNative(watch, receiver, player, hand);
        if (frame == null) return original.get();
        boolean success = false;
        try {
            var result = original.get();
            success = result.consumesAction();
            return result;
        } finally {
            DirectStoreActions.endFrameNative(watch, frame, success);
        }
    }

    /** Only the pinned break callback dispatches to this observation, while its break event is still open. */
    public static boolean observeFrameHurt(ItemFrame receiver, DamageSource source, BooleanSupplier original) {
        var watch = activeFrameWatch();
        if (watch == null || !watch.frameStore.breakEventOpen || source.getEntity() != watch.player
                || source.getDirectEntity() != watch.player || !source.is(DamageTypes.PLAYER_ATTACK)) {
            return original.getAsBoolean();
        }
        var frame = startFrameNative(watch, receiver, watch.player, null);
        if (frame == null) return original.getAsBoolean();
        boolean success = false;
        try {
            success = original.getAsBoolean();
            return success;
        } finally {
            DirectStoreActions.endFrameNative(watch, frame, success);
        }
    }

    /** The displayed-item-only call made by vanilla hurt, with the same native receiver and player. */
    public static void observeFrameDrop(ItemFrame receiver, Entity actor, boolean dropFrame, Runnable original) {
        var watch = activeFrameWatch();
        var frame = watch == null ? null : watch.frameStore;
        if (frame == null || watch.useOn || !frame.nativeOpen || frame.receiver != receiver) {
            original.run();
            return;
        }
        if (frame.dropSeen || dropFrame || actor != watch.player) {
            frame.invalid = true;
            original.run();
            return;
        }
        frame.dropSeen = true;
        frame.dropOpen = true;
        try {
            original.run();
        } finally {
            frame.dropOpen = false;
        }
    }

    /** The invocation returning the item entity made from the display, before any later pickup. */
    public static ItemEntity observeFrameSpill(ItemFrame receiver, ItemStack stack, Supplier<ItemEntity> original) {
        var watch = activeFrameWatch();
        var frame = watch == null ? null : watch.frameStore;
        if (frame == null || !frame.dropOpen || frame.receiver != receiver) return original.get();
        try {
            if (frame.spawnStack != null) frame.invalid = true;
            frame.spawnStack = stack.copy();
        } catch (Throwable failure) {
            frame.invalid = true;
            report("frame spill", failure);
        }
        var spawned = original.get();
        frame.nativeSpill = spawned;
        return spawned;
    }

    /** GF-DIRECTSTORE, the lectern take: a newly opened outermost button scope watches the one lectern holding this screen's book. */
    private static void watchLecternTake(Scope scope, LecternMenu menu, int button) {
        if (!(scope instanceof Open open) || open.closed || open.directStore != null) return;
        try {
            if (LecternTakes.amendmentsMenu(menu) && button != LecternTakes.TAKE_BOOK_BUTTON) return;
            open.directStore = LecternTakes.begin(open.player, menu);
        } catch (Throwable failure) {
            report("lectern take", failure);
        }
    }

    /**
     * Graves design r6, 4.1 (Q185): a sneak take's scope at the grave, for {@link GraveSneakFrame} only (its one
     * caller), opened when the grave mod's take method is entered while the frame is armed. Its frame keeps a first
     * touch only at the grave's own position, it takes no inventory snapshot and is never a withdrawal candidate (the
     * grave adapter writes the withdrawals). Inside a command it opens nothing; otherwise it is {@link #open}'s, with
     * the same admission order and nesting.
     */
    static Scope openGraveSneak(ServerPlayer player, Level level, BlockPos grave) {
        try {
            if (CommandCreditGuard.active()) return NOOP;
            if (player == null || level == null || grave == null || level != player.serverLevel()) return NOOP;
            return open(PlayerActionScopeRules.Kind.GRAVE_SNEAK, player, grave, null, SNEAK_DETAIL);
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * The destroyBlock break session (also the delayed break of a later tick). Inside an open scope of the same
     * player (or for a FakePlayer) it only marks that a player break session ran (its gains are GF-DROPPICK's) and,
     * for a real player, that its position is a break target while it runs (R2-3); another real player's break
     * never joins (review-01 MINOR-8), nor does a FakePlayer's break, or any player object's other than the
     * ticket's own, inside a ticket's later work.
     */
    public static Scope openDestroy(ServerPlayer player, BlockPos position) {
        try {
            if (OPEN.get() > 0) {
                Open outer = ACTIVE.get();
                if (outer != null && !outer.closed) {
                    if (nesting(outer.frame.kind, outer.playerId, player == null ? null : player.getUUID(),
                            (player != null && NeoForgePlayerProvenance.isSynthetic(player))
                                    || notTheTicketsPlayer(outer.frame.kind, outer.player, player))
                            == Nesting.FOREIGN) {
                        return new Foreign(outer.frame);
                    }
                    outer.frame.breakSessionRan();
                    // R2-3: a real player's break of that position (not a FakePlayer's) marks it as the target.
                    if (player != null && position != null && !NeoForgePlayerProvenance.isSynthetic(player)) {
                        if (outer.frameDestroyPacket && !outer.infinityDrillBreak) {
                            outer.infinityDrillBreak = holdsInfinityDrill(player);
                        }
                        return new Destroying(outer.frame,
                                new PlayerActionScopeFrame.Key(player.serverLevel(), position));
                    }
                    return NOOP;
                }
            }
            return open(PlayerActionScopeRules.Kind.DESTROY, player, position, InteractionHand.MAIN_HAND, null);
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * Review-01 MAJOR-3: only the two interaction handlers open a scope. An attack ({@code onAttack}) opens none, so
     * a death's block effects in that call are never credited to the attacker (Owner, One Killer).
     */
    public static Scope openInteract(ServerPlayer player, ServerboundInteractPacket packet) {
        try {
            if (player == null || player.server == null || !player.server.isSameThread()) return NOOP;
            InteractionHand hand = interactionHand(packet);
            if (hand == null) return NOOP;
            String fallback = null;
            Entity target = packet.getTarget(player.serverLevel());
            if (target != null) fallback = "clicked " + BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
            Scope scope = open(PlayerActionScopeRules.Kind.INTERACT, player, null, hand, fallback);
            watchEntityStore(scope, target, hand);
            return scope;
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * GF-VANILLA-ENTITY: a newly opened outermost interact scope watches what the clicked entity holds (a nested or
     * foreign scope, or no scope, watches nothing). FU-338: {@code hand} is the clicking hand (a creative deposit's).
     */
    private static void watchEntityStore(Scope scope, Entity target, InteractionHand hand) {
        if (!(scope instanceof Open open) || open.closed || open.entityStore != null || target == null) return;
        try {
            open.entityStore = EntityStoreActions.begin(open.player, target, hand);
        } catch (Throwable failure) {
            report("entity store", failure);
        }
    }

    /** The hand of an interaction packet ({@code onInteraction} with or without a location); null for an attack. */
    static InteractionHand interactionHand(ServerboundInteractPacket packet) {
        if (packet == null) return null;
        InteractionHand[] hand = new InteractionHand[1];
        packet.dispatch(new ServerboundInteractPacket.Handler() {
            @Override
            public void onInteraction(InteractionHand used) {
                hand[0] = used;
            }

            @Override
            public void onInteraction(InteractionHand used, net.minecraft.world.phys.Vec3 location) {
                hand[0] = used;
            }

            @Override
            public void onAttack() {
                hand[0] = null;
            }
        });
        return hand[0];
    }

    /**
     * Q30: the tick of a non-living vehicle whose controlling passenger is a real player who moved it this tick.
     * A living vehicle (a mount, pet, summon or dragon) never opens a scope (P2-K2, P2-K4).
     */
    public static Scope openSteered(Entity vehicle) {
        try {
            if (vehicle == null || vehicle instanceof LivingEntity || !vehicle.isVehicle()) return NOOP;
            LivingEntity controller = vehicle.getControllingPassenger();
            if (!(controller instanceof ServerPlayer player)) return NOOP;
            if (player.zza == 0.0F && player.xxa == 0.0F) return NOOP;
            return open(PlayerActionScopeRules.Kind.STEERED, player, null, null,
                    "steered " + BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()));
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * Lead ruling 1: the one {@code Entity#move(MoverType, Vec3)} call of {@code handleMoveVehicle}, where a
     * client-steered vehicle (a boat) moves and {@code tryCheckInsideBlocks} runs (a boat breaks a lily pad there).
     * It opens a STEERED scope only for a player move of a non-living vehicle whose controlling passenger is this
     * player and which is his root vehicle, through the same guards as every scope (server thread, a nested scope
     * joins, never a FakePlayer, gadgets, admitted players).
     */
    public static Scope openSteeredMove(ServerPlayer player, Entity vehicle, MoverType type) {
        try {
            if (player == null || vehicle == null) return NOOP;
            if (!steersMove(type, vehicle.getClass(), vehicle, vehicle.getControllingPassenger(),
                    player.getRootVehicle(), player)) return NOOP;
            return open(PlayerActionScopeRules.Kind.STEERED, player, null, null,
                    "steered " + BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()));
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * Lead ruling 1's vehicle guards: a {@link MoverType#PLAYER} move of a vehicle that is not a {@link LivingEntity}
     * (a living mount never opens), controlled by this player, and his root vehicle.
     */
    static boolean steersMove(MoverType type, Class<?> vehicleClass, Object vehicle, Object controller,
                              Object rootVehicle, Object player) {
        return type == MoverType.PLAYER && vehicle != null && vehicleClass != null
                && !LivingEntity.class.isAssignableFrom(vehicleClass) && player != null && vehicle != player
                && controller == player && rootVehicle == vehicle;
    }

    // ----- GF-SCOPE-PAYLOAD -----------------------------------------------------------------------------------------

    /**
     * GF-SCOPE-PAYLOAD (1): the work NeoForge's server payload context hands to {@code enqueueWork} for a server-bound
     * custom payload (every main-thread handler through {@code MainThreadPayloadHandler}, and the main-thread work of a
     * network-thread handler). Handed over off the server thread (the queued case), the returned task opens a PAYLOAD
     * scope for the payload's sender when it runs on the server thread, runs {@code work} inside it and closes it when
     * {@code work} returns or throws; nothing the work queues further is inside it. Handed over on the server thread
     * (run inline) {@code work} is returned unchanged: inside a handler it joins the scope already open, and with no
     * scope open (a context kept and used on a later tick) it credits nothing (Owner Q522). With no play-phase sender
     * (the configuration phase) {@code work} is returned unchanged; a null task stays null. The sender is read from
     * the connection when the task runs.
     */
    public static Runnable payloadWork(Object listener, ResourceLocation payloadId, Runnable work) {
        if (work == null || !(listener instanceof ServerGamePacketListenerImpl connection)) return work;
        return payloadRun(onServerThread(connection), work, () -> openPayload(connection, payloadId));
    }

    /** GF-SCOPE-PAYLOAD (1): as {@link #payloadWork(Object, ResourceLocation, Runnable)}, for value-returning work. */
    public static <T> Supplier<T> payloadWork(Object listener, ResourceLocation payloadId, Supplier<T> work) {
        if (work == null || !(listener instanceof ServerGamePacketListenerImpl connection)) return work;
        return payloadGet(onServerThread(connection), work, () -> openPayload(connection, payloadId));
    }

    /**
     * Whether {@code enqueueWork} is called on the connection's server thread (where NeoForge runs the task inline),
     * read as NeoForge reads it. A failure to read counts and answers true, so the task is handed on unwrapped and
     * credits nothing new (fail closed).
     */
    private static boolean onServerThread(ServerGamePacketListenerImpl connection) {
        try {
            return connection.getMainThreadEventLoop().isSameThread();
        } catch (Throwable failure) {
            report("payload", failure);
            return true;
        }
    }

    /** The payload task: unchanged when handed over on the server thread (or null), else run inside {@code opener}. */
    static Runnable payloadRun(boolean onServerThread, Runnable work, Supplier<Scope> opener) {
        if (work == null || onServerThread) return work;
        return () -> {
            try (Scope scope = opener.get()) {
                work.run();
            }
        };
    }

    /** As {@link #payloadRun}, for value-returning work. */
    static <T> Supplier<T> payloadGet(boolean onServerThread, Supplier<T> work, Supplier<Scope> opener) {
        if (work == null || onServerThread) return work;
        return () -> {
            try (Scope scope = opener.get()) {
                return work.get();
            }
        };
    }

    /**
     * The PAYLOAD scope of one payload task: the connection's player now, while still in the world (not removed);
     * then {@link #open}'s guards (server thread, nesting, never a FakePlayer, no gadget in hand, the very object the
     * player list holds). A sender that is gone opens nothing (counted); with a scope open on this thread that work
     * gets a foreign handle, so it is never the open scope's.
     */
    static Scope openPayload(ServerGamePacketListenerImpl connection, ResourceLocation payloadId) {
        try {
            ServerPlayer player = connection == null ? null : connection.player;
            if (!senderPresent(player != null, () -> player.isRemoved())) {
                PAYLOAD_SENDERS_REFUSED.increment();
                return refusedWork(outerFrame());
            }
            return open(PlayerActionScopeRules.Kind.PAYLOAD, player, null, null, payloadDetail(payloadId));
        } catch (Throwable failure) {
            report("payload", failure);
            try {
                return refusedWork(outerFrame());
            } catch (Throwable ignored) {
                return NOOP;
            }
        }
    }

    /** Whether a payload's sender can be credited at all: there is one, and its player object is not removed. */
    static boolean senderPresent(boolean present, BooleanSupplier removed) {
        return present && !removed.getAsBoolean();
    }

    /** Refused work never joins a scope open on this thread ({@code outer}, or null): a foreign handle, else nothing. */
    static Scope refusedWork(PlayerActionScopeFrame outer) {
        return outer == null ? NOOP : new Foreign(outer);
    }

    /** The detail of a PAYLOAD scope's rows. */
    static String payloadDetail(ResourceLocation payloadId) {
        return payloadId == null ? "payload" : "payload " + payloadId;
    }

    /**
     * GF-SCOPE-PAYLOAD (2): a menu's {@code clickMenuButton} called from {@code handleContainerButtonClick} for the
     * clicking player (an enchanting, stonecutter or lectern button, a mod's screen button sent as a button click).
     */
    public static Scope openMenuButton(Player player, AbstractContainerMenu menu, int button) {
        try {
            if (!(player instanceof ServerPlayer serverPlayer)) return NOOP;
            var outer = activeAmendmentsTake();
            if (outer != null) outer.invalidate();
            if (menu != null && (menu.getClass() == LecternMenu.class || LecternTakes.namedModLecternScreen(menu))) {
                Scope scope = open(PlayerActionScopeRules.Kind.MENU_BUTTON, serverPlayer, null, null, menuButtonDetail(menu));
                watchLecternTake(scope, (LecternMenu) menu, button);
                return scope;
            }
            return open(PlayerActionScopeRules.Kind.MENU_BUTTON, serverPlayer, null, null, menuButtonDetail(menu));
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    public static Scope openMenuButton(Player player, AbstractContainerMenu menu) {
        return openMenuButton(player, menu, -1);
    }

    /** Only a normally returned call can finish the watch's own Take Book action. */
    public static void completeMenuButton(Scope scope, boolean succeeded) {
        if (scope instanceof Open open && active() == open && open.directStore != null
                && open.directStore.amendmentsTake != null) {
            open.directStore.amendmentsTake.complete(succeeded);
        }
    }

    /**
     * Borrow the live button's evidence for a synchronous toss; no drop operation is opened here. The only side
     * effect is that a live take whose frame is foreign or suspended is invalidated; when no take exists (no open
     * scope, no direct store, or no Amendments take) it returns null and changes nothing.
     */
    static LecternTakes.AmendmentsTake activeAmendmentsTake() {
        Open open = active();
        if (open == null || open.directStore == null) return null;
        var take = open.directStore.amendmentsTake;
        if (take != null && (open.frame.foreign() || open.frame.suspended())) take.invalidate();
        return take;
    }

    /** The detail of a MENU_BUTTON scope's rows: the menu type's id when it can be read. */
    static String menuButtonDetail(AbstractContainerMenu menu) {
        try {
            ResourceLocation type = menu == null ? null : BuiltInRegistries.MENU.getKey(menu.getType());
            if (type != null) return "menu button " + type;
        } catch (Throwable unreadable) {
            // The player's own inventory menu has no type: the plain detail.
        }
        return "menu button";
    }

    /**
     * GF-SCOPE-PAYLOAD (3): one use tick of a ServerPlayer's item in use ({@code LivingEntity#updatingUsingItem}:
     * {@code onUseTick}, and on the last tick {@code finishUsingItem}). Opens only while the player is using an item; the
     * detail is {@link #useTickDetail} of the used hand's item. Any other living entity opens nothing.
     */
    public static Scope openUseTick(LivingEntity entity) {
        try {
            if (!(entity instanceof ServerPlayer player) || !player.isUsingItem()) return NOOP;
            return open(PlayerActionScopeRules.Kind.USE_TICK, player, null, null,
                    useTickDetail(player.getItemInHand(player.getUsedItemHand())));
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * GF-SCOPE-PAYLOAD (3): a ServerPlayer's {@code LivingEntity#releaseUsingItem} ({@code releaseUsing}) with an item
     * in use. Inside handlePlayerAction's scope (RELEASE_USE_ITEM) it joins that scope; elsewhere it opens its own.
     */
    public static Scope openUseRelease(LivingEntity entity) {
        try {
            if (!(entity instanceof ServerPlayer player) || player.getUseItem().isEmpty()) return NOOP;
            return open(PlayerActionScopeRules.Kind.USE_TICK, player, null, null,
                    useTickDetail(player.getItemInHand(player.getUsedItemHand())));
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * The detail of a USE_TICK scope's rows: "using &lt;item id&gt;", so its rows group apart from a right-click's
     * "held &lt;item id&gt;" (the detail only keys burst grouping, LookupGrouper); "player action" with no item.
     */
    static String useTickDetail(ItemStack used) {
        if (used == null || used.isEmpty()) return "player action";
        return "using " + BuiltInRegistries.ITEM.getKey(used.getItem());
    }

    // ----- G-SCOPE-IMPACT: a proven player projectile's own block hit (openImpact) ----------------------------------

    /**
     * G-SCOPE-IMPACT: the one {@code onHit} call of {@code Projectile#hitTargetOrDeflectSelf}
     * (PlayerActionScopeImpactMixin). Opens an IMPACT scope for the projectile's launcher only when {@link #impact}
     * answers {@link Impact#OPENS}: a block hit, no command, a tick bracket open on this thread, a launch mark naming a
     * player inside its bound, depth 0, never at rest, that player online, real and listed, the projectile's owner that
     * very player or none, and the projectile in that player's level. The launch proof is read only
     * (NeoForgeLaunchEvidence is never changed); an entity hit or a miss opens nothing (kill credit stays as it is).
     * The scope's clicked block is the hit block, its detail {@link #impactDetail}; then {@link #open}'s own guards
     * decide (server thread, nesting, FakePlayer, gadget, admitted). Never throws.
     */
    public static Scope openImpact(Projectile projectile, HitResult result) {
        try {
            // Own check 1 NIT-3: an entity hit or a miss (every hit but a block's) leaves before any allocation;
            // guard a below then always passes here and stays for the rule function's own order.
            if (projectile == null || !(result instanceof BlockHitResult blockHit)
                    || blockHit.getType() != HitResult.Type.BLOCK) {
                return NOOP;
            }
            return openImpact(projectile, blockHit.getBlockPos(),
                    () -> result instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK,
                    NeoForgeLaunchEvidence::bracketOpen,
                    () -> ((LaunchEvidenceCarrier) projectile).eventtrail$launchRest() == null);
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    /**
     * supplementaries#12: work a projectile goes on doing at {@code position} after its block hit returned, in the same
     * tick or a later one (a rope arrow letting its rope down). The same guards as {@link #openImpact}, with one
     * difference: the projectile may lie still where it struck, but only its own tick proves it, and not once it has
     * been moved from there ({@link NeoForgeLaunchEvidence#inOwnProvenTick}). The caller knows the work belongs to the
     * shot; no other code may use this for a projectile at rest. Never throws.
     */
    public static Scope openAfterImpact(Projectile projectile, BlockPos position) {
        if (projectile == null || position == null) return NOOP;
        try {
            return openImpact(projectile, position, () -> true,
                    () -> NeoForgeLaunchEvidence.inOwnProvenTick(projectile), () -> true);
        } catch (Throwable failure) {
            report("open", failure);
            return NOOP;
        }
    }

    private static Scope openImpact(Projectile projectile, BlockPos position, BooleanSupplier blockHit,
                                    BooleanSupplier bracket, BooleanSupplier moving) {
        UUID[] launcher = new UUID[1];
        ServerPlayer[] player = new ServerPlayer[1];
        Impact impact = impact(blockHit, CommandCreditGuard::active, bracket,
                () -> (launcher[0] = NeoForgeLaunchEvidence.launcherOf(projectile)) != null,
                () -> projectile instanceof LaunchEvidenceCarrier carrier && carrier.eventtrail$launchDepth() == 0,
                moving,
                () -> (player[0] = impactPlayer(projectile.level(), launcher[0])) != null,
                () -> {
                    Entity owner = projectile.getOwner();
                    return owner == null || owner == player[0];
                },
                () -> projectile.level() == player[0].serverLevel());
        if (impact != Impact.OPENS) return NOOP;
        return openImpact(player[0], position, impactDetail(projectile.getType()));
    }

    /**
     * supplementaries#12: runs one call that works straight down from {@code top}. A rope can hang far below the block
     * that was hit, so while the call runs an open impact scope also keeps the changes on that line in its own level;
     * every other change keeps the ordinary reach. Outside an impact scope nothing is different.
     */
    public static boolean alongLineDown(BlockPos top, BooleanSupplier original) {
        Open open = active();
        if (open == null) return original.getAsBoolean();
        BlockPos previous = open.frame.lineDownFrom(top);
        try {
            return original.getAsBoolean();
        } finally {
            open.frame.lineDownFrom(previous);
        }
    }

    /**
     * G-SCOPE-IMPACT: the IMPACT scope of an already proven player at the hit block, through {@link #open}'s guards
     * (package-private: the row tests open it directly, since their harness has no tick bracket).
     */
    static Scope openImpact(ServerPlayer player, BlockPos hit, String detail) {
        if (player == null || hit == null) return NOOP;
        return open(PlayerActionScopeRules.Kind.IMPACT, player, hit, null, detail);
    }

    /** The detail of an IMPACT scope's rows: {@code "shot <entity type id>"}. */
    static String impactDetail(EntityType<?> type) {
        return "shot " + BuiltInRegistries.ENTITY_TYPE.getKey(type);
    }

    /**
     * The PlayerList's own player for {@code playerId}, not removed, not a FakePlayer and listed
     * (NeoForgeLaunchEvidence's onlinePlayer test, restated: that one is private there), or null.
     */
    private static ServerPlayer impactPlayer(Level level, UUID playerId) {
        if (!(level instanceof ServerLevel serverLevel) || playerId == null) return null;
        MinecraftServer server = serverLevel.getServer();
        if (server == null || server.getPlayerList() == null) return null;
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        return player != null && !player.isRemoved() && !NeoForgePlayerProvenance.isSynthetic(player)
                && NeoForgePlayerProvenance.isListedPlayer(player) ? player : null;
    }

    /** How {@link #impact} answers, in its guard order (the first guard that fails names the refusal). */
    enum Impact {
        OPENS,
        /** Guard a: an entity hit or a miss (the entity side is kill credit and stays as it is). */
        NOT_A_BLOCK_HIT,
        /** Guard b: a command is running. */
        COMMAND,
        /** Guard c: no tick bracket is open on this thread (a passenger, or a tick outside tickNonPassenger). */
        NO_BRACKET,
        /** Guard d: the projectile carries no mark, or its mark is past the bound. */
        UNMARKED,
        /** Guard e: a child (depth 1) of another proven projectile's tick. */
        CHILD,
        /** Guard f: the projectile came to rest. */
        AT_REST,
        /** Guard g: the launcher is offline, removed, a FakePlayer or not listed. */
        NOT_ONLINE,
        /** Guard h: the projectile's owner is someone else. */
        OTHER_OWNER,
        /** Guard i: the projectile is in another level than its launcher. */
        OTHER_LEVEL
    }

    /**
     * Guards a to i of an IMPACT scope, in order, each asked only when the ones before it passed: a block hit; no
     * command; a tick bracket open; a mark naming a player; depth 0; not at rest; that player online and real; the owner
     * that player or none; the same level.
     */
    static Impact impact(BooleanSupplier blockHit, BooleanSupplier command, BooleanSupplier bracket,
                         BooleanSupplier marked, BooleanSupplier depthZero, BooleanSupplier moving,
                         BooleanSupplier online, BooleanSupplier ownerOrNone, BooleanSupplier sameLevel) {
        if (!blockHit.getAsBoolean()) return Impact.NOT_A_BLOCK_HIT;
        if (command.getAsBoolean()) return Impact.COMMAND;
        if (!bracket.getAsBoolean()) return Impact.NO_BRACKET;
        if (!marked.getAsBoolean()) return Impact.UNMARKED;
        if (!depthZero.getAsBoolean()) return Impact.CHILD;
        if (!moving.getAsBoolean()) return Impact.AT_REST;
        if (!online.getAsBoolean()) return Impact.NOT_ONLINE;
        if (!ownerOrNone.getAsBoolean()) return Impact.OTHER_OWNER;
        if (!sameLevel.getAsBoolean()) return Impact.OTHER_LEVEL;
        return Impact.OPENS;
    }

    /** GF-SCOPE-PAYLOAD: payload tasks whose sender was gone when they ran (nothing opened), since this started. */
    public static long payloadSendersRefused() {
        return PAYLOAD_SENDERS_REFUSED.sum();
    }

    // ----- farmcharm-design-01: the pulled-cart scope (openPulled) -------------------------------------------------

    /**
     * farmcharm-design-01 (section 2, GF-SCOPE): the work of a non-living vehicle (a cart) that a real player pulls on
     * foot, run by the mod in a level-tick event outside the player's packets. It is a STEERED scope whose controller
     * the adapter names (the puller, not a passenger), with the detail {@code "pulled <entity type id>"}, and its frame
     * is a pulled frame (FC-2: only such a frame takes the pulled-cart harvest branch). Guards 1 to 6 are
     * {@link #pulls}; guard 7 is {@link #open}'s, unchanged (server thread, nesting, FakePlayer, gadget, admitted and
     * listed).
     *
     * <p>Guard 6 reads {@code x - xOld}: in 1.21.1 an accepted move packet ends in {@code absMoveTo}, which sets
     * {@code xo} to the new position, so {@code x - xo} is zero after every accepted move. {@code xOld} is set only by
     * {@code setOldPosAndRot}: the level's {@code tickNonPassenger}, {@code Entity#moveTo} and loading. So at the
     * level-tick PRE event it holds the player's position at the last level tick. The level's own tick of the player
     * sets it again, so at POST it equals the player's position unless something moved the player later in that same
     * level tick (another entity's push, a piston): a POST call normally refuses as STILL, and when it does open,
     * guards 6a and 6b apply to it as at PRE. A same-level teleport ({@code ServerGamePacketListenerImpl#teleport}, so
     * {@code /tp}) goes through {@code absMoveTo} and does NOT reset {@code xOld}; guard 6b refuses such a jump.</p>
     *
     * <p>Guard 6 measures movement, not input. Guard 6a refuses a player hurt in the last 10 ticks (knockback moves
     * the player) and guard 6b a move too large to be walking. Any other push of the player (water, a piston, a wind
     * charge with no damage) is not refused.</p>
     */
    public static Scope openPulled(Entity vehicle, Entity puller) {
        try {
            ServerPlayer player = puller instanceof ServerPlayer serverPlayer ? serverPlayer : null;
            boolean known = player != null && vehicle != null;
            Pull pull = pulls(vehicle == null ? null : vehicle.getClass(), puller == null ? null : puller.getClass(),
                    known && player.isPassenger(), known && player.isSpectator(),
                    known && player.level() == vehicle.level(), known && !player.isRemoved() && player.isAlive(),
                    known && player.hurtTime > 0,
                    known ? player.getX() - player.xOld : 0.0D, known ? player.getZ() - player.zOld : 0.0D);
            if (pull != Pull.PULLS) return NOOP;
            Scope scope = open(PlayerActionScopeRules.Kind.STEERED, player, null, null,
                    pulledDetail(vehicle.getType()), true);
            // FC-1: only the pulled scope's own new Open records its cart, once, for the very player the pull named (a
            // join or a foreign handle records nothing).
            if (scope instanceof Open opened && opened.frame.pulled && opened.player == player
                    && opened.pulledVehicle == null) opened.pulledVehicle = vehicle;
            return scope;
        } catch (Throwable failure) {
            try {
                report("open", failure);
            } catch (Throwable ignored) {
                // Even an Error in EventTrail's own report never reaches the mod's pull.
            }
            return NOOP;
        }
    }

    /** The detail of a pulled scope's rows: {@code "pulled <entity type id>"}. */
    static String pulledDetail(EntityType<?> type) {
        return "pulled " + BuiltInRegistries.ENTITY_TYPE.getKey(type);
    }

    /** How {@link #pulls} answers, in its guard order (the first guard that fails names the refusal). */
    enum Pull {
        PULLS,
        /** Guard 1: no vehicle. */
        NO_VEHICLE,
        /** Guard 1: a living vehicle (a mount, pet, summon or dragon) never opens a scope (P2-K2, P2-K4). */
        LIVING_VEHICLE,
        /** Guard 2: the puller is no ServerPlayer (a horse, a mob, another cart, or none). */
        NOT_A_PLAYER,
        /** Guard 3: the player rides something, so is not pulling on foot. */
        PASSENGER,
        /** Guard 4: a spectator. */
        SPECTATOR,
        /** Guard 5: the player is in another level than the vehicle. */
        OTHER_LEVEL,
        /** Guard 5: the player is removed or dead. */
        GONE,
        /** Guard 6a: the player was hurt in the last 10 ticks ({@code hurtTime > 0}): knockback moves the player. */
        HURT,
        /**
         * Guard 6b: a move of more than {@link #PULL_MOVED_MAX} on x or z since the last level tick is no walk (a
         * same-level teleport, which leaves {@code xOld}).
         */
        TOO_FAR,
        /**
         * Guard 6: the player did not move horizontally since the last level tick (cart drift or a push of the cart by
         * someone else). It measures the player's movement, not input: a push of the player itself is refused only as
         * far as guards 6a and 6b reach.
         */
        STILL
    }

    /** Guard 6's bound, in blocks, on either horizontal axis (the bound the cart mod uses for the cart's own move). */
    static final double PULL_MOVED = 1.0E-4;
    /**
     * Guard 6b's bound, in blocks, on either horizontal axis. On foot a player sprints about 0.28 blocks a tick
     * (movement speed 0.1, sprinting +30%) and a sprint jump with Speed II peaks near 0.6, so walking and sprinting
     * stay under it; several client ticks folded into one server tick on a lagging server may not.
     */
    static final double PULL_MOVED_MAX = 1.0D;

    /**
     * Guards 1 to 6 of a pulled scope on plain values, in order: a vehicle that is not a {@link LivingEntity}; a
     * {@link ServerPlayer} puller (a FakePlayer is one here and is refused by {@link #open}'s guards); not a
     * passenger; not a spectator; the vehicle's level; not removed and alive; not hurt in the last 10 ticks; moved no
     * more than {@link #PULL_MOVED_MAX} on x and z; moved more than {@link #PULL_MOVED} on x or z since the last level
     * tick (a NaN is no move).
     */
    static Pull pulls(Class<?> vehicleClass, Class<?> pullerClass, boolean passenger, boolean spectator,
                      boolean sameLevel, boolean present, boolean hurt, double movedX, double movedZ) {
        if (vehicleClass == null) return Pull.NO_VEHICLE;
        if (LivingEntity.class.isAssignableFrom(vehicleClass)) return Pull.LIVING_VEHICLE;
        if (pullerClass == null || !ServerPlayer.class.isAssignableFrom(pullerClass)) return Pull.NOT_A_PLAYER;
        if (passenger) return Pull.PASSENGER;
        if (spectator) return Pull.SPECTATOR;
        if (!sameLevel) return Pull.OTHER_LEVEL;
        if (!present) return Pull.GONE;
        if (hurt) return Pull.HURT;
        if (Math.abs(movedX) > PULL_MOVED_MAX || Math.abs(movedZ) > PULL_MOVED_MAX) return Pull.TOO_FAR;
        if (!(Math.abs(movedX) > PULL_MOVED || Math.abs(movedZ) > PULL_MOVED)) return Pull.STILL;
        return Pull.PULLS;
    }

    /** How {@link #open} answers, in its guard order. */
    enum Admission {
        OPEN,
        /** A scope is already open on this thread: the inner call joins it (or, for another player, is foreign). */
        NESTED,
        REFUSED
    }

    /**
     * The guards every scope passes, in order, each asked only when the ones before it passed (the admission check
     * counts its refusals, so it is asked last): the server thread, no open scope, not a FakePlayer, no gadget in
     * hand, an admitted player.
     */
    static Admission admission(BooleanSupplier sameThread, BooleanSupplier scopeOpen, BooleanSupplier synthetic,
                               BooleanSupplier gadget, BooleanSupplier admitted) {
        if (!sameThread.getAsBoolean()) return Admission.REFUSED;
        if (scopeOpen.getAsBoolean()) return Admission.NESTED;
        if (synthetic.getAsBoolean()) return Admission.REFUSED; // a FakePlayer scope never opens
        if (gadget.getAsBoolean()) return Admission.REFUSED; // the gadget bridge owns the action
        if (!admitted.getAsBoolean()) return Admission.REFUSED; // counted there
        return Admission.OPEN;
    }

    private static Scope open(PlayerActionScopeRules.Kind kind, ServerPlayer player, BlockPos clicked,
                              InteractionHand hand, String fallbackDetail) {
        return open(kind, player, clicked, hand, fallbackDetail, false);
    }

    /** {@code pulled}: {@link #openPulled}'s frame only (FC-2); every other opener goes through the form above. */
    private static Scope open(PlayerActionScopeRules.Kind kind, ServerPlayer player, BlockPos clicked,
                              InteractionHand hand, String fallbackDetail, boolean pulled) {
        if (player == null) return NOOP;
        boolean frameAction = clicked != null && (kind == PlayerActionScopeRules.Kind.USE_ON
                || kind == PlayerActionScopeRules.Kind.PLAYER_ACTION || kind == PlayerActionScopeRules.Kind.DESTROY);
        long frameCommandCount = frameAction ? CommandEntryCount.count() : 0;
        boolean frameInCommand = frameAction && DirectStoreActions.frameCommandActive();
        MinecraftServer server = player.server;
        if (server == null) return NOOP;
        if (UnprovenOwner.names(player)) return NOOP; // a shot of theirs that they did not fire is ticking
        Admission admission = admission(server::isSameThread, () -> OPEN.get() > 0 && ACTIVE.get() != null,
                () -> NeoForgePlayerProvenance.isSynthetic(player), () -> gadgetInHand(player),
                () -> NeoForgePlayerProvenance.isAdmittedPlayer(player));
        if (admission == Admission.NESTED) {
            Open outer = ACTIVE.get();
            if (outer == null || outer.closed) return NOOP;
            return nesting(outer.frame.kind, outer.playerId, player.getUUID(),
                    NeoForgePlayerProvenance.isSynthetic(player)
                            || notTheTicketsPlayer(outer.frame.kind, outer.player, player)) == Nesting.FOREIGN
                    ? new Foreign(outer.frame) : NOOP; // the same player joins the outermost
        }
        if (admission != Admission.OPEN) {
            return kind == PlayerActionScopeRules.Kind.PAYLOAD ? unscoped(player) : NOOP;
        }
        ServerLevel level = player.serverLevel();
        String detail = detail(player, level, clicked, hand, fallbackDetail);
        List<ItemStack> inventoryBefore = kind.isUse() ? inventory(player) : null;
        Open open = new Open(new PlayerActionScopeFrame(kind, level, clicked, Thread.currentThread(), pulled), player,
                detail, inventoryBefore);
        open.frameActionCommandCount = frameCommandCount;
        open.frame.emptyHand = hand != null && player.getItemInHand(hand).isEmpty();
        open.frameActionInCommand = frameInCommand;
        open.commandsBefore = commandsEntered();
        open.begunInCommand = CommandPresence.inCommand();
        open.infinityDrillBreak = kind == PlayerActionScopeRules.Kind.DESTROY && clicked != null
                && holdsInfinityDrill(player);
        ACTIVE.set(open);
        OPEN.incrementAndGet();
        return open;
    }

    private static boolean holdsInfinityDrill(ServerPlayer player) {
        return INFINITY_DRILL.equals(BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()));
    }

    private static String detail(ServerPlayer player, Level level, BlockPos clicked, InteractionHand hand,
                                 String fallback) {
        if (hand != null) {
            ItemStack held = player.getItemInHand(hand);
            if (!held.isEmpty()) return "held " + BuiltInRegistries.ITEM.getKey(held.getItem());
        }
        if (fallback != null) return fallback;
        if (clicked != null) return "clicked " + BuiltInRegistries.BLOCK.getKey(level.getBlockState(clicked).getBlock());
        return "player action";
    }

    /**
     * The hand whose item names a player action scope's rows ("held &lt;item id&gt;"). A release of an item in use
     * (RELEASE_USE_ITEM) names the hand in use, so letting go of an off-hand item names that item, not the main hand's.
     * Every other action, a release with nothing in use, or a hand that cannot be read: the main hand, as before.
     */
    static InteractionHand playerActionDetailHand(ServerPlayer player,
                                                  ServerboundPlayerActionPacket.Action action) {
        if (action != ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM) return InteractionHand.MAIN_HAND;
        try {
            InteractionHand used = player.isUsingItem() ? player.getUsedItemHand() : null;
            if (used != null) return used;
        } catch (Throwable unreadable) {
            // Cannot tell which hand is in use: the main hand, as before.
        }
        return InteractionHand.MAIN_HAND;
    }

    private static boolean gadgetInHand(ServerPlayer player) {
        try {
            for (InteractionHand hand : InteractionHand.values()) {
                String namespace = BuiltInRegistries.ITEM.getKey(player.getItemInHand(hand).getItem()).getNamespace();
                if (AdapterKey.BUILDING_GADGETS.modId().equals(namespace)
                        || AdapterKey.MINING_GADGETS.modId().equals(namespace)) return true;
            }
            return false;
        } catch (Throwable unreadable) {
            return true; // cannot tell: the scope stays shut (the side that never credits)
        }
    }

    private static List<ItemStack> inventory(ServerPlayer player) {
        var inventory = player.getInventory();
        List<ItemStack> stacks = new ArrayList<>(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) stacks.add(inventory.getItem(slot).copy());
        return stacks;
    }

    // ----- GF-SCOPE-TICKET ------------------------------------------------------------------------------------------

    /** Why {@link #openTicket} opened no scope, in guard order. */
    enum TicketRefusal {
        NONE, NOT_CONFIRMED, NOT_SERVER_THREAD, OTHER_RECORDING, OTHER_DIMENSION, NOT_ORIGIN, NOT_CURRENT, EXPIRED,
        OFFLINE, ORIGIN_CHANGED, SCOPE_OPEN, OWNED_BY_CALL, COMMAND, NOT_ADMITTED
    }

    /**
     * GF-SCOPE-TICKET (Owner Q522: "A break done on a later tick is credited to a player only inside the ticket scope
     * that the mod's own later-tick work opens from that player's own recorded action; nothing outside that scope is
     * credited."; Owner Q535 (6:15 PM 11-28): "This limits a mod's own later-tick work; a player's own break that
     * completes on a later tick through the player's own action is credited to that player as before."). A mod's
     * adapter calls this around its own later-tick work at {@code origin} (try-with-resources),
     * with the stamp it took at the player's own place there ({@link LaterTickPlacements#stamp}). Adapter contract:
     * Direct, immediate completion only; never a machine's list, queue or timer. The ticket lives
     * {@link ScopeTickets#MAX_TICKET_TICKS} game ticks, and a FakePlayer, or any player object other than the one
     * stamped, acting inside it names no player for a break through the game's break call or another nested scope
     * open ({@link #nesting}, {@link #notTheTicketsPlayer}) or a place it announces ({@link #ticketOwnsPlace}).
     * The scope is a TICKET scope: the masks of a USE_ON scope whose clicked block is the origin, first touches only
     * in the origin's level near the origin, and place and break rows only (no inventory snapshot, no withdrawal, no
     * right-click harvest), each credited to the stamped player as an immediate-secondary actor with the stamp's
     * detail.
     *
     * <p>It opens only for the current ticket of the stamp's dimension and origin (see {@link ScopeTickets} for every
     * cleanup rule), for the very player object stamped, still online, before the ticket expires, while the origin
     * still holds the stamped block and the very block entity object stamped (Advisor M2), with no other scope or placement boundary open on this thread and no command
     * running. A ticket never shares a scope (own check 1 MAJOR-2, MINOR-1): whenever a scope is open on this thread
     * (any player's, the stamped player's own included, another ticket's included), whatever the guards said, that
     * scope gets a counted foreign handle and keeps no touch while the work runs. With no scope open, any refusal
     * opens nothing and is counted, so the work writes no row. Never throws.</p>
     *
     * <p>Adapter contract for an origin block with no block entity (Advisor re-check C1; the same as the
     * {@link LaterTickPlacements} class javadoc): identity cannot be checked, so the adapter keys the stamp to the
     * object that queued the work (its queue entry or the mod's own task object), never to the position, and calls
     * {@link #endTicket} when that object is removed or replaced. The adapter also calls {@link #endTicket} when the
     * origin block itself is removed by any route, from the block's own removal hook. It never carries a stamp into
     * work whose queue can outlive the block, such as vanilla scheduled block ticks (kept per position and block type,
     * a pending one runs on whatever block of that type is there when it fires). The replacement is unseen through any
     * place the placement boundary did not publish: unrecorded, or recorded by a player action, a ticket scope or
     * {@link LaterTickPlacements#place}.</p>
     */
    public static Scope openTicket(LaterTickPlacements.Stamp stamp, Level level, BlockPos origin) {
        try {
            ServerLevel serverLevel = level instanceof ServerLevel given ? given : null;
            MinecraftServer server = serverLevel == null ? null : serverLevel.getServer();
            if (stamp == null || serverLevel == null || origin == null || server == null) {
                // Nothing here can prove a ticket (counted as unconfirmed, so never OPEN); an open scope still keeps
                // no touch.
                return ticketScope(TicketRefusal.NOT_CONFIRMED, stamp, outerFrame(), () -> NOOP);
            }
            ServerPlayer player = stamp.player().get();
            TicketRefusal refusal = ticketDecision(
                    stamp::confirmed,
                    server::isSameThread,
                    () -> {
                        var recording = RecordingGate.get().recordingSnapshot();
                        return stamp.sameRecording(recording.serverRunId(), recording.generation());
                    },
                    () -> stamp.sameDimension(serverLevel.dimension().location()),
                    () -> stamp.origin().equals(origin),
                    () -> ScopeTickets.current(stamp),
                    () -> ScopeTickets.unexpired(stamp.gameTime(), serverLevel.getGameTime()),
                    () -> player != null && player.getUUID().equals(stamp.playerId()) && server.getPlayerList() != null
                            && LaterTickPlacements.stillOnline(stamp.player(), ServerPlayer::isRemoved,
                                    () -> server.getPlayerList().getPlayer(stamp.playerId())),
                    () -> originUnchanged(() -> serverLevel.isLoaded(origin), () -> serverLevel.getBlockState(origin),
                            stamp.originBlock(), () -> sameOriginEntity(stamp.originEntity(),
                                    serverLevel.getBlockEntity(origin), BlockEntity::isRemoved)),
                    () -> !(OPEN.get() > 0 && ACTIVE.get() != null),
                    () -> !NeoForgePlacementAuditBridge.capturing(),
                    () -> !CommandCreditGuard.active(),
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player));
            return ticketScope(refusal, stamp, outerFrame(), () -> {
                Open open = new Open(new PlayerActionScopeFrame(PlayerActionScopeRules.Kind.TICKET, serverLevel, origin,
                        Thread.currentThread()), player, stamp);
                ACTIVE.set(open);
                OPEN.incrementAndGet();
                return open;
            });
        } catch (Throwable failure) {
            report("ticket", failure);
            try {
                // Fail closed (own re-check 2 MINOR-A): through the one tested outcome rule, so an open scope gets a
                // counted foreign handle and never takes this work; with none open, nothing opens (counted).
                return ticketScope(TicketRefusal.NOT_CONFIRMED, null, outerFrame(), () -> NOOP);
            } catch (Throwable ignored) {
                // Nothing open to mask.
            }
            return refuseTicket();
        }
    }

    /** What {@link #openTicket} hands back after its guards (own check 1 MINOR-5: pure, tested on every refusal). */
    enum TicketOutcome {
        /** Every guard passed and no scope is open: the TICKET scope opens. */
        OPEN,
        /** A scope is open on this thread: it gets a counted foreign handle (a ticket never shares a scope). */
        FOREIGN,
        /** A guard refused and no scope is open: nothing opens (counted). */
        REFUSED
    }

    /**
     * The one nesting rule of a ticket: an open scope on this thread (whoever's it is) always gets a foreign handle,
     * whatever the guards said; otherwise the ticket opens only when every guard passed.
     */
    static TicketOutcome ticketOutcome(TicketRefusal refusal, boolean scopeOpen) {
        if (scopeOpen) return TicketOutcome.FOREIGN;
        return refusal == TicketRefusal.NONE ? TicketOutcome.OPEN : TicketOutcome.REFUSED;
    }

    /**
     * After the guards: a ticket that can never open again ends first (whatever else happens); then the outcome. The
     * scope {@code opener} makes is asked only for {@link TicketOutcome#OPEN}; {@code outer} is the frame of the scope
     * open on this thread, or null.
     */
    static Scope ticketScope(TicketRefusal refusal, LaterTickPlacements.Stamp stamp, PlayerActionScopeFrame outer,
                             Supplier<Scope> opener) {
        if (stamp != null && endsTicket(refusal)) ScopeTickets.end(stamp);
        return switch (ticketOutcome(refusal, outer != null)) {
            case OPEN -> opener.get();
            case FOREIGN -> {
                TICKETS_REFUSED.increment();
                yield new Foreign(outer, true); // a ticket never shares a scope
            }
            case REFUSED -> refuseTicket();
        };
    }

    /** The frame of the scope open on this thread, or null. */
    private static PlayerActionScopeFrame outerFrame() {
        Open outer = active();
        return outer == null ? null : outer.frame;
    }

    /**
     * The ORIGIN_CHANGED guard (own check 1 MINOR-4): the origin's chunk is loaded (asked first, so the check never
     * loads a chunk), and its block, read once, is the stamped block and not air; then (Advisor M2, asked last) the
     * origin's block entity is the one stamped ({@link #sameOriginEntity}), so a replacement of the origin by the
     * same block ends the ticket by whatever route it came. Shared by the ticket open and the later place.
     */
    static boolean originUnchanged(BooleanSupplier loaded, Supplier<BlockState> state, ResourceLocation stamped,
                                   BooleanSupplier sameEntity) {
        if (stamped == null || !loaded.getAsBoolean()) return false;
        BlockState current = state.get();
        if (current == null || current.isAir() || !stamped.equals(BuiltInRegistries.BLOCK.getKey(current.getBlock()))) {
            return false;
        }
        return sameEntity.getAsBoolean();
    }

    /**
     * Advisor M2: the origin's block entity now is the very object stamped (held weakly), still referenced and not
     * removed; when none was stamped ({@code stamped} null), there must still be none. Anything else (a new object
     * after a break and a place, a cleared reference) is a changed origin.
     */
    static <E> boolean sameOriginEntity(Reference<E> stamped, E current, Predicate<E> removed) {
        if (stamped == null) return current == null;
        E was = stamped.get();
        return was != null && was == current && !removed.test(was);
    }

    /**
     * The ticket guards, in order, each asked only when the ones before it passed (the admission check counts its
     * refusals, so it is asked last): a confirmed stamp, the server thread, the stamp's own server run and recording
     * generation, its dimension, its own origin, the current ticket of that key, not expired, the stamped player
     * object still online, the origin still holding the stamped block, no scope open on this thread (a ticket never
     * nests), no placement boundary owning the call, no command, an admitted player.
     */
    static TicketRefusal ticketDecision(BooleanSupplier confirmed, BooleanSupplier sameThread,
                                        BooleanSupplier sameRecording, BooleanSupplier sameDimension,
                                        BooleanSupplier atOrigin, BooleanSupplier current, BooleanSupplier unexpired,
                                        BooleanSupplier online, BooleanSupplier originUnchanged,
                                        BooleanSupplier noScopeOpen, BooleanSupplier notOwned,
                                        BooleanSupplier noCommand, BooleanSupplier admitted) {
        if (!confirmed.getAsBoolean()) return TicketRefusal.NOT_CONFIRMED;
        if (!sameThread.getAsBoolean()) return TicketRefusal.NOT_SERVER_THREAD;
        if (!sameRecording.getAsBoolean()) return TicketRefusal.OTHER_RECORDING;
        if (!sameDimension.getAsBoolean()) return TicketRefusal.OTHER_DIMENSION;
        if (!atOrigin.getAsBoolean()) return TicketRefusal.NOT_ORIGIN;
        if (!current.getAsBoolean()) return TicketRefusal.NOT_CURRENT;
        if (!unexpired.getAsBoolean()) return TicketRefusal.EXPIRED;
        if (!online.getAsBoolean()) return TicketRefusal.OFFLINE;
        if (!originUnchanged.getAsBoolean()) return TicketRefusal.ORIGIN_CHANGED;
        if (!noScopeOpen.getAsBoolean()) return TicketRefusal.SCOPE_OPEN;
        if (!notOwned.getAsBoolean()) return TicketRefusal.OWNED_BY_CALL;
        if (!noCommand.getAsBoolean()) return TicketRefusal.COMMAND;
        if (!admitted.getAsBoolean()) return TicketRefusal.NOT_ADMITTED;
        return TicketRefusal.NONE;
    }

    /** Refusals after which the ticket can never open again, so it is ended at once (Session A's cleanup). */
    static boolean endsTicket(TicketRefusal refusal) {
        return refusal == TicketRefusal.OTHER_RECORDING || refusal == TicketRefusal.EXPIRED
                || refusal == TicketRefusal.OFFLINE || refusal == TicketRefusal.ORIGIN_CHANGED;
    }

    /** GF-SCOPE-TICKET: the adapter's work for this ticket is finished (or its queue entry replaced): it ends now. */
    public static void endTicket(LaterTickPlacements.Stamp stamp) {
        try {
            ScopeTickets.end(stamp);
        } catch (Throwable failure) {
            report("ticket end", failure);
        }
    }

    /** Ticket scopes refused (no scope, or a foreign handle), since this process started. */
    public static long ticketsRefused() {
        return TICKETS_REFUSED.sum();
    }

    private static Scope refuseTicket() {
        TICKETS_REFUSED.increment();
        return NOOP;
    }

    // ----- D3: a fixed sequence a player sets off -------------------------------------------------------------------

    /** D5 (Owner): a creative player starts a sequence as a survival player does; adventure and spectator do not. */
    static boolean startsSequences(GameType mode) {
        return mode == GameType.SURVIVAL || mode == GameType.CREATIVE;
    }

    /**
     * D3: the live player whose own action at {@code position} of {@code level} is running on this thread now (his
     * use-on click of that block, or his break of it), or null. Read only, like {@link #useOnPlayerAt}; survival or
     * creative ({@link #startsSequences}), never a FakePlayer. Never throws.
     */
    static ServerPlayer sequenceStarterAt(Level level, BlockPos position) {
        try {
            Open open = active();
            if (open == null) return null;
            ServerPlayer player = open.player;
            return sequenceStarterAt(open.frame, player, level, position, () -> externallyMasked(level),
                    () -> !player.isRemoved() && !player.hasDisconnected() && player.isAlive()
                            && player.level() == level
                            && startsSequences(player.gameMode.getGameModeForPlayer())
                            && !NeoForgePlayerProvenance.isSynthetic(player));
        } catch (Throwable failure) {
            report("sequence starter", failure);
            return null;
        }
    }

    /**
     * The starter rule on the frame alone: {@code scopePlayer} only when the frame is a player's own (never a
     * TICKET frame: a mod's later work starts nothing) and either a USE_ON frame clicked at {@code level} (identity)
     * and {@code position} or breaking that position now; with no foreign handle and no suspension open on it now, not
     * {@code masked}, and then {@code live} (asked last, only when all else passed).
     */
    static <P> P sequenceStarterAt(PlayerActionScopeFrame frame, P scopePlayer, Object level, BlockPos position,
                                   BooleanSupplier masked, BooleanSupplier live) {
        if (frame == null || scopePlayer == null || level == null || position == null) return null;
        if (frame.kind == PlayerActionScopeRules.Kind.TICKET) return null;
        PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
        boolean own = (frame.kind == PlayerActionScopeRules.Kind.USE_ON && frame.isClicked(key))
                || frame.destroying(key);
        if (!own) return null;
        if (frame.foreign() || frame.suspended()) return null;
        if (masked.getAsBoolean()) return null;
        return live.getAsBoolean() ? scopePlayer : null;
    }

    /**
     * D3 (Owner 2:17 PM 11-29, option A): a mod's adapter calls this when a structure starts its fixed sequence at
     * {@code origin}: its own length of {@code ticks} game ticks and every position it will change ({@code spots},
     * each within {@link LaterTickPlacements#MAX_REACH} of the origin, at most {@link SequenceTickets#MAX_SPOTS}).
     * When the start runs inside a live player's own action at one of {@code startedAt} (at most
     * {@link SequenceTickets#MAX_SPOTS} positions, each within that reach of the origin; {@link #sequenceStarterAt},
     * admitted), the sequence becomes that player's until it ends (overlaps: see {@link SequenceTickets}); any other
     * start (redstone, a machine, a FakePlayer) names nobody and ends the player sequences it overlaps. True when the
     * sequence is now the player's. Server thread only; never throws.
     *
     * <p>Only for a structure that runs at most one chain per origin at a time: a second trigger while a chain runs
     * there starts nothing there, whoever or whatever triggers it (a player, redstone or a machine). And this is
     * called on every start route that does start a chain (a click, a break, redstone, a machine), not only the
     * player's. Each adapter's own check shows both from the mod's bytecode, with a test; the model is the Eternal
     * Starlight keyhole's pending-tick test (a tick already queued, by a click or by redstone, starts nothing). A
     * structure that cannot show both does not use this API: the core keeps no window over every start (Advisor
     * MAJOR-A, open), so there a later starter could be credited with a chain still running from an earlier
     * start.</p>
     *
     * <p>Adapter contract (own check 1 NIT-2, MINOR-1; Advisor CS3): only for a fixed sequence the player's own
     * action sets off, never for a random or boss reward or for work a machine chooses itself; {@code spots} only as
     * that action fixed them; {@code ticks} covers the longest run the sequence can take (a step after its life names
     * nobody); only when this action really started the sequence (a structure already running, or already queued by
     * redstone, is not started again by a click); each step inside {@link #openSequence}, closed, and
     * {@link #endSequence} after the last step, both in a {@code finally}; and {@link #endSequence} from the origin
     * block's own removal when no step of it is open, so a replaced origin block never runs on the first player's
     * credit. Every adapter that calls {@link #openSequence} calls {@link #endSequence} from that removal, and its own
     * check tests an origin broken and replaced mid-sequence (the next step names nobody).</p>
     */
    public static boolean startSequence(String sequence, Level level, List<BlockPos> startedAt, BlockPos origin,
                                        int ticks, Collection<BlockPos> spots) {
        try {
            if (sequence == null || !(level instanceof ServerLevel serverLevel) || origin == null
                    || startedAt == null) return refuseSequence();
            MinecraftServer server = serverLevel.getServer();
            if (server == null || !server.isSameThread()) return refuseSequence();
            ResourceLocation dimension = serverLevel.dimension().location();
            Set<BlockPos> fixed = SequenceTickets.spots(origin, spots);
            // Advisor P2 fold: the start positions are bounded like the spots; a list out of bounds finds no player,
            // so the start names nobody, ends the player sequences it overlaps and is counted.
            List<BlockPos> starts = SequenceTickets.startedAt(origin, startedAt);
            ServerPlayer starter = null;
            for (BlockPos at : starts == null ? List.<BlockPos>of() : starts) {
                starter = sequenceStarterAt(serverLevel, at);
                if (starter != null) break;
            }
            if (starter == null || !NeoForgePlayerProvenance.isAdmittedPlayer(starter)) {
                // No player set it off: by design it names nobody, and a player's sequence it overlaps ends now.
                SequenceTickets.unowned(dimension, fixed == null ? Set.of(origin.immutable()) : fixed);
                return starts == null ? refuseSequence() : false;
            }
            long life = SequenceTickets.life(ticks);
            if (fixed == null || life < 0) return refuseSequence();
            ResourceLocation originBlock = BuiltInRegistries.BLOCK.getKey(serverLevel.getBlockState(origin).getBlock());
            Optional<ActorProvenance> actor = NeoForgePlayerProvenance.capture(starter,
                    ActorProvenance.Causality.IMMEDIATE_SECONDARY, LaterTickPlacements.DETAIL_PREFIX + originBlock);
            if (actor.isEmpty()) return refuseSequence();
            var recording = RecordingGate.get().recordingSnapshot();
            long now = serverLevel.getGameTime();
            LaterTickPlacements.Stamp stamp = LaterTickPlacements.sequenceStamp(actor.get(),
                    new WeakReference<>(starter), dimension, origin, originBlock, now, recording.serverRunId(),
                    recording.generation());
            return SequenceTickets.start(new SequenceTickets.Entry(sequence, stamp, fixed, life), now);
        } catch (Throwable failure) {
            report("sequence", failure);
            return refuseSequence();
        }
    }

    /**
     * D3: a mod's adapter calls this around each step of a started sequence at {@code origin} (try-with-resources).
     * For the player's live sequence of that name there, it opens a TICKET scope that keeps first touches at the
     * sequence's spots only and credits their place and break rows to that player, under the ticket's guards
     * ({@link #ticketDecision}; the origin may change, as the sequence changes it itself) and its one nesting rule
     * ({@link #ticketScope}). With no player's sequence there (redstone, a machine, a restart) the step names nobody,
     * by design: with no scope open on this thread nothing opens and nothing is counted; with one open, that scope
     * gets the ticket's counted foreign handle and keeps no touch while the step runs (own check 1 NIT-1). Never
     * throws.
     */
    public static Scope openSequence(String sequence, Level level, BlockPos origin) {
        try {
            ServerLevel serverLevel = level instanceof ServerLevel given ? given : null;
            MinecraftServer server = serverLevel == null ? null : serverLevel.getServer();
            SequenceTickets.Entry entry = serverLevel == null || server == null || origin == null || sequence == null
                    ? null : SequenceTickets.find(serverLevel.dimension().location(), origin, sequence);
            if (entry == null) {
                PlayerActionScopeFrame outer = outerFrame();
                return outer == null ? NOOP : ticketScope(TicketRefusal.NOT_CONFIRMED, null, outer, () -> NOOP);
            }
            LaterTickPlacements.Stamp stamp = entry.stamp;
            ServerPlayer player = stamp.player().get();
            TicketRefusal refusal = ticketDecision(
                    stamp::confirmed,
                    server::isSameThread,
                    () -> {
                        var recording = RecordingGate.get().recordingSnapshot();
                        return stamp.sameRecording(recording.serverRunId(), recording.generation());
                    },
                    () -> stamp.sameDimension(serverLevel.dimension().location()),
                    () -> stamp.origin().equals(origin),
                    () -> SequenceTickets.current(entry),
                    () -> SequenceTickets.unexpired(entry, serverLevel.getGameTime()),
                    () -> player != null && player.getUUID().equals(stamp.playerId()) && server.getPlayerList() != null
                            && LaterTickPlacements.stillOnline(stamp.player(), ServerPlayer::isRemoved,
                                    () -> server.getPlayerList().getPlayer(stamp.playerId())),
                    () -> true,
                    () -> !(OPEN.get() > 0 && ACTIVE.get() != null),
                    () -> !NeoForgePlacementAuditBridge.capturing(),
                    () -> !CommandCreditGuard.active(),
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player));
            if (endsTicket(refusal)) SequenceTickets.end(entry);
            return ticketScope(refusal, null, outerFrame(), () -> {
                Open open = new Open(new PlayerActionScopeFrame(PlayerActionScopeRules.Kind.TICKET, serverLevel, origin,
                        Thread.currentThread(), entry.spots), player, stamp);
                ACTIVE.set(open);
                OPEN.incrementAndGet();
                return open;
            });
        } catch (Throwable failure) {
            report("sequence open", failure);
            try {
                return ticketScope(TicketRefusal.NOT_CONFIRMED, null, outerFrame(), () -> NOOP);
            } catch (Throwable ignored) {
                // Nothing open to mask.
            }
            return refuseTicket();
        }
    }

    /** D3: the adapter's sequence at {@code origin} ended (its last step ran, or it stopped): its credit ends now. */
    public static void endSequence(String sequence, Level level, BlockPos origin) {
        try {
            if (!(level instanceof ServerLevel serverLevel) || origin == null || sequence == null) return;
            SequenceTickets.end(SequenceTickets.find(serverLevel.dimension().location(), origin, sequence));
        } catch (Throwable failure) {
            report("sequence end", failure);
        }
    }

    /** Sequence starts refused (a bad start, an overlap with a live sequence, no room), since this process started. */
    public static long sequenceStartsRefused() {
        return SEQUENCE_STARTS_REFUSED.sum() + SequenceTickets.refused();
    }

    private static boolean refuseSequence() {
        SEQUENCE_STARTS_REFUSED.increment();
        return false;
    }

    /** A nested destroy owns its own admission, even when an outer player's scope is masked around it. */
    public static final class MekanismDestroy {
        private final MekanismBreak removal;
        private final Open outer;
        private final int foreignDepth;

        private MekanismDestroy(MekanismBreak removal, Open outer) {
            this.removal = removal;
            this.outer = outer;
            foreignDepth = outer == null ? 0 : outer.frame.foreignDepth();
        }

        private boolean unmasked(Level level) {
            return active() == outer && (outer == null || outer.frame.unmaskedMekanismWrite(foreignDepth))
                    && !externallyMasked(level);
        }
    }

    public static MekanismDestroy enterMekanismDestroy(MekanismBreak removal) {
        MekanismDestroy previous = MEKANISM_DESTROY.get();
        if (removal != null) MEKANISM_DESTROY.set(new MekanismDestroy(removal, active()));
        else if (previous != null) MEKANISM_DESTROY.remove();
        return previous;
    }

    public static void leaveMekanismDestroy(MekanismDestroy previous, Level level, boolean destroySucceeded) {
        MekanismDestroy current = MEKANISM_DESTROY.get();
        if (previous == null) MEKANISM_DESTROY.remove();
        else MEKANISM_DESTROY.set(previous);
        if (current == null || current.outer == null) return;
        try {
            BlockPos unproven = current.removal.unprovenScopeWrite(destroySucceeded);
            if (unproven != null) current.outer.frame.own(new PlayerActionScopeFrame.Key(level, unproven));
        } catch (Throwable failure) {
            report("Mekanism break scope", failure);
        }
    }

    public static boolean unmaskedMekanismDestroy(Level level) {
        MekanismDestroy current = MEKANISM_DESTROY.get();
        return current != null && current.unmasked(level);
    }

    /**
     * The exact native Level.removeBlock call inside BlockBounding.playerDestroy: only what happens in it is the
     * harvested side's own removal. The same removal run earlier by other work never lends its player the machine.
     */
    public static boolean observeMekanismHarvestRemoval(Level level, Player player, BlockPos helper,
                                                        BooleanSupplier original) {
        MekanismDestroy current = MEKANISM_DESTROY.get();
        if (current == null || !current.unmasked(level) || !current.removal.beginHarvest(level, player, helper)) {
            return original.getAsBoolean();
        }
        try {
            return original.getAsBoolean();
        } finally {
            current.removal.endHarvest();
        }
    }

    /** The exact native Level.removeBlock call inside BlockBounding.onRemove. */
    public static boolean observeMekanismDeferredRemoval(Level level, BlockPos main, BlockPos helper,
                                                          BlockState state, BlockState replacement,
                                                          boolean movedByPiston, BooleanSupplier original) {
        MekanismDestroy current = MEKANISM_DESTROY.get();
        if (current == null || !current.removal.handlesDeferred(level)) return original.getAsBoolean();
        return current.removal.observeDeferred(main, helper, state, replacement,
                !movedByPiston && current.unmasked(level), original);
    }

    // ----- the observer and its masks -------------------------------------------------------------------------------

    /**
     * Level#setBlock(BlockPos, BlockState, int, int) at its head: the first unmasked touch of a position; a later
     * write at a position he already touched taints it when masked (review-01 MAJOR-1); a block change of another
     * player's nested action is counted (review-01 MINOR-8).
     */
    public static void beforeSetBlock(Level level, BlockPos position, BlockState newState) {
        if (OPEN.get() == 0) return;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed) return;
            if (!(level instanceof ServerLevel) || position == null) return;
            if (open.quarkPlanting != null) {
                open.quarkPlanting.beforeWrite(level, position, level.getBlockState(position), newState,
                        open.frame.foreign() || open.frame.suspended() || externallyMasked(level),
                        open.frame.foreign() || CommandCreditGuard.active());
            }
            PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
            boolean asked = open.frame.takeTurn(key, newState);
            if (key.equals(open.quarkReset)) {
                if ((open.frame.foreign() || open.frame.suspended() || externallyMasked(level))
                        && level.getBlockState(position) != newState) {
                    open.frame.rewrite(key, true, level.getBlockState(position));
                }
                return;
            }
            if (open.frame.quarkHarvestOnly) return;
            MekanismDestroy mekanism = MEKANISM_DESTROY.get();
            if (mekanism != null && mekanism.removal.beforeWrite(level, position, newState, mekanism.unmasked(level),
                    open.frame.foreign() ? null : open.player)) {
                open.frame.own(key);
                return;
            }
            boolean touched = open.frame.touched(key);
            boolean foreign = open.frame.foreign();
            if (touched || foreign) {
                BlockState current = level.getBlockState(position);
                if (current == newState) return;
                if (foreign) open.frame.foreignWrite();
                if (touched) open.frame.rewrite(key, foreign || externallyMasked(level), current,
                        asked || growsFromBroken(open, key, newState) || putBack(open, key, current, newState));
                if (touched && current.getBlock() != newState.getBlock()) {
                    open.frame.replaced(key, setByItsMod(open, key, newState));
                }
                return;
            }
            if (!open.frame.wantsTouch(key)) return;
            if (externallyMasked(level)) return;
            BlockState before = level.getBlockState(position);
            if (before == newState) return;
            boolean minerSide = minerSide(open, level, position, before);
            PlayerActionScopeFrame.Touch touch = open.frame.touch(key, before);
            touch.minerSide = minerSide;
            touch.byItself = asked || growsFromBroken(open, key, newState) || putBack(open, key, before, newState);
            touch.setByItsMod = setByItsMod(open, key, newState);
            captureTouch(open, level, position, touch);
        } catch (Throwable failure) {
            report("touch", failure);
        }
    }

    /**
     * Only while the block's own code runs: a tool or a server script that sets such a block during the break does it for
     * the player. The call stack is read only when a block of the broken one's kind is written.
     */
    private static boolean growsFromBroken(Open open, PlayerActionScopeFrame.Key key, BlockState written) {
        if (!open.frame.growsFromBroken(key, written, at -> ((Level) at.level()).getBlockState(at.position()))) return false;
        String type = written.getBlock().getClass().getName();
        return WALKER.walk(frames -> frames.anyMatch(frame -> frame.getClassName().equals(type)));
    }

    private static boolean putBack(Open open, PlayerActionScopeFrame.Key key, BlockState old, BlockState written) {
        return open.frame.putBack(key, old, written, BlockMovers.putsBack(old, written));
    }

    /**
     * Whether a mod is putting its own version in the place of the clicked block right now, as Visual Workbench does with a
     * Crafting Table. The call stack is read only for a block that looks like such a version.
     */
    private static boolean setByItsMod(Open open, PlayerActionScopeFrame.Key key, BlockState now) {
        BlockState first = open.frame.firstState(key);
        return open.frame.isClicked(key) && PlayerActionScopeRules.ownVersion(first, now, open.frame.kind,
                open.frame.emptyHand, false) && BlockWriter.isOwnMod(PlayerActionScopeRules.modsOwn(first, now));
    }

    /**
     * A block was told that a neighbour changed, and it wants to be {@code into} now: a stem whose melon is gone, or a fire
     * that has soul soil under it now. The game asks blocks that aren't in the world yet, too, so only the block that
     * really stands there counts. A block that wants to be air falls off, which is a break as before.
     */
    public static void turnsInto(LevelAccessor world, BlockPos position, BlockState now, BlockState into) {
        if (OPEN.get() == 0) return;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed) return;
            if (!(world instanceof ServerLevel level) || position == null || into == null || into.isAir()) return;
            if (level.getBlockState(position) != now) return;
            open.frame.turning(new PlayerActionScopeFrame.Key(level, position), into);
        } catch (Throwable failure) {
            report("turn", failure);
        }
    }

    /** Whether {@code before} is a side block of a Digital Miner that still stands or that this action removed. */
    private static boolean minerSide(Open open, Level level, BlockPos position, BlockState before) {
        if (!DigitalMinerParts.isSide(before)) return false;
        MekanismDestroy destroy = MEKANISM_DESTROY.get();
        if (destroy != null && destroy.removal.breaksSideAt(level, position)) return true;
        return DigitalMinerParts.belongsToMiner(level, position, main ->
                destroy != null && destroy.removal.minerAt(level, main)
                        || DigitalMinerParts.isMiner(open.frame.firstState(new PlayerActionScopeFrame.Key(level, main))));
    }

    /** Whether a planned place is a side block that a Digital Miner, standing now, set around itself. */
    private static boolean placedMinerSide(PlayerActionScopeFrame.Planned planned) {
        if (planned.outcome() != PlayerActionScopeRules.Outcome.PLACE
                && planned.outcome() != PlayerActionScopeRules.Outcome.SWAP) return false;
        return DigitalMinerParts.isSide(planned.after()) && DigitalMinerParts.belongsToMiner(
                (Level) planned.touch().key.level(), planned.touch().key.position(), main -> false);
    }

    private static void captureTouch(Open open, Level level, BlockPos position, PlayerActionScopeFrame.Touch touch) {
        BlockState before = touch.before;
        touch.locationFrame = AuditBlockLocations.capture(level, position).orElse(null);
        if (touch.minerSide) {
            // The machine already took this block's tile: reading it here would make a new one in the level.
            touch.preimage = new BlockAuditPreimage(System.currentTimeMillis(), level.dimension().location(), position,
                    before, CanonicalBlockStateSnapshot.of(before), BlockEntityEvidence.absent());
            touch.script = scriptDetail();
            return;
        }
        touch.preimage = BlockAuditPreimage.capture(System.currentTimeMillis(), level, position, before,
                RecordingGate.get().canAcceptAuditWrite());
        if (open.frame.kind.isUse() && before.hasBlockEntity()) touch.contents = heldStacks(level, position, before);
        touch.script = scriptDetail();
    }

    /**
     * Masks the frame cannot see itself: a mod that is moving this block, a command running (Q4), or an explosion
     * removing blocks in that level.
     */
    private static boolean externallyMasked(Level level) {
        if (BlockMovers.movingNow()) return true;
        return CommandCreditGuard.active() || ExplosionRemovalAudit.removingBlocksNow(level);
    }

    /** A neighbour-changed callback at {@code position}: suspends the observer unless it is the clicked block. */
    public static boolean suspendForNeighbourUpdate(Level level, BlockPos position) {
        if (OPEN.get() == 0) return false;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed || !open.frame.suspendsNeighbourUpdateAt(level, position)) return false;
            open.frame.suspend();
            return true;
        } catch (Throwable failure) {
            report("suspend", failure);
            return false;
        }
    }

    /** A chunk task run inside the call (a chunk loaded by the action): always suspended. */
    public static boolean suspendForChunkTask() {
        if (OPEN.get() == 0) return false;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed) return false;
            open.frame.suspend();
            return true;
        } catch (Throwable failure) {
            report("suspend", failure);
            return false;
        }
    }

    /** Ends one suspension that returned true. */
    public static void resume() {
        try {
            Open open = ACTIVE.get();
            if (open != null) open.frame.resume();
        } catch (Throwable failure) {
            report("resume", failure);
        }
    }

    /**
     * Called by RecordingGate for every row offered while a scope is open on this thread, before the offer.
     * Never throws (review-01 MINOR-1: any failure, a StackOverflowError too, is caught and counted, so the offer
     * always runs).
     */
    public static void noteWritten(TrailEntry record) {
        if (OPEN.get() == 0 || record == null) return;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed) return;
            note(open, record);
        } catch (Throwable failure) {
            report("note", failure);
        }
    }

    /** {@link #noteWritten(TrailEntry)} for one action's rows. */
    public static void noteWritten(List<TrailEntry> records) {
        if (OPEN.get() == 0 || records == null) return;
        try {
            Open open = ACTIVE.get();
            if (open == null || open.closed) return;
            for (TrailEntry record : records) note(open, record);
        } catch (Throwable failure) {
            report("note", failure);
        }
    }

    private static void note(Open open, TrailEntry record) {
        try {
            if (record == null) return;
            // GF-DIRECTSTORE: any container, drop or pickup row, with or without a location, refuses the direct store.
            switch (record.kind()) {
                case OPENED_OR_CLOSED, PUT_IN, TOOK_OUT, DROPPED, PICKED_UP ->
                        open.itemRows = true;
                default -> { }
            }
            if (record.where() == null) return;
            QuarkHarvestSite site = open.quarkHarvestClick == null ? null : open.quarkHarvestClick.site;
            if (site != null && quarkHarvestActor(open, (Level) site.key.level(), open.player) && quarkTryInClick(true)) {
                site.note(open, record);
            }
            switch (record.kind()) {
                case BROKE, PLACED, BLEW_UP -> open.blockRowsWritten.add(record.where());
                case TOOK_OUT -> open.withdrawalsWritten.add(record.where());
                default -> { }
            }
        } catch (Throwable failure) {
            open.itemRows = true; // GF-DIRECTSTORE: a row that could not be noted refuses the direct store
            report("note", failure);
        }
    }

    private static Open active() {
        if (OPEN.get() == 0) return null;
        Open open = ACTIVE.get();
        return open == null || open.closed ? null : open;
    }

    /** Whether a scope is open on this thread (graves design r6, 4.1: the sneak frame arms only when none is). */
    static boolean scopeOpenOnThread() {
        return active() != null;
    }

    /**
     * The one object of the action scope open on this thread, or null when none is: two reads that give the same object
     * were made inside the same action ({@link HeldDeath}). A nested action of the same player joins the outermost scope,
     * so it gives that one's object. It proves no player by itself. Read only.
     */
    static Object openScopeIdentity() {
        return active();
    }

    /**
     * GF-LAUNCH rule 4 and the ownerless marks: the player of this thread's open scope when it is his own frame (never a
     * Foreign handle) of one of {@code kinds} and not suspended (a neighbour update, a chunk task, bone meal). Null when
     * no scope is open or it is masked. The command and explosion masks are the caller's. Read only; never throws.
     */
    static ServerPlayer launchActor(Set<PlayerActionScopeRules.Kind> kinds) {
        try {
            Open open = active();
            if (open == null || kinds == null || !kinds.contains(open.frame.kind)) return null;
            if (open.frame.suspended() || open.frame.foreign()) return null;
            return open.player;
        } catch (Throwable failure) {
            report("launch", failure);
            return null;
        }
    }

    /** A payload whose scope was refused opens nothing; only {@link #payloadSender} knows its sender while it runs. */
    private static Scope unscoped(ServerPlayer sender) {
        ServerPlayer outer = UNSCOPED_SENDER.get();
        UNSCOPED_SENDER.set(sender);
        return () -> {
            if (outer == null) UNSCOPED_SENDER.remove();
            else UNSCOPED_SENDER.set(outer);
        };
    }

    /**
     * The player who sent the custom payload whose task runs on this thread, also when no scope opened for them (a
     * gadget in hand), or null. It proves no action: use it only to leave a name alone, never to give one.
     */
    static ServerPlayer payloadSender() {
        ServerPlayer unscoped = UNSCOPED_SENDER.get();
        return unscoped != null ? unscoped : launchActor(Set.of(PlayerActionScopeRules.Kind.PAYLOAD));
    }

    /**
     * The player {@link #launchActor} names, but not for a break that neither a packet nor vanilla's own delayed break
     * began: a script can break a block with the game mode of a player who does nothing.
     */
    static ServerPlayer provenBreakActor(Set<PlayerActionScopeRules.Kind> kinds) {
        ServerPlayer player = launchActor(kinds);
        if (player == null || launchActor(Set.of(PlayerActionScopeRules.Kind.DESTROY)) == null) return player;
        return delayedPlayerDestroy() ? player : null;
    }

    /**
     * FC-1 (Owner FC-1 (a), FU-220): the player of this thread's open pulled scope ({@link #openPulled}) when that
     * scope was opened for exactly {@code vehicle}, is its own frame (never a Foreign handle, no ticket work) and is not
     * suspended. Null otherwise: no scope, any other scope (an openSteered one included), another cart. Read only;
     * never throws.
     */
    static ServerPlayer pulledActor(Entity vehicle) {
        try {
            Open open = active();
            if (open == null || vehicle == null || !pulledFor(open.frame.kind, open.frame.pulled, open.pulledVehicle,
                    vehicle)) return null;
            if (open.frame.suspended() || open.frame.foreign()) return null;
            return open.player;
        } catch (Throwable failure) {
            try {
                report("permit", failure);
            } catch (Throwable ignored) {
                // Even an Error in EventTrail's own report never reaches the mod's sow.
            }
            return null;
        }
    }

    /** FC-1: a STEERED frame that is a pulled frame, opened for this very vehicle (identity). */
    static boolean pulledFor(PlayerActionScopeRules.Kind kind, boolean pulled, Object openedFor, Object vehicle) {
        return kind == PlayerActionScopeRules.Kind.STEERED && pulled && vehicle != null && openedFor == vehicle;
    }

    /**
     * GF-LAUNCH rule 1 and rule 2: whether this thread's open scope, if there is one, masks a launch mark for
     * {@code playerId}: it is suspended, a Foreign handle is running in it, or it is another player's scope. No open
     * scope masks nothing. A failure masks. Read only; never throws.
     */
    static boolean masksLaunch(UUID playerId) {
        try {
            Open open = active();
            if (open == null) return false;
            return open.frame.suspended() || open.frame.foreign() || playerId == null
                    || !playerId.equals(open.playerId);
        } catch (Throwable failure) {
            report("launch", failure);
            return true;
        }
    }

    /**
     * Graves design r6, 1.7 route B (step 0b's scope part, installed in {@link GraveTakerEvidence}): whether this
     * thread's open scope is the player's own and at this grave now. Read only; never throws.
     */
    static boolean actingAt(UUID playerId, Object level, BlockPos position) {
        try {
            Open open = active();
            if (open == null) return false;
            return actingAt(open.frame, open.playerId, playerId, level, position);
        } catch (Throwable failure) {
            report("evidence", failure);
            return false;
        }
    }

    /**
     * The rule on the frame alone: the scope's player is the taker (a nested other player's action, a Foreign
     * handle, never counts) and either the frame is USE_ON or GRAVE_SNEAK clicked at the grave's level and position,
     * or his own destroyBlock of the grave's position is running now, whatever the frame's kind (a DESTROY frame, a
     * PLAYER_ACTION frame, a side block broken inside another block's frame). A USE frame has no clicked position. A
     * TICKET frame is never acting at a grave (GF-SCOPE-TICKET: no grave retrieval from later-tick work).
     */
    static boolean actingAt(PlayerActionScopeFrame frame, UUID scopePlayer, UUID taker, Object level,
                            BlockPos position) {
        if (frame == null || scopePlayer == null || taker == null || level == null || position == null) return false;
        if (!taker.equals(scopePlayer) || frame.foreign()) return false;
        // GF-SCOPE-TICKET (own check 1 MINOR-2): a ticket's later-tick work never credits a grave retrieval, not even
        // through the stamped player's own destroyBlock running inside it.
        if (frame.kind == PlayerActionScopeRules.Kind.TICKET) return false;
        PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, position);
        PlayerActionScopeRules.Kind kind = frame.kind;
        if ((kind == PlayerActionScopeRules.Kind.USE_ON || kind == PlayerActionScopeRules.Kind.GRAVE_SNEAK)
                && frame.isClicked(key)) return true;
        return frame.destroying(key);
    }

    // ----- GF-SCOPEACTOR --------------------------------------------------------------------------------------------

    /**
     * GF-SCOPEACTOR (FU-205): the player whose own use-on click is running now at this level and position, for an
     * adapter whose store-changing method has no player and whose only caller with one is the block's
     * {@code useItemOn} (R5: never hooked). Read only: it opens, closes and extends no scope, keeps no touch and
     * changes no credit rule. It answers from this thread's open scope only, so another thread, a later tick and work
     * queued for later always get null.
     *
     * <p>Null unless a USE_ON scope is open on this thread, clicked in this very level at this position; no other real
     * player's nested action and no mod's ticket work runs inside it now; its observer is not masked now (a neighbour
     * update of another block, a chunk task, a command, an explosion removing blocks in that level); and its player
     * is still live in that level (not removed, not disconnected, alive), in survival or creative (FU-300, Owner D5;
     * never adventure or spectator) and not a FakePlayer. Never throws.</p>
     *
     * <p>The bone-meal-already-used mask and the part-removal bridge's ownership of a clicked position are left out on
     * purpose: neither applies to its callers, and DirectStore's claim step still stops double rows.</p>
     */
    public static ServerPlayer useOnPlayerAt(Level level, BlockPos position) {
        try {
            Open open = active();
            if (open == null) return null;
            ServerPlayer player = open.player;
            return useOnPlayerAt(open.frame, player, level, position, () -> externallyMasked(level),
                    () -> !player.isRemoved() && !player.hasDisconnected() && player.isAlive()
                            && player.level() == level
                            && CreativeStoreMoves.admitsMode(player.gameMode.getGameModeForPlayer())
                            && !NeoForgePlayerProvenance.isSynthetic(player));
        } catch (Throwable failure) {
            report("scope actor", failure);
            return null;
        }
    }

    /**
     * The rule on the frame alone: {@code scopePlayer} only for a USE_ON frame clicked at {@code level} (identity) and
     * {@code position}, with no foreign handle (another real player's nested action, a mod's ticket work) and no
     * suspension open on it now, not {@code masked}, and then {@code live} (asked last, only when all else passed).
     */
    static <P> P useOnPlayerAt(PlayerActionScopeFrame frame, P scopePlayer, Object level, BlockPos position,
                               BooleanSupplier masked, BooleanSupplier live) {
        if (frame == null || scopePlayer == null || level == null || position == null) return null;
        if (frame.kind != PlayerActionScopeRules.Kind.USE_ON) return null;
        if (!frame.isClicked(new PlayerActionScopeFrame.Key(level, position))) return null;
        if (frame.foreign() || frame.suspended()) return null;
        if (masked.getAsBoolean()) return null;
        return live.getAsBoolean() ? scopePlayer : null;
    }

    /**
     * Lead ruling (p2gf-5 #3): positions the placement boundary captured belong to the boundary. Every position of a
     * real player's place event inside the boundary is owned, whatever {@code recording.blocks.multiPlace.enabled}
     * says, so the observer never adds a second row and never records a partner the setting leaves out. A place
     * event outside the boundary (a hoe, an axe, a shovel, flint and steel) owns nothing: the observer records it.
     * FU-247 (own check MINOR-1): inside a TICKET scope, a place event of a FakePlayer or of any player object other
     * than the ticket's own is owned whatever the boundary says, so it writes no row and names no player.
     */
    static void onPlace(BlockEvent.EntityPlaceEvent event) {
        Open open = active();
        if (open == null) return;
        try {
            boolean ticketForeign = event.getEntity() instanceof ServerPlayer placer
                    && ticketOwnsPlace(open.frame.kind, open.player, placer,
                            NeoForgePlayerProvenance.isSynthetic(placer));
            if (!ticketForeign) {
                if (!NeoForgePlacementAuditBridge.capturing()) return;
                if (!(event.getEntity() instanceof ServerPlayer player)
                        || NeoForgePlayerProvenance.isSynthetic(player)
                        || !NeoForgePlayerProvenance.isListedPlayer(player)) return; // FakePlayer work: the scope's
            }
            List<BlockPos> members = new ArrayList<>();
            if (event instanceof BlockEvent.EntityMultiPlaceEvent multi) {
                for (BlockSnapshot snapshot : multi.getReplacedBlockSnapshots()) members.add(snapshot.getPos());
            }
            own(open.frame, event.getLevel(), event.getPos(), members);
        } catch (Throwable failure) {
            report("place", failure);
        }
    }

    /** Owns a captured place event's primary position and every member position. */
    static void own(PlayerActionScopeFrame frame, Object level, BlockPos primary, List<BlockPos> members) {
        for (BlockPos member : members) frame.own(new PlayerActionScopeFrame.Key(level, member));
        frame.own(new PlayerActionScopeFrame.Key(level, primary));
    }

    static void onEntityJoin(EntityJoinLevelEvent event) {
        if (event.getEntity() instanceof LivingEntity living) ItemFinish.livingJoined(living, event.getLevel());
        Open open = active();
        if (open == null) return;
        try {
            Entity entity = event.getEntity();
            if (!(entity instanceof ItemEntity) && !(entity instanceof net.minecraft.world.entity.ExperienceOrb)) {
                open.frame.entityJoined = true;
            }
            if (!(entity instanceof ItemEntity) && !(entity instanceof net.minecraft.world.entity.ExperienceOrb) && open.directStore != null) open.directStore.otherJoined = true;
            if (entity instanceof ItemEntity item) {
                open.fallen.add(item);
                DirectStoreActions.noteFrameJoin(blockStoreWatch(open), item, event.getLevel(),
                        open.frame.foreign() || open.frame.suspended());
                if (event.isCanceled() && open.directStore != null && open.directStore.mysticalPedestal != null) {
                    open.directStore.mysticalPedestal.cancelJoin();
                }
                if (open.flowerPot != null) open.flowerPot.itemJoined(item);
                if (open.servings != null) open.servings.itemJoined(item);
            }
            if (entity instanceof ItemEntity item) {
                joined(open.frame, event.getLevel(), false,
                        BlockPos.containing(item.getX(), item.getY(), item.getZ()));
                DirectStoreActions.noteSpill(open.directStore, item, event.getLevel(),
                        BlockPos.containing(item.getX(), item.getY(), item.getZ()),
                        CommandCreditGuard.active() || open.frame.foreign() || open.frame.suspended());
            } else if (entity instanceof PrimedTnt tnt) {
                joined(open.frame, event.getLevel(), true, tnt.blockPosition());
            }
        } catch (Throwable failure) {
            report("drop", failure);
        }
    }

    /**
     * An entity joined inside the scope: an item entity marks its cell as dropped produce; primed TNT (p2gf-4 #6)
     * makes its cell the TNT shape's (the ignition and explosion rows), so the observer writes no break row there.
     */
    static void joined(PlayerActionScopeFrame frame, Object level, boolean primedTnt, BlockPos cell) {
        PlayerActionScopeFrame.Key key = new PlayerActionScopeFrame.Key(level, cell);
        if (primedTnt) frame.own(key);
        else frame.dropAt(key);
    }

    static void onEntityLeave(EntityLeaveLevelEvent event) {
        Open open = active();
        if (open == null) return;
        try {
            if (event.getEntity() instanceof ItemEntity item) {
                took(open, event.getLevel(), item.getX(), item.getY(), item.getZ(),
                        item.getUUID(), item.getItem(), item.getRemovalReason());
            }
        } catch (Throwable failure) {
            report("take", failure);
        }
    }

    static void took(Open open, Level level, double x, double y, double z, UUID entityId, ItemStack stack,
                     Entity.RemovalReason reason) {
        if (!PlayerActionScopePickups.keepsTake(open.frame.kind.isUse(), open.inventoryBefore != null,
                open.ticket != null, open.frame.suspended(), open.frame.foreign(), level == open.player.level(),
                reason, stack, () -> takeDistanceSquared(open.player, x, y, z),
                CommandPresence::inCommand, () -> ExplosionRemovalAudit.removingBlocksNow(level))) return;
        if (open.taken.size() < PlayerActionScopePickups.MAX_TAKEN) {
            AuditLocation location = new AuditLocation(level.dimension().location(), BlockPos.containing(x, y, z));
            open.taken.add(new PlayerActionScopePickups.Taken(entityId, location, stack.copy()));
        } else {
            open.takenNotKept++;
        }
    }

    private static double takeDistanceSquared(ServerPlayer player, double x, double y, double z) {
        double dx = x - player.getX();
        double dy = y - player.getY();
        double dz = z - player.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * p2gf-4 #7: a part-removal use action is open at the clicked position, so it is that bridge's (its AE2,
     * Integrated Dynamics and Ender IO readers write the rows); the observer writes none there.
     */
    public static void ownClickedForBridge() {
        Open open = active();
        if (open == null) return;
        try {
            open.frame.ownClicked();
        } catch (Throwable failure) {
            report("own", failure);
        }
    }

    static void onBoneMeal(BonemealEvent event) {
        try {
            Open open = active();
            if (open != null) open.frame.boneMealUsed();
        } catch (Throwable failure) {
            report("bone meal", failure);
        }
    }

    /**
     * The stacks in a block that the click is about to change. Null when its loot is still to roll: reading a slot would
     * roll it with no player, and a click that only changes the block's look (a chest set beside it, water) leaves it be.
     */
    private static List<ItemStack> heldStacks(Level level, BlockPos position, BlockState state) {
        List<ItemStack> held = new ArrayList<>();
        BlockEntity blockEntity = level.getBlockEntity(position);
        if (DirectStoreSources.lootBehind(blockEntity)) return null;
        if (blockEntity instanceof Container container) return copiesIn(container);
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, position, state, blockEntity, null);
        if (handler == null) return held;
        if (DirectStoreSources.lootBehind(handler)) return null;
        for (int slot = 0; slot < handler.getSlots() && held.size() < MAX_HELD_STACKS; slot++) {
            ItemStack stack = handler.getStackInSlot(slot);
            if (!stack.isEmpty()) held.add(stack.copy());
        }
        return held;
    }

    /** Copies of what lies in a container now, in the order of its slots. The real stacks are about to move. */
    static List<ItemStack> copiesIn(Container container) {
        List<ItemStack> copies = new ArrayList<>();
        int slots = container.getContainerSize();
        for (int slot = 0; slot < slots && copies.size() < MAX_HELD_STACKS; slot++) {
            ItemStack stack = container.getItem(slot);
            if (!stack.isEmpty()) copies.add(stack.copy());
        }
        return copies;
    }

    /** Q5/Q7: a KubeJS script or a Lychee recipe on the call stack of the touch. */
    private static String scriptDetail() {
        return WALKER.walk(frames -> scriptDetail(frames.limit(256).map(StackWalker.StackFrame::getClassName)));
    }

    static String scriptDetail(Stream<String> classNames) {
        Iterator<String> names = classNames.iterator();
        while (names.hasNext()) {
            String name = names.next();
            if (name.startsWith("dev.latvian.mods.kubejs.") || name.startsWith("dev.latvian.mods.rhino.")) {
                return "script KubeJS";
            }
            if (name.startsWith("snownee.lychee.")) return "recipe Lychee";
        }
        return null;
    }

    // ----- closing --------------------------------------------------------------------------------------------------

    private static void close(Open open) {
        if (open.closed) return;
        open.closed = true;
        try {
            if (ACTIVE.get() == open) ACTIVE.remove();
        } catch (Throwable failure) {
            report("close", failure);
        }
        OPEN.decrementAndGet();
        finishVanishedStore(open);
        // GF-DIRECTSTORE (fix round 1, MINOR-3): the observer's block rows first; the direct-store watch then refuses
        // (OTHER_BLOCK_ROWS) when the observer planned a row at its clicked position, or when that is unknown.
        boolean clickedRow;
        try {
            clickedRow = finish(open);
        } catch (Throwable failure) {
            clickedRow = true; // cannot tell: the side that writes no direct-store row
            report("close", failure);
        }
        finishDirectStore(open, clickedRow);
        finishEntityStore(open);
        finishFlowerPot(open, clickedRow);
        finishServings(open, clickedRow);
    }

    private static void finishFlowerPot(Open open, boolean clickedRow) {
        FlowerPotMoves.Watch watch = open.flowerPot;
        if (watch == null) return;
        try {
            FlowerPotMoves.finish(watch, DirectStoreActions.scopeEvidence(open.frame,
                    new PlayerActionScopeFrame.Key(watch.level, watch.position), open.itemRows,
                    !open.blockRowsWritten.isEmpty(), clickedRow));
        } catch (Throwable failure) {
            report("flower pot", failure);
        }
    }

    private static void finishServings(Open open, boolean clickedRow) {
        BlockServings.Watch watch = open.servings;
        if (watch == null) return;
        if (watch.creative != null) watch.creative.close();
        try {
            BlockServings.finish(watch, DirectStoreActions.scopeEvidence(open.frame,
                    new PlayerActionScopeFrame.Key(watch.level, watch.position), open.itemRows,
                    !open.blockRowsWritten.isEmpty(), clickedRow));
        } catch (Throwable failure) {
            report("block servings", failure);
        }
    }

    /**
     * GF-VANILLA-ENTITY: the entity-store watch's close, with what this scope saw while it was open (any block change,
     * the observer's rows included, refuses it).
     */
    private static void finishEntityStore(Open open) {
        EntityStoreActions.Watch watch = open.entityStore;
        if (watch == null) return;
        open.entityStore = null;
        try {
            EntityStoreActions.finish(watch, EntityStoreActions.scopeEvidence(open.frame, open.itemRows,
                    !open.blockRowsWritten.isEmpty()));
        } catch (Throwable failure) {
            report("entity store", failure);
            EntityStoreActions.finish(watch, null); // ends the watch once, writes nothing (never throws)
        }
    }

    /** A reader's vanished-store withdrawal goes first so the observer skips that position's withdrawal. */
    private static void finishVanishedStore(Open open) {
        DirectStoreActions.Watch watch = open.directStore;
        if (watch == null) return;
        try {
            if (!DirectStoreActions.watchesVanishedStore(watch, open.frame.kind.isUse(),
                    open.frame.hadBreakSession())) return;
            PlayerActionScopeFrame.Key store = new PlayerActionScopeFrame.Key(watch.level, watch.position);
            AuditLocation written = DirectStoreActions.finishVanished(watch,
                    DirectStoreActions.scopeEvidence(open.frame, store, open.itemRows,
                            !open.blockRowsWritten.isEmpty(), false));
            if (written != null) open.withdrawalsWritten.add(written);
        } catch (Throwable failure) {
            report("vanished direct store", failure);
            DirectStoreActions.finish(watch, null);
        }
    }

    /** GF-DIRECTSTORE: the watch's close, with what this scope saw while it was open (DirectStoreActions' order). */
    private static void finishDirectStore(Open open, boolean clickedRow) {
        DirectStoreActions.Watch watch = blockStoreWatch(open);
        if (watch == null) return;
        open.directStore = null;
        open.frameBreakStore = null;
        try {
            PlayerActionScopeFrame.Key clicked = new PlayerActionScopeFrame.Key(watch.level, watch.position);
            DirectStoreActions.allowUpgradedStores(watch, open.frame);
            DirectStoreActions.finish(watch, DirectStoreActions.scopeEvidence(open.frame, clicked, open.itemRows,
                    !open.blockRowsWritten.isEmpty(), clickedRow));
        } catch (Throwable failure) {
            report("direct store", failure);
            DirectStoreActions.finish(watch, null); // ends the watch once, writes nothing (never throws)
        }
    }

    private static DirectStoreActions.Watch blockStoreWatch(Open open) {
        return open.directStore == null ? open.frameBreakStore : open.directStore;
    }

    /** GF-DIRECTSTORE: the open direct-store watch's clicked key, or null when the scope has none. */
    private static PlayerActionScopeFrame.Key watchedKey(Open open) {
        DirectStoreActions.Watch watch = blockStoreWatch(open);
        return watch == null ? null : new PlayerActionScopeFrame.Key(watch.level, watch.position);
    }

    /**
     * The observer's rows. Returns whether its plan had a row at the direct-store watch's clicked position (always
     * false without a watch), whether or not that row is then written (a withheld location, the row cap or the gate).
     */
    private static boolean finish(Open open) {
        PlayerActionScopeFrame frame = open.frame;
        int notChecked = frame.touchesNotChecked() + frame.dropCellsNotKept();
        if (notChecked > 0) {
            NOT_CHECKED.add(notChecked);
            warn("{} block changes or drops in one player action were not checked (more than {}); not recorded",
                    notChecked, PlayerActionScopeFrame.MAX_TOUCHES);
        }
        if (frame.foreignWrites() > 0) {
            NOT_CHECKED.add(frame.foreignWrites());
            warn("{} block changes of another player's action nested in one player action were refused (never"
                    + " credited to the outer player); not recorded", frame.foreignWrites());
        }
        if (frame.ticketWorkWrites() > 0) {
            NOT_CHECKED.add(frame.ticketWorkWrites());
            warn("{} block changes of a mod's later-tick ticket work run inside one open player action were refused"
                    + " (a ticket never shares a scope; never credited to anyone); not recorded",
                    frame.ticketWorkWrites());
        }
        if (frame.outsideTicket() > 0) {
            NOT_CHECKED.add(frame.outsideTicket());
            if (frame.kind == PlayerActionScopeRules.Kind.IMPACT) {
                warn("{} block changes in one projectile impact scope were in another level or more than {} blocks"
                        + " from its hit block (never credited); not recorded", frame.outsideTicket(),
                        LaterTickPlacements.MAX_REACH);
            } else {
                warn("{} block changes in one later-tick ticket scope were in another level or more than {} blocks from"
                        + " its origin (never credited); not recorded", frame.outsideTicket(),
                        LaterTickPlacements.MAX_REACH);
            }
        }
        if (frame.touchCount() == 0 && !open.taken.isEmpty()) offerTakenAlone(open);
        if (frame.touchCount() == 0) return false;
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains = open.inventoryBefore == null
                ? Map.of()
                : PlayerActionScopeGains.gains(open.inventoryBefore, inventory(open.player));
        PlayerActionScopeFrame.Plan plan = frame.plan(
                key -> ((Level) key.level()).getBlockState(key.position()),
                touch -> alreadyWritten(open, touch),
                !gains.isEmpty());
        frame.putIn = putIn(open, plan);
        boolean clickedRow = plan.rowAt(watchedKey(open));
        if (plan.harvestRefused() > 0) {
            RIGHT_CLICK_HARVESTS_REFUSED.add(plan.harvestRefused());
            warn("right-click harvest refused at {} positions in one player action (a use scope, a lower age or"
                    + " picked berries, and produce for that position are all needed); not recorded",
                    plan.harvestRefused());
        }
        if (plan.unproven() > 0) {
            NOT_CHECKED.add(plan.unproven());
            int warned = plan.unproven() - plan.liquidLevel();
            if (warned > 0) {
                warn("{} block changes in one player action could not be proven his (masked work such as an"
                        + " explosion, a command or a neighbour update changed the same position, an unproven"
                        + " conversion, or a fluid change that is no source put in or taken out); not recorded",
                        warned);
            }
            // Review-02 NIT 4: a liquid block's own level change (a water bucket into flowing water) is common; it is
            // counted above like the rest, and logged at debug level only.
            if (plan.liquidLevel() > 0) {
                LOGGER.debug("[EVENTTRAIL_SCOPE] {} liquid level changes in one player action could not be proven his;"
                        + " counted, not recorded", plan.liquidLevel());
            }
        }
        if (plan.rows().isEmpty() && open.taken.isEmpty() && open.quarkPlanting == null) return clickedRow;
        if (!RecordingGate.get().admitCapture()) return clickedRow;

        long now = System.currentTimeMillis();
        // Review-01 MINOR-9: one group per planned position (a harvest's break and place rows together) and per
        // withdrawal, so the row cap keeps or drops each group whole.
        List<List<TrailEntry>> groups = new ArrayList<>();
        Set<BlockPos> quarkPlaces = open.quarkPlanting == null ? Set.of() : new HashSet<>();
        List<PlayerActionScopeGains.Vanished> vanished = new ArrayList<>();
        PlayerActionScopeGains.Grant packed = null;
        List<PlayerActionScopeGains.Grant> packedStacks = List.of();
        // GF-SCOPE-TICKET (Advisor fold): each ticket row's own touched position (the touch key's, not the row's
        // AuditLocation, which can differ), for the stamp's written set.
        Map<TrailEntry, BlockPos> rowPositions = open.ticket == null ? null : new IdentityHashMap<>();
        for (PlayerActionScopeFrame.Planned planned : plan.rows()) {
            PlayerActionScopeFrame.Touch touch = planned.touch();
            if (touch.minerSide && planned.outcome() == PlayerActionScopeRules.Outcome.BREAK) continue;
            if (placedMinerSide(planned)) continue;
            if (frame.nobodyPlaced(planned) || frame.groundOfATree(planned)) continue;
            if (quarkPlantingRefuses(open, touch.key)) continue;
            Optional<AuditLocation> location = location(touch);
            if (location.isEmpty() || !(touch.preimage instanceof BlockAuditPreimage preimage)) {
                LOCATION_WITHHELD.increment();
                continue;
            }
            Level level = (Level) touch.key.level();
            BlockPos position = touch.key.position();
            int groupsBefore = groups.size();
            switch (planned.outcome()) {
                case BREAK -> {
                    groups.add(List.of(row(open, touch, ActionKind.BROKE, location.get(), touch.before,
                            preimage, null, now)));
                    PlayerActionScopeGains.Grant pickedUp = handPickupGrant(open, touch);
                    if (pickedUp != null) {
                        packed = pickedUp;
                    } else if (withdrawalCandidate(open, touch)) {
                        // A packed chest is not a loose-gain candidate: its own takes are the packed stacks and the
                        // box, so the allocator never matches a loose gain to it.
                        PlayerActionScopeGains.Grant packing =
                                open.frame.isClicked(touch.key) ? quarkPackingGrant(open, touch) : null;
                        if (packing == null) {
                            vanished.add(new PlayerActionScopeGains.Vanished(touch, ownItem(touch.before),
                                    stacks(touch.contents)));
                        } else {
                            packed = packing;
                            packedStacks = quarkPackingStackGrants(open, touch);
                        }
                    }
                }
                case PLACE -> groups.add(List.of(row(open, touch, ActionKind.PLACED, location.get(),
                        planned.after(), afterEvidence(level, position, planned, now), null, now)));
                case SWAP -> groups.add(List.of(row(open, touch, ActionKind.PLACED, location.get(),
                        planned.after(), afterEvidence(level, position, planned, now),
                        "replaced " + BuiltInRegistries.BLOCK.getKey(touch.before.getBlock()), now)));
                case HARVEST -> {
                    List<TrailEntry> harvest = new ArrayList<>(2);
                    if (!touch.quarkBreakWritten) {
                        harvest.add(row(open, touch, ActionKind.BROKE, location.get(), touch.before, preimage,
                                "harvest", now));
                    }
                    if (!touch.quarkPlaceWritten) {
                        harvest.add(row(open, touch, ActionKind.PLACED, location.get(), planned.after(),
                                afterEvidence(level, position, planned, now), "harvest", now));
                    }
                    groups.add(harvest);
                }
                // p2gf-4 #5 (Q12), review-01 MINOR-4: a fluid source put into or taken out of a block is a place or
                // break row of the fluid source, carrying the block it is in.
                case FLUID_PLACE -> groups.add(List.of(fluidRow(open, touch, ActionKind.PLACED,
                        location.get(), planned.after(),
                        PlayerActionScopeRules.fluidHolder(touch.before, planned.after()), now)));
                case FLUID_BREAK -> groups.add(List.of(fluidRow(open, touch, ActionKind.BROKE,
                        location.get(), touch.before,
                        PlayerActionScopeRules.fluidHolder(touch.before, planned.after()), now)));
                // R2-3: one break row of the slab removed from the double slab, at that position, for him.
                case SLAB_HALF_BREAK -> groups.add(List.of(row(open, touch, ActionKind.BROKE, location.get(),
                        PlayerActionScopeRules.brokenSlab(touch.before, planned.after()), preimage, "half slab",
                        now)));
                default -> { }
            }
            if (open.quarkPlanting != null && level == frame.clickedLevel && groups.size() > groupsBefore
                    && (planned.outcome() == PlayerActionScopeRules.Outcome.PLACE
                            || planned.outcome() == PlayerActionScopeRules.Outcome.SWAP)
                    && open.quarkPlanting.committed(position, level::getBlockState)) quarkPlaces.add(position);
            if (rowPositions != null && groups.size() > groupsBefore) {
                for (TrailEntry row : groups.getLast()) rowPositions.put(row, position);
            }
        }
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> looseGains = packed != null
                && (open.handPickup != null || quarkReceiptStillHeld(open))
                ? PlayerActionScopeGains.reservePackedReceipt(gains, packed.sample()) : gains;
        if (open.handPickup != null) {
            vanished.replaceAll(block -> frame.isClicked(block.touch().key) ? new PlayerActionScopeGains.Vanished(
                    block.touch(), open.handPickup.kind(), block.contents()) : block);
        }
        List<ItemStack> fallen = vanished.isEmpty() ? List.of() : stillFallen(open);
        Set<InventoryItemIdentity> unexplained = vanished.isEmpty() ? Set.of()
                : PlayerActionScopeGains.unexplained(vanished, looseGains, fallen);
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> placed =
                placedGains(frame, plan, vanished, packed, looseGains, fallen);
        groups.addAll(withdrawals(open, vanished, placed, unexplained, packedStacks, packed, now));
        groups.addAll(directPickups(open, plan, vanished, placed, now));
        if (placed.equals(looseGains)) countLootNeverRead(vanished, placed);
        else UniversalContainerTracker.reportUnattributableAction(null, "items that one of several blocks gave");
        if (open.quarkPlanting != null) groups.add(quarkPlantingWithdrawal(open, quarkPlaces, now));
        if (open.infinityDrillBreak && open.ticket == null) {
            publishDrillBreak(groups);
            return clickedRow;
        }
        // GF-SCOPE-TICKET: a ticket's scopes share its stamp's row limit with its later places.
        int max = rowLimit(MAX_ROWS, open.ticket == null ? -1 : open.ticket.rowsLeft());
        Capped<TrailEntry> capped = capWhole(groups, max);
        if (capped.dropped() > 0) {
            ROWS_OVER_CAP.add(capped.dropped());
            warn("{} rows of one player action were over the {}-row limit and were not recorded (a harvest's"
                    + " break and place rows are kept or dropped together)", capped.dropped(), max);
        }
        if (capped.kept().isEmpty()) return clickedRow;
        if (open.ticket != null) {
            open.ticket.useTicketRows(capped.kept().size(), positions(capped.kept(), rowPositions));
        }
        RecordingGate.get().tryLogAll(capped.kept());
        return clickedRow;
    }

    /**
     * The scope already bounded its touches and proved the rows. Offer whole groups in order using the same
     * retained-byte budget as an explosion part. The regular writer counts every refused row; the scope holds
     * no retry backlog and presents the rest even if an earlier offer was refused or threw (the rows of a group that
     * could not be sized, or of an offer that threw, are counted with the oversized ones).
     */
    private static void publishDrillBreak(List<List<TrailEntry>> groups) {
        RecordingGate manager = RecordingGate.get();
        long maxBytes = ExplosionAuditSession.MAX_LISTED_RETAINED_BYTES;
        List<TrailEntry> batch = new ArrayList<>();
        long batchBytes = 0;
        int oversizedRows = 0;
        for (List<TrailEntry> group : groups) {
            if (group.isEmpty()) continue;
            long groupBytes = 0;
            boolean oversized = group.size() > MAX_ROWS;
            try {
                for (TrailEntry row : group) {
                    long rowBytes = EntryConverter.retainedBytes(EntryConverter.encode(row));
                    oversized |= rowBytes > ExplosionSplitLimits.MAX_ROW_RETAINED_BYTES;
                    groupBytes += rowBytes;
                }
            } catch (Throwable failure) {
                // Advisor MINOR-1: a group that cannot be sized is counted as dropped and the next group goes on.
                report("publishDrillBreak", failure);
                oversizedRows += group.size();
                continue;
            }
            if (oversized || groupBytes > maxBytes) {
                oversizedRows += group.size();
                continue;
            }
            if (batch.size() + group.size() > MAX_ROWS || batchBytes + groupBytes > maxBytes) {
                oversizedRows += offerDrillRows(manager, batch);
                batch.clear();
                batchBytes = 0;
            }
            batch.addAll(group);
            batchBytes += groupBytes;
        }
        if (!batch.isEmpty()) oversizedRows += offerDrillRows(manager, batch);
        if (oversizedRows > 0) {
            ROWS_OVER_CAP.add(oversizedRows);
            warn("{} Infinity Drill scope rows were not offered (too large for a whole-group offer, or a failure"
                    + " while publishing them)", oversizedRows);
        }
    }

    /** One whole-group offer; a throw is reported and the offer's rows returned to be counted, never retried. */
    private static int offerDrillRows(RecordingGate manager, List<TrailEntry> rows) {
        try {
            manager.tryLogAll(List.copyOf(rows));
            return 0;
        } catch (Throwable failure) {
            report("publishDrillBreak", failure);
            return rows.size();
        }
    }

    /** GF-SCOPE-TICKET: a scope's row cap, lowered to its ticket's rows left (negative: no ticket). */
    static int rowLimit(int scopeCap, int ticketRowsLeft) {
        return ticketRowsLeft < 0 ? scopeCap : Math.min(scopeCap, ticketRowsLeft);
    }

    /**
     * The touched position of each kept row ({@code at}: the touch key's position per row, by identity); a row with
     * none there (never for a ticket's block rows) falls back to its location's position.
     */
    static List<BlockPos> positions(List<TrailEntry> rows, Map<TrailEntry, BlockPos> at) {
        List<BlockPos> positions = new ArrayList<>(rows.size());
        for (TrailEntry row : rows) {
            BlockPos touched = at == null ? null : at.get(row);
            if (touched != null) {
                positions.add(touched);
            } else if (row.where() != null) {
                positions.add(row.where().position());
            }
        }
        return positions;
    }

    /** The rows a scope offers under the cap, and the rows dropped. */
    record Capped<T>(List<T> kept, int dropped) {
    }

    /**
     * Review-01 MINOR-9: keeps whole groups in order while they fit in {@code max} rows; the first group that does
     * not fit and every group after it are dropped and counted, so a harvest's break and place rows are both kept or
     * both dropped.
     */
    static <T> Capped<T> capWhole(List<List<T>> groups, int max) {
        List<T> kept = new ArrayList<>();
        int dropped = 0;
        boolean full = false;
        for (List<T> group : groups) {
            if (group.isEmpty()) continue;
            if (!full && kept.size() + group.size() <= max) {
                kept.addAll(group);
            } else {
                full = true;
                dropped += group.size();
            }
        }
        return new Capped<>(List.copyOf(kept), dropped);
    }

    /**
     * The block entity evidence of a row's state after: read from the level when that state is the position's state
     * at close; absent when it is only his part before a masked write (review-01 MAJOR-1; the frame refuses a part
     * that would need a block entity).
     */
    private static BlockEntityEvidence afterEvidence(Level level, BlockPos position,
                                                     PlayerActionScopeFrame.Planned planned, long now) {
        if (planned.partOnly()) return BlockEntityEvidence.absent();
        return after(level, position, planned.after(), now).blockEntityEvidence();
    }

    private static boolean alreadyWritten(Open open, PlayerActionScopeFrame.Touch touch) {
        Level level = (Level) touch.key.level();
        if (open.blockRowsWritten.contains(new AuditLocation(level.dimension().location(), touch.key.position()))) {
            return true;
        }
        return location(touch).map(open.blockRowsWritten::contains).orElse(false);
    }

    private static Optional<AuditLocation> location(PlayerActionScopeFrame.Touch touch) {
        return touch.locationFrame instanceof AuditBlockLocations.Frame frame ? frame.currentLocation()
                : Optional.empty();
    }

    private static BlockAuditPreimage after(Level level, BlockPos position, BlockState state, long now) {
        return BlockAuditPreimage.capture(now, level, position, state,
                RecordingGate.get().canAcceptAuditWrite());
    }

    private static TrailEntry row(Open open, PlayerActionScopeFrame.Touch touch, ActionKind action,
                                   AuditLocation location, BlockState state, BlockAuditPreimage metadata,
                                   String rowDetail, long now) {
        return row(open, touch, action, location, state, metadata.blockEntityEvidence(), rowDetail, now);
    }

    private static TrailEntry row(Open open, PlayerActionScopeFrame.Touch touch, ActionKind action,
                                   AuditLocation location, BlockState state, BlockEntityEvidence metadata,
                                   String rowDetail, long now) {
        StringBuilder detail = new StringBuilder(open.detail);
        if (touch.script != null) detail.append("; ").append(touch.script);
        if (rowDetail != null) detail.append("; ").append(rowDetail);
        ActorProvenance actor = ActorProvenance.forPlayerIdentity(open.playerId, open.playerName, false,
                causality(open.frame.kind), detail.toString()).orElseThrow();
        return ScopeBlockEvidenceNormalizer.committed(now, action, actor, location, state, metadata);
    }

    /**
     * How a scope's rows credit its player: a sneak take's break of the grave is his own (DIRECT, graves design r6,
     * 4.1); every other scope's block change is his immediate-secondary act.
     */
    static ActorProvenance.Causality causality(PlayerActionScopeRules.Kind kind) {
        return kind == PlayerActionScopeRules.Kind.GRAVE_SNEAK ? ActorProvenance.Causality.DIRECT
                : ActorProvenance.Causality.IMMEDIATE_SECONDARY;
    }

    /**
     * The fluid source a state holds, as its own block (water for a waterlogged block), with the holding block as
     * detail ("waterlogged" on the waterlogging path, "fluidlogged" for any other fluid, review-01 MINOR-4).
     */
    private static TrailEntry fluidRow(Open open, PlayerActionScopeFrame.Touch touch, ActionKind action,
                                        AuditLocation location, BlockState holder, String word, long now) {
        return row(open, touch, action, location, PlayerActionScopeRules.fluidSource(holder),
                BlockEntityEvidence.absent(),
                word + " " + BuiltInRegistries.BLOCK.getKey(holder.getBlock()), now);
    }

    private static boolean withdrawalCandidate(Open open, PlayerActionScopeFrame.Touch touch) {
        return withdrawalCandidate(open.frame.kind, open.frame.hadBreakSession(), open.inventoryBefore != null,
                touch.before);
    }

    /**
     * C11 (Q11): only in a use scope with no player break session, and never for a crop (its produce is a pickup).
     * Lead ruling 2 (review-01 risk 1): a crop is any state with an age or berries, so a cave-vine body (berries, no
     * age) is never a withdrawal.
     */
    static boolean withdrawalCandidate(PlayerActionScopeRules.Kind kind, boolean breakSession, boolean inventoryKnown,
                                       BlockState before) {
        return kind.isUse() && !breakSession && inventoryKnown && !PlayerActionScopeRules.crop(before);
    }

    private static Item ownItem(BlockState state) {
        Item item = state.getBlock().asItem();
        return item == null || item == Items.AIR ? null : item;
    }

    /**
     * One gap for a click in which a block went away with its loot never rolled and the player got more than the blocks
     * themselves and what is known to have been in them: whether the rest came from that block is unknown.
     */
    private static void countLootNeverRead(List<PlayerActionScopeGains.Vanished> vanished,
                                           Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains) {
        if (vanished.stream().noneMatch(block -> block.touch().contents == null)) return;
        if (!PlayerActionScopePickups.leftover(gains,
                PlayerActionScopeGains.allocateWhatTheBlocksWere(vanished, gains)).isEmpty()) {
            UniversalContainerTracker.reportUnattributableAction(null, "a block removed with its loot not rolled yet");
        }
    }

    /**
     * The gains that a line can place ({@link PlayerActionScopeGains#placed}), given every other block that went in the
     * click: one that became another block, and one whose row another part of EventTrail writes or nobody can.
     */
    private static Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> placedGains(
            PlayerActionScopeFrame frame, PlayerActionScopeFrame.Plan plan,
            List<PlayerActionScopeGains.Vanished> vanished, PlayerActionScopeGains.Grant packed,
            Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains, List<ItemStack> fallen) {
        if (vanished.isEmpty() || gains.isEmpty() || frame.touchCount() < 2) return gains;
        Set<PlayerActionScopeFrame.Touch> own = new HashSet<>();
        for (PlayerActionScopeGains.Vanished block : vanished) own.add(block.touch());
        if (packed != null) own.add(packed.touch());
        Set<PlayerActionScopeFrame.Touch> swaps = new HashSet<>();
        for (PlayerActionScopeFrame.Planned planned : plan.rows()) {
            if (planned.outcome() == PlayerActionScopeRules.Outcome.SWAP) swaps.add(planned.touch());
        }
        List<PlayerActionScopeGains.Vanished> swapped = new ArrayList<>();
        List<PlayerActionScopeGains.Vanished> others = new ArrayList<>();
        for (PlayerActionScopeFrame.Touch touch : frame.touches()) {
            if (own.contains(touch) || touch.minerSide || touch.before.isAir() || touch.before.getBlock()
                    == ((Level) touch.key.level()).getBlockState(touch.key.position()).getBlock()) continue;
            (swaps.contains(touch) ? swapped : others).add(new PlayerActionScopeGains.Vanished(
                    touch, ownItem(touch.before), stacks(touch.contents)));
        }
        return PlayerActionScopeGains.placed(vanished, swapped, others, gains, fallen);
    }

    private static List<ItemStack> stacks(List<?> contents) {
        List<ItemStack> stacks = new ArrayList<>();
        if (contents == null) return stacks;
        for (Object content : contents) if (content instanceof ItemStack stack) stacks.add(stack);
        return stacks;
    }

    private static boolean quarkPlantingRefuses(Open open, PlayerActionScopeFrame.Key key) {
        return open.quarkPlanting != null && key.level() == open.frame.clickedLevel
                && !quarkPlantingRowAllowed(open.quarkPlanting, key.position());
    }

    static boolean quarkPlantingRowAllowed(QuarkSeedPouchPlantingActions planting, BlockPos position) {
        return !planting.refuses(position);
    }

    private static List<TrailEntry> quarkPlantingWithdrawal(Open open, Set<BlockPos> placements, long now) {
        if (open.quarkPlanting == null || !withdrawalsEnabled() || open.player.level() != open.frame.clickedLevel) {
            return List.of();
        }
        var planting = open.quarkPlanting;
        var debit = planting.debit(open.player.getItemInHand(open.useOnHand),
                QuarkSeedPouchPlantingActions.Contents.read(planting.pouch()), open.player.level()::getBlockState,
                pos -> placements.contains(pos)
                        || open.frame.owns(new PlayerActionScopeFrame.Key(open.frame.clickedLevel, pos)));
        if (debit == null) return List.of();
        AuditLocation place = AuditBlockLocations.capture(open.player.level(), open.frame.clicked)
                .flatMap(AuditBlockLocations.Frame::currentLocation).orElse(null);
        if (place == null) return List.of();
        long sessionId = NEXT_SESSION.incrementAndGet();
        if (sessionId <= 0L) return List.of();
        return quarkPlantingWithdrawal(debit, now, sessionId, open.playerId, open.playerName,
                place.dimensionId(), place.position(), open.useOnHand,
                DisplayNameResolver.itemContainerLabel(planting.pouch()),
                RecordingGate.get().canAcceptAuditWrite());
    }

    static List<TrailEntry> quarkPlantingWithdrawal(QuarkSeedPouchPlantingActions.Debit debit, long now,
                                                     long sessionId, UUID playerId, String playerName,
                                                     ResourceLocation dimension, BlockPos clicked,
                                                     InteractionHand hand, String label,
                                                     boolean captureMetadata) {
        ContainerTarget target = ContainerTarget.block(dimension.toString(), clicked, label,
                BackingContextKind.ITEM_BOUND, "quark:seed-pouch:" + playerId + ":" + hand.name());
        InventoryTransactionEvidence evidence = new InventoryTransactionEvidence(now, playerId, playerName,
                false, sessionId, 1L, TransactionDirection.WITHDRAWAL, InventoryItemIdentity.of(debit.seed()),
                debit.count(), target, PROVIDER_ID, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                InventorySlotRole.STORAGE);
        return InventoryTransactionNormalizer.toAuditRecords(evidence, captureMetadata);
    }

    /** One group of rows per granted withdrawal (review-01 MINOR-9: the cap keeps or drops each grant whole). */
    private static List<List<TrailEntry>> withdrawals(Open open, List<PlayerActionScopeGains.Vanished> vanished,
                                                       Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains,
                                                       Set<InventoryItemIdentity> unexplained,
                                                       List<PlayerActionScopeGains.Grant> packedStacks,
                                                       PlayerActionScopeGains.Grant packed, long now) {
        if (packed == null && (vanished.isEmpty() || gains.isEmpty())) return List.of();
        if (!withdrawalsEnabled()) return List.of();
        List<PlayerActionScopeGains.Grant> grants = PlayerActionScopeGains.allocate(vanished, gains);
        if (RestockSwitch.installed() && filledUp(open, grants.stream().map(PlayerActionScopeGains.Grant::sample).toList())) {
            grants = List.of();
        }
        int countedInTheBag = grants.size();
        if (packed != null) {
            grants = new ArrayList<>(grants);
            grants.addAll(packedStacks);
            grants.add(packed);
        }
        if (grants.isEmpty()) return List.of();
        long sessionId = NEXT_SESSION.incrementAndGet();
        if (sessionId <= 0L) return List.of();
        List<List<TrailEntry>> rows = new ArrayList<>();
        for (int index = 0; index < grants.size(); index++) {
            PlayerActionScopeGains.Grant grant = grants.get(index);
            String provider = index < countedInTheBag && giftPossible(open, unexplained, grant.sample())
                    ? UnverifiedMoves.PROVIDER_ID : PROVIDER_ID;
            Optional<AuditLocation> found = location(grant.touch());
            if (found.isEmpty() || open.withdrawalsWritten.contains(found.get())
                    || !(grant.touch().preimage instanceof BlockAuditPreimage preimage)) continue;
            AuditLocation location = found.get();
            BlockPos position = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, position,
                    DisplayNameResolver.capturedStoreName(preimage.canonicalBlockState().storedText(),
                            preimage.blockEntityEvidence()),
                    BackingContextKind.WORLD_BLOCK,
                    dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ());
            InventoryTransactionEvidence evidence = new InventoryTransactionEvidence(now, open.playerId,
                    open.playerName, false, sessionId, 1L, TransactionDirection.WITHDRAWAL,
                    InventoryItemIdentity.of(grant.sample()), grant.count(), target, provider,
                    EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
            rows.add(List.copyOf(InventoryTransactionNormalizer.toAuditRecords(evidence,
                    RecordingGate.get().canAcceptAuditWrite())));
        }
        return rows;
    }

    /**
     * Whether a script's gift can be in this take or stand for it: the number that arrived and fell is not what the block
     * can have given, as when the block fell for want of room or its item keeps what lay inside; or a command ran in the
     * click; or in creative, where a mod may make no item. The take is then marked "not verified".
     */
    private static boolean giftPossible(Open open, Set<InventoryItemIdentity> unexplained, ItemStack taken) {
        return open.player.isCreative() || commandRan(open) || unexplained.contains(InventoryItemIdentity.of(taken));
    }

    /**
     * Whether the ME network may have given a part of {@code written}, items that only the inventory says came in. Then the
     * click writes no row of them, and one gap. The rows of its blocks stay.
     */
    private static boolean filledUp(Open open, List<ItemStack> written) {
        if (written.isEmpty() || open.useOnHand == null) return false;
        int hand = open.useOnHand == InteractionHand.OFF_HAND ? Inventory.SLOT_OFFHAND : open.player.getInventory().selected;
        if (!RestockSwitch.mayHaveFilled(open.player, open.inventoryBefore.get(hand),
                held -> written.stream().anyMatch(stack -> stack.is(held)))) return false;
        if (!open.restockGap) UniversalContainerTracker.reportUnattributableAction(null, "Items came in a click with Restock on");
        open.restockGap = true;
        return true;
    }

    /**
     * Whether the player put something into the one block that the click changed: the hand holds fewer items now, and
     * nothing else in the click shows where they went. A torch or an item frame that's set against the block leaves the
     * hand, too. Then a mod's swap of the block, which Quark does in the same click, is still not the player's.
     */
    private static boolean putIn(Open open, PlayerActionScopeFrame.Plan plan) {
        if (open.useOnHand == null || open.inventoryBefore == null || plan.rows().size() != 1
                || open.frame.madeSomethingElse()) return false;
        Inventory inventory = open.player.getInventory();
        int hand = open.useOnHand == InteractionHand.OFF_HAND ? Inventory.SLOT_OFFHAND : inventory.selected;
        return inventory.getItem(hand).getCount() < open.inventoryBefore.get(hand).getCount();
    }

    private static boolean commandRan(Open open) {
        return open.begunInCommand || CommandPresence.inCommand() || open.commandsBefore != commandsEntered();
    }

    private static long commandsEntered() {
        return CommandEntryCount.count() + CommandEntryCount.modCommands();
    }

    /** What lies on the ground now of all that fell in the click, or null when one of the items cannot be read. */
    private static List<ItemStack> stillFallen(Open open) {
        try {
            return open.fallen.stream().filter(item -> !item.isRemoved()).map(ItemEntity::getItem).toList();
        } catch (Throwable unreadable) {
            report("fallen items", unreadable);
            return null;
        }
    }

    private static boolean withdrawalsEnabled() {
        try {
            return ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static List<PlayerActionScopePickups.Target> targets(Open open, PlayerActionScopeFrame.Plan plan) {
        List<PlayerActionScopePickups.Target> targets = new ArrayList<>();
        Set<PlayerActionScopeFrame.Touch> placed = new HashSet<>();
        for (PlayerActionScopeFrame.Planned planned : plan.rows()) {
            switch (planned.outcome()) {
                case BREAK, SWAP, HARVEST -> {
                    try {
                        PlayerActionScopeFrame.Touch touch = planned.touch();
                        // Native harvest has a separate receipt boundary for its world remainder.
                        if (touch.quarkReset) continue;
                        Optional<AuditLocation> location = location(touch);
                        if (location.isEmpty() || !(touch.key.level() instanceof Level level)) continue;
                        targets.add(new PlayerActionScopePickups.Target(location.get(), PlayerActionScopePickups.dropKinds(
                                level, touch.key.position(), touch.before, planned.after(), open.player)));
                        placed.add(touch);
                    } catch (Throwable failure) {
                        report("pickup target", failure);
                    }
                }
                default -> { }
            }
        }
        // Every other block that was changed in the click can have given an item, too, also when it stands there again or
        // cannot be read now.
        for (PlayerActionScopeFrame.Touch touch : open.frame.touches()) {
            if (placed.contains(touch) || touch.before.isAir()) continue;
            Set<Item> kinds = Set.of();
            try {
                Level level = (Level) touch.key.level();
                BlockState now = level.getBlockState(touch.key.position());
                if (now != touch.before && !touch.quarkReset) {
                    kinds = PlayerActionScopePickups.dropKinds(level, touch.key.position(), touch.before, now, open.player);
                }
            } catch (Throwable failure) {
                report("pickup target", failure);
            }
            targets.add(new PlayerActionScopePickups.Target(null, kinds));
        }
        return targets;
    }

    private static List<List<TrailEntry>> directPickups(
            Open open, PlayerActionScopeFrame.Plan plan, List<PlayerActionScopeGains.Vanished> vanished,
            Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains, long now) {
        if (gains.isEmpty() || !open.frame.kind.isUse() || open.inventoryBefore == null || open.ticket != null
                || open.frame.hadBreakSession() || open.itemRows || !open.withdrawalsWritten.isEmpty()
                || open.directStore != null || open.entityStore != null || open.flowerPot != null
                || open.servings != null && open.servings.served() || open.frame.foreignWrites() != 0
                || open.frame.ticketWorkWrites() != 0 || open.frame.ticketWorkSeen()
                || open.frame.touchesNotChecked() != 0 || open.takenNotKept != 0 || !pickupsEnabled()) {
            return List.of();
        }
        Optional<ActorProvenance> actor = ActorProvenance.forPlayerIdentity(
                open.playerId, open.playerName, false, ActorProvenance.Causality.DIRECT, null);
        if (actor.isEmpty()) return List.of();
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> left = PlayerActionScopePickups.leftover(
                gains, PlayerActionScopeGains.allocate(vanished, gains));
        if (left.isEmpty()) return List.of();
        List<PlayerActionScopePickups.Credit> credits = PlayerActionScopePickups.allocate(
                open.taken, left, () -> plan == null ? List.of() : targets(open, plan),
                () -> UniversalContainerTracker.reportUnattributableAction(null, "a pick-up that one of several blocks gave"));
        if (RestockSwitch.installed()
                && filledUp(open, credits.stream().map(PlayerActionScopePickups.Credit::sample).toList())) return List.of();
        if ((commandRan(open) || open.frame.kind == PlayerActionScopeRules.Kind.USE_ON && !quarkPackingWithoutCommand(open))
                && credits.stream().anyMatch(PlayerActionScopePickups.Credit::fromBlock)) {
            // Only the inventory says how much of a block's drops reached it, and the command may have given some.
            credits = credits.stream().filter(credit -> !credit.fromBlock()).toList();
            UniversalContainerTracker.reportUnattributableAction(null, "Block drops into the inventory during command");
        }
        // The takes hold all that lay inside the blocks: more of it did not come from there, and is no pickup from there.
        Predicate<PlayerActionScopePickups.Credit> surplus = credit -> credit.fromBlock()
                && PlayerActionScopeGains.layInside(vanished, credit.sample());
        if (credits.stream().anyMatch(surplus)) {
            credits = credits.stream().filter(surplus.negate()).toList();
            // A block whose loot was not rolled yet has its own gap for this click.
            if (vanished.stream().noneMatch(block -> block.touch().contents == null)) {
                UniversalContainerTracker.reportUnattributableAction(null, "more than lay inside a block");
            }
        }
        List<List<TrailEntry>> groups = new ArrayList<>();
        for (PlayerActionScopePickups.Credit credit : credits) {
            groups.add(PlayerActionScopePickups.rows(credit, actor.get(), now,
                    RecordingGate.get().canAcceptAuditWrite()));
        }
        return groups;
    }

    private static boolean pickupsEnabled() {
        try {
            return EventTrailConfig.RECORD_PICKUPS.get();
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static void offerTakenAlone(Open open) {
        if (open.inventoryBefore == null) return;
        Map<InventoryItemIdentity, PlayerActionScopeGains.Gain> gains =
                PlayerActionScopeGains.gains(open.inventoryBefore, inventory(open.player));
        List<List<TrailEntry>> groups = directPickups(open, null, List.of(), gains, System.currentTimeMillis());
        if (groups.isEmpty()) return;
        Capped<TrailEntry> capped = capWhole(groups, MAX_ROWS);
        if (capped.dropped() > 0) {
            ROWS_OVER_CAP.add(capped.dropped());
            warn("{} rows of one player action were over the {}-row limit and were not recorded (a harvest's"
                    + " break and place rows are kept or dropped together)", capped.dropped(), MAX_ROWS);
        }
        if (capped.kept().isEmpty()) return;
        if (!RecordingGate.get().admitCapture()) return;
        RecordingGate.get().tryLogAll(capped.kept());
    }

    // ----- counters -------------------------------------------------------------------------------------------------

    /** R2-1: right-click harvests refused by a guard (no row), since this process started. */
    public static long rightClickHarvestsRefused() {
        return RIGHT_CLICK_HARVESTS_REFUSED.sum();
    }

    /** Rows over the per-scope cap, since this process started. */
    public static long rowsOverCap() {
        return ROWS_OVER_CAP.sum();
    }

    /**
     * Block changes and drops never recorded because they could not be checked or proven his, since this process
     * started: over the per-scope bounds; another player's nested action (review-01 MINOR-8); masked work mixed with
     * his own or an unproven conversion (review-01 MAJOR-1, MAJOR-2); and every scope failure (review-01 MINOR-2).
     */
    public static long changesNotChecked() {
        return NOT_CHECKED.sum();
    }

    /** Rows withheld because the position's location could not be proven at close, since this process started. */
    public static long locationsWithheld() {
        return LOCATION_WITHHELD.sum();
    }

    private static void warn(String message, Object... arguments) {
        WARNINGS.acquire().ifPresent(ignored -> LOGGER.warn("[EVENTTRAIL_SCOPE] " + message, arguments));
    }

    /**
     * Review-01 MINOR-2: every failure is counted (never silent) and logged under its own rate gate, so a burst of
     * warnings cannot hide it; the report itself never throws into the game.
     */
    private static void report(String site, Throwable failure) {
        try {
            NOT_CHECKED.increment();
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_SCOPE] Player-action scope {} failed ({}); counted, not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // The count above runs first; a logging failure must not reach the game.
        }
    }
}
