package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.core.RecordingSnapshot;
import io.github.betapetey.eventtrail.events.block.BlockEntityEvidence;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.BlockAuditPreimage;
import io.github.betapetey.eventtrail.events.evidence.ScopeBlockEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Q514: the shared later-tick placement entry. A mod that sets blocks on later server ticks for the player whose own
 * placement started them (a multiblock builder) takes a {@link Stamp} inside that player's open placement boundary
 * ({@link NeoForgePlacementAuditBridge}), and later hands each block it set to {@link #place}, which writes one place
 * row credited to the stamped player as an immediate-secondary actor (the later tick is his placement's work, never
 * his direct act).
 *
 * <p>Fail closed: a stamp proves nothing until the boundary it was taken in published a place row at its origin
 * (a cancelled, failed or aborted place confirms nothing); a later place writes no row on any doubt (another server
 * run or recording generation, another dimension, the stamped player offline or no longer the same player object
 * (a log-out ends the stamp for good, even if the player logs back in; so does a respawn), far from the origin, the
 * origin itself or a position the stamp already wrote, inside a placement boundary or a player-action
 * scope that owns the call, under a command or an explosion, a state the world does not hold, EventTrail not ready,
 * the stamp's row limit, no proven location). It writes place rows only, through the existing scope writer
 * ({@link ScopeBlockEvidenceNormalizer}): never a removal row, no new row kind. The stamp holds immutable identity,
 * a weak reference to the stamped player (it keeps nothing alive) and the positions it wrote (at most its row
 * limit); how long a caller keeps it (the block entity, chunk unload, logout) is the caller's rule.</p>
 *
 * <p>GF-SCOPE-TICKET (Owner Q522): a confirmed stamp is also the ticket of its dimension and origin
 * ({@link ScopeTickets}); the mod's own later-tick work at that origin may open a TICKET scope with it
 * ({@link PlayerActionScopes#openTicket}), whose observer writes that work's place and break rows. Take the stamp after
 * the mod's block is set at the origin: the ticket ends when the origin's block is no longer the one stamped.
 * Adapter contract: Direct, immediate completion only; never a machine's list, queue or timer. A ticket lives
 * {@link ScopeTickets#MAX_TICKET_TICKS} game ticks after its stamp, and a FakePlayer (or any player object other than
 * the one stamped) acting inside it names no player for a break through the game's break call, a place the game
 * announces as its place event, or any other nested scope open it reaches.</p>
 *
 * <p>Advisor M2: a stamp credits, through a ticket scope or through {@link #place}, only while it is the current
 * ticket of its key, unexpired, and its origin unchanged: the same block, and the very block entity object stamped
 * (held weakly) or, when none was stamped, still none. So, for an origin with a block entity, a replacement of the
 * origin by any route (a creative place the caller refused, another writer's place, a boundary's 17th stamp, an
 * unrecorded FakePlayer place) ends the ticket at its next use, and a place published by the placement boundary at a
 * position ends the ticket there before any stamp is issued ({@link #confirm}).</p>
 *
 * <p>Adapter contract for an origin block with no block entity (Advisor re-check C1): identity cannot be checked, so
 * the adapter keys the stamp to the object that queued the work (its queue entry or the mod's own task object), never
 * to the position, and calls {@link PlayerActionScopes#endTicket} when that object is removed or replaced. The adapter
 * also calls {@link PlayerActionScopes#endTicket} when the origin block itself is removed by any route, from the
 * block's own removal hook. It never carries a stamp into work whose queue can outlive the block, such as vanilla
 * scheduled block ticks (kept per position and block type, a pending one runs on whatever block of that type is there
 * when it fires). The replacement is unseen through any place the placement boundary did not publish: unrecorded, or
 * recorded by a player action, a ticket scope or {@link #place}.</p>
 *
 * <p>FC-1 (Owner FC-1 (a), FU-220): a cart a real player pulls on foot may queue one later block set inside their pulled
 * scope ({@link PlayerActionScopes#openPulled}); the adapter takes a {@link PulledPermit} there
 * ({@link #permitPulled}), tied to the queued object, and runs the mod's own set through {@link #setPermitted}, which
 * writes one place row for that player only if the permit is unused, within {@link #PERMIT_TICKS} game ticks, the same
 * cart is alive, the same player object is online and listed, the level, position and block state are the permit's,
 * and the spot is air just before the set. No permit, or any doubt: no row. A permit is not a ticket: it opens no
 * scope, writes place rows only, and never touches the harvest rule.</p>
 */
public final class LaterTickPlacements {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    private static final LongAdder REFUSED = new LongAdder();

    /** The bridge records a creative player's own place; a caller may refuse creative at the stamp. */
    public static final boolean ADMIT_CREATIVE_BY_DEFAULT = true;
    /** At most this many stamps per placement boundary; more are refused. */
    static final int MAX_STAMPS_PER_BOUNDARY = 16;
    /** At most this many later place rows per stamp (one action's row cap); more are refused and counted. */
    static final int MAX_ROWS_PER_STAMP = PlayerActionScopes.MAX_ROWS;
    /** A later place more than this many blocks from the stamp's origin on any axis is refused. */
    static final int MAX_REACH = 16;
    static final String DETAIL_PREFIX = "later tick of ";

    private LaterTickPlacements() {
    }

    /** Proof, taken inside a player's own open placement boundary, that a later tick's blocks are his placement's. */
    public static final class Stamp {
        private final ActorProvenance actor;
        /** The very player object the stamp was taken for; weak, so a logged-out player is never kept alive. */
        private final Reference<ServerPlayer> player;
        private final ResourceLocation dimensionId;
        private final BlockPos origin;
        /** GF-SCOPE-TICKET: the origin's block when the stamp was taken (a ticket ends when it changes). */
        private final ResourceLocation originBlock;
        /** GF-SCOPE-TICKET: the level's game time when the stamp was taken (a ticket expires after it). */
        private final long gameTime;
        /**
         * Advisor M2: the origin's block entity object when the stamp was taken, held weakly; null when the origin had
         * none. The ticket's origin is unchanged only while that very object is still there.
         */
        private final Reference<BlockEntity> originEntity;
        private final UUID serverRunId;
        private final long generation;
        /** The origin (its own place row is the boundary's) and every position a row was reserved for. */
        private final Set<BlockPos> written = new HashSet<>();
        private int rows;
        private volatile boolean confirmed;

        /** A stamp of an origin with no block entity. */
        Stamp(ActorProvenance actor, Reference<ServerPlayer> player, ResourceLocation dimensionId, BlockPos origin,
              ResourceLocation originBlock, long gameTime, UUID serverRunId, long generation) {
            this(actor, player, dimensionId, origin, originBlock, null, gameTime, serverRunId, generation);
        }

        Stamp(ActorProvenance actor, Reference<ServerPlayer> player, ResourceLocation dimensionId, BlockPos origin,
              ResourceLocation originBlock, Reference<BlockEntity> originEntity, long gameTime, UUID serverRunId,
              long generation) {
            this.actor = Objects.requireNonNull(actor, "actor");
            if (actor.actorKind() != ActorProvenance.ActorKind.PLAYER
                    || actor.causality() != ActorProvenance.Causality.IMMEDIATE_SECONDARY) {
                throw new IllegalArgumentException("a stamp credits a human as an immediate-secondary actor");
            }
            this.player = Objects.requireNonNull(player, "player");
            this.dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
            this.origin = Objects.requireNonNull(origin, "origin").immutable();
            this.originBlock = Objects.requireNonNull(originBlock, "originBlock");
            this.originEntity = originEntity;
            this.gameTime = gameTime;
            this.serverRunId = Objects.requireNonNull(serverRunId, "serverRunId");
            this.generation = generation;
            written.add(this.origin);
        }

        /** Whether the boundary it was taken in published a place row at its origin. */
        public boolean confirmed() {
            return confirmed;
        }

        ActorProvenance actor() {
            return actor;
        }

        UUID playerId() {
            return actor.playerId();
        }

        Reference<ServerPlayer> player() {
            return player;
        }

        ResourceLocation dimensionId() {
            return dimensionId;
        }

        BlockPos origin() {
            return origin;
        }

        ResourceLocation originBlock() {
            return originBlock;
        }

        long gameTime() {
            return gameTime;
        }

        /** Advisor M2: the stamped origin block entity (weak), or null when the origin had none. */
        Reference<BlockEntity> originEntity() {
            return originEntity;
        }

        /** GF-SCOPE-TICKET: rows left of the stamp's limit, shared by its later places and its ticket scopes. */
        synchronized int rowsLeft() {
            return Math.max(0, MAX_ROWS_PER_STAMP - rows);
        }

        /**
         * GF-SCOPE-TICKET: a ticket scope of this stamp offered {@code count} rows at {@code positions}: they use the
         * limit, and a later place at any of those positions is refused as a repeat (never a second row).
         */
        synchronized void useTicketRows(int count, List<BlockPos> positions) {
            if (count <= 0) return;
            rows = Math.min(MAX_ROWS_PER_STAMP, rows + count);
            if (positions == null) return;
            for (BlockPos position : positions) {
                if (position != null && written.size() <= MAX_ROWS_PER_STAMP) written.add(position.immutable());
            }
        }

        boolean sameRecording(UUID runId, long currentGeneration) {
            return serverRunId.equals(runId) && generation == currentGeneration;
        }

        boolean sameDimension(ResourceLocation dimension) {
            return dimensionId.equals(dimension);
        }

        boolean reaches(BlockPos position) {
            return position != null
                    && Math.abs(position.getX() - origin.getX()) <= MAX_REACH
                    && Math.abs(position.getY() - origin.getY()) <= MAX_REACH
                    && Math.abs(position.getZ() - origin.getZ()) <= MAX_REACH;
        }

        /** Whether {@code position} is the origin or already had a row reserved under this stamp (null: yes). */
        synchronized boolean alreadyWritten(BlockPos position) {
            return position == null || written.contains(position);
        }

        /**
         * Takes one row of the stamp's limit for {@code position} and records the position; false once the limit is
         * used, or for the origin or a position already recorded (a refused publish still uses its row and position).
         */
        synchronized boolean reserveRow(BlockPos position) {
            if (position == null) return false;
            int used = rows;
            if (used >= MAX_ROWS_PER_STAMP) return false;
            if (!written.add(position.immutable())) return false;
            rows = used + 1;
            return true;
        }
    }

    /**
     * D3 (Owner 2:17 PM 11-29): the stamp of a fixed sequence a player's own action set off
     * ({@link PlayerActionScopes#startSequence}). It is confirmed by that action itself (the action's own scope found
     * the player), not by a published place, and it is held only by {@link SequenceTickets}: it is never issued into
     * {@link ScopeTickets}, so it is never a current ticket, {@link #place} refuses it and
     * {@link PlayerActionScopes#openTicket} refuses it. No adapter ever holds it.
     */
    static Stamp sequenceStamp(ActorProvenance actor, Reference<ServerPlayer> player, ResourceLocation dimensionId,
                               BlockPos origin, ResourceLocation originBlock, long gameTime, UUID serverRunId,
                               long generation) {
        Stamp stamp = new Stamp(actor, player, dimensionId, origin, originBlock, gameTime, serverRunId, generation);
        stamp.confirmed = true;
        return stamp;
    }

    /** Why {@link #stamp} took no stamp, in guard order. */
    enum StampRefusal {
        NONE, NOT_SERVER_THREAD, NO_BOUNDARY, NOT_BOUNDARY_PLAYER, NOT_BOUNDARY_LEVEL, NOT_ADMITTED, CREATIVE, FULL
    }

    /** Why {@link #place} wrote no row, in guard order. */
    enum PlaceRefusal {
        NONE, NOT_CONFIRMED, NOT_SERVER_THREAD, OTHER_RECORDING, OTHER_DIMENSION, NOT_CURRENT, EXPIRED, OFFLINE,
        ORIGIN_CHANGED, OUT_OF_REACH, REPEAT, OWNED_BY_CALL, MASKED, NOT_PLACED, NOT_READY, OVER_CAP
    }

    /** {@link #stamp(Entity, Level, BlockPos, boolean)} with the bridge's own creative rule. */
    public static Optional<Stamp> stamp(Entity placer, Level level, BlockPos origin) {
        return stamp(placer, level, origin, ADMIT_CREATIVE_BY_DEFAULT);
    }

    /**
     * Takes a stamp for {@code placer} at {@code origin}, only inside the placer's own open placement boundary on the
     * server thread, in its level, for an admitted (listed, non-FakePlayer) player; {@code admitCreative} false
     * refuses a creative player. The stamp is confirmed when that boundary publishes a place row at {@code origin}.
     * Never throws; empty on any doubt.
     */
    public static Optional<Stamp> stamp(Entity placer, Level level, BlockPos origin, boolean admitCreative) {
        try {
            if (!(placer instanceof ServerPlayer player) || !(level instanceof ServerLevel serverLevel)
                    || origin == null || serverLevel.getServer() == null) return refuse(Optional.empty());
            StampRefusal refusal = stampDecision(
                    () -> serverLevel.getServer().isSameThread(),
                    () -> NeoForgePlacementAuditBridge.boundaryPlayer() != null,
                    () -> NeoForgePlacementAuditBridge.boundaryPlayer() == player,
                    () -> NeoForgePlacementAuditBridge.boundaryLevel() == serverLevel && player.level() == serverLevel,
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player),
                    player::isCreative,
                    admitCreative,
                    NeoForgePlacementAuditBridge::stampRoom);
            if (refusal != StampRefusal.NONE) return refuse(Optional.empty());
            // GF-SCOPE-TICKET, a new request: a new stamp at this position ends the old ticket there at once.
            ScopeTickets.newRequest(serverLevel.dimension().location(), origin);
            ResourceLocation originBlock = BuiltInRegistries.BLOCK.getKey(serverLevel.getBlockState(origin).getBlock());
            // Advisor M2: the origin's block entity object, held weakly; the ticket's origin is unchanged only while it
            // is still there.
            BlockEntity originEntity = serverLevel.getBlockEntity(origin);
            String detail = DETAIL_PREFIX + originBlock;
            Optional<ActorProvenance> actor = NeoForgePlayerProvenance.capture(player,
                    ActorProvenance.Causality.IMMEDIATE_SECONDARY, detail);
            if (actor.isEmpty()) return refuse(Optional.empty());
            RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
            Stamp stamp = new Stamp(actor.get(), new WeakReference<>(player), serverLevel.dimension().location(),
                    origin, originBlock, originEntity == null ? null : new WeakReference<>(originEntity),
                    serverLevel.getGameTime(), recording.serverRunId(), recording.generation());
            return NeoForgePlacementAuditBridge.addStamp(stamp) ? Optional.of(stamp) : refuse(Optional.empty());
        } catch (Throwable failure) {
            report("stamp", failure);
            return Optional.empty();
        }
    }

    /**
     * The stamp guards, in order, each asked only when the ones before it passed (the admission check counts its
     * refusals, so it is asked after the boundary checks).
     */
    static StampRefusal stampDecision(BooleanSupplier sameThread, BooleanSupplier boundaryOpen,
                                      BooleanSupplier boundaryPlayer, BooleanSupplier boundaryLevel,
                                      BooleanSupplier admitted, BooleanSupplier creative, boolean admitCreative,
                                      BooleanSupplier room) {
        if (!sameThread.getAsBoolean()) return StampRefusal.NOT_SERVER_THREAD;
        if (!boundaryOpen.getAsBoolean()) return StampRefusal.NO_BOUNDARY;
        if (!boundaryPlayer.getAsBoolean()) return StampRefusal.NOT_BOUNDARY_PLAYER;
        if (!boundaryLevel.getAsBoolean()) return StampRefusal.NOT_BOUNDARY_LEVEL;
        if (!admitted.getAsBoolean()) return StampRefusal.NOT_ADMITTED;
        if (!admitCreative && creative.getAsBoolean()) return StampRefusal.CREATIVE;
        if (!room.getAsBoolean()) return StampRefusal.FULL;
        return StampRefusal.NONE;
    }

    /**
     * Called by the bridge once its place is published: confirms each stamp whose origin is one of the positions of
     * the published group, and makes it the GF-SCOPE-TICKET of its dimension and origin (replacing an older one). An
     * unpublished place passes no positions and confirms nothing. {@code now} is the boundary level's game time: a
     * full ticket registry first ends the tickets that can never open again. A failure to issue leaves no ticket.
     *
     * <p>Advisor M2: first, every ticket at a published position of {@code dimension} ends, whether or not a stamp
     * of this place passes (a recorded place there means the origin was replaced: a creative place the caller
     * refused, a boundary's 17th stamp). Only then are this place's own confirmed stamps issued.</p>
     */
    static void confirm(List<Stamp> stamps, Set<BlockPos> published, ResourceLocation dimension, long now) {
        if (published == null || published.isEmpty()) return;
        for (BlockPos position : published) {
            try {
                ScopeTickets.newRequest(dimension, position);
            } catch (Throwable failure) {
                report("ticket", failure);
            }
        }
        if (stamps == null) return;
        for (Stamp stamp : stamps) {
            if (stamp != null && published.contains(stamp.origin)) {
                stamp.confirmed = true;
                try {
                    ScopeTickets.issue(stamp, now);
                } catch (Throwable failure) {
                    report("ticket", failure);
                }
            }
        }
    }

    /**
     * Writes one place row for the block {@code placed} a later tick set at {@code position}, credited to the
     * stamp's player as an immediate-secondary actor. Call it after the mod's own set succeeded. Never throws.
     *
     * @return whether the row was published and accepted
     */
    public static boolean place(Stamp stamp, Level level, BlockPos position, BlockState placed) {
        try {
            if (stamp == null || !(level instanceof ServerLevel serverLevel) || serverLevel.getServer() == null
                    || position == null) return refuse(false);
            PlaceRefusal refusal = placeDecision(
                    stamp::confirmed,
                    () -> serverLevel.getServer().isSameThread(),
                    () -> {
                        RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
                        return stamp.sameRecording(recording.serverRunId(), recording.generation());
                    },
                    () -> stamp.sameDimension(serverLevel.dimension().location()),
                    () -> ScopeTickets.current(stamp),
                    () -> ScopeTickets.unexpired(stamp.gameTime, serverLevel.getGameTime()),
                    () -> {
                        PlayerList players = serverLevel.getServer().getPlayerList();
                        return players != null && stillOnline(stamp.player, ServerPlayer::isRemoved,
                                () -> players.getPlayer(stamp.actor.playerId()));
                    },
                    () -> PlayerActionScopes.originUnchanged(() -> serverLevel.isLoaded(stamp.origin),
                            () -> serverLevel.getBlockState(stamp.origin), stamp.originBlock,
                            () -> PlayerActionScopes.sameOriginEntity(stamp.originEntity,
                                    serverLevel.getBlockEntity(stamp.origin), BlockEntity::isRemoved)),
                    () -> stamp.reaches(position),
                    () -> !stamp.alreadyWritten(position),
                    () -> !NeoForgePlacementAuditBridge.capturing() && !PlayerActionScopes.scopeOpenOnThread(),
                    () -> !CommandCreditGuard.active() && !ExplosionRemovalAudit.removingBlocksNow(serverLevel),
                    () -> placed != null && !placed.isAir() && serverLevel.getBlockState(position) == placed,
                    () -> EventTrailManager.getInstance().admitCapture(),
                    () -> stamp.reserveRow(position));
            // Advisor M2: a refusal that can never pass again ends the ticket (as the ticket open does).
            if (endsTicket(refusal)) ScopeTickets.end(stamp);
            if (refusal != PlaceRefusal.NONE) return refuse(false);
            Optional<AuditLocation> location = AuditBlockLocations.capture(serverLevel, position)
                    .flatMap(AuditBlockLocations.Frame::currentLocation);
            if (location.isEmpty()) return refuse(false);
            long now = System.currentTimeMillis();
            BlockEntityEvidence metadata = BlockAuditPreimage.capture(now, serverLevel, position, placed,
                    EventTrailManager.getInstance().canAcceptAuditWrite()).blockEntityEvidence();
            AuditRecord row = row(stamp, location.get(), placed, metadata, now);
            return EventTrailManager.getInstance().tryLogAll(List.of(row)) || refuse(false);
        } catch (Throwable failure) {
            report("place", failure);
            return false;
        }
    }

    /** Advisor M2: the place refusals after which the stamp can never credit again; its ticket ends at once. */
    static boolean endsTicket(PlaceRefusal refusal) {
        return refusal == PlaceRefusal.OTHER_RECORDING || refusal == PlaceRefusal.EXPIRED
                || refusal == PlaceRefusal.OFFLINE || refusal == PlaceRefusal.ORIGIN_CHANGED;
    }

    /**
     * The later-place guards, in order, each asked only when the ones before it passed: a confirmed stamp, the server
     * thread, the stamp's own server run and recording generation, its dimension, the current ticket of its key and
     * not expired (Advisor M2), the stamped player online (the GF-SCOPE-TICKET rule: a ticket ends when its actor goes
     * offline; see {@link #stillOnline}), the origin unchanged (Advisor M2: the stamped block and block entity object),
     * its reach, not the origin and not a position the stamp already wrote, no placement boundary or player-action
     * scope owning this call, no command or explosion mask, the world holding the placed non-air state, EventTrail
     * ready (counted when not), and the stamp's row limit (taken last, so a refusal uses none of it; it also records
     * the position).
     */
    static PlaceRefusal placeDecision(BooleanSupplier confirmed, BooleanSupplier sameThread,
                                      BooleanSupplier sameRecording, BooleanSupplier sameDimension,
                                      BooleanSupplier current, BooleanSupplier unexpired, BooleanSupplier online,
                                      BooleanSupplier originUnchanged, BooleanSupplier reaches,
                                      BooleanSupplier notWritten, BooleanSupplier notOwned, BooleanSupplier notMasked,
                                      BooleanSupplier placed, BooleanSupplier ready, BooleanSupplier room) {
        if (!confirmed.getAsBoolean()) return PlaceRefusal.NOT_CONFIRMED;
        if (!sameThread.getAsBoolean()) return PlaceRefusal.NOT_SERVER_THREAD;
        if (!sameRecording.getAsBoolean()) return PlaceRefusal.OTHER_RECORDING;
        if (!sameDimension.getAsBoolean()) return PlaceRefusal.OTHER_DIMENSION;
        if (!current.getAsBoolean()) return PlaceRefusal.NOT_CURRENT;
        if (!unexpired.getAsBoolean()) return PlaceRefusal.EXPIRED;
        if (!online.getAsBoolean()) return PlaceRefusal.OFFLINE;
        if (!originUnchanged.getAsBoolean()) return PlaceRefusal.ORIGIN_CHANGED;
        if (!reaches.getAsBoolean()) return PlaceRefusal.OUT_OF_REACH;
        if (!notWritten.getAsBoolean()) return PlaceRefusal.REPEAT;
        if (!notOwned.getAsBoolean()) return PlaceRefusal.OWNED_BY_CALL;
        if (!notMasked.getAsBoolean()) return PlaceRefusal.MASKED;
        if (!placed.getAsBoolean()) return PlaceRefusal.NOT_PLACED;
        if (!ready.getAsBoolean()) return PlaceRefusal.NOT_READY;
        if (!room.getAsBoolean()) return PlaceRefusal.OVER_CAP;
        return PlaceRefusal.NONE;
    }

    /**
     * The OFFLINE guard: the very player object the stamp was taken for is still referenced, not removed, and still
     * the server's current player for its UUID. A log-out ends the stamp for good: logging back in (or a respawn)
     * gives the UUID a new player object, which never matches, so the rest of a build gets no rows.
     */
    static <P> boolean stillOnline(Reference<P> stamped, Predicate<P> removed, Supplier<P> current) {
        P player = stamped == null ? null : stamped.get();
        return player != null && !removed.test(player) && current.get() == player;
    }

    /** The one place row: the existing scope writer's canonical block payload, the stamp's actor and detail. */
    static AuditRecord row(Stamp stamp, AuditLocation location, BlockState placed, BlockEntityEvidence metadata,
                           long now) {
        return ScopeBlockEvidenceNormalizer.committed(now, AuditAction.BLOCK_PLACE, stamp.actor, location, placed,
                metadata);
    }

    // ----- FC-1: the pulled-cart sow permit (Owner FC-1 (a), FU-220) ---------------------------------------------------

    /** FC-1: a permit ends this many game ticks after it was issued ("about 20 ticks"; the seeder sows 16 later). */
    static final long PERMIT_TICKS = 20L;
    /** FC-1: at most this many live permits; more are refused and counted. */
    static final int MAX_PERMITS = 256;
    /** The server's one permit registry. */
    private static final PermitRegistry PERMITS = new PermitRegistry(MAX_PERMITS);
    /** FC-1: at most one warning a minute when the registry is full. */
    private static final RateLimitedDiagnosticGate PERMITS_FULL = new RateLimitedDiagnosticGate(60_000);

    /**
     * FC-1 (Owner FC-1 (a), 10:08 PM 11-28: "the short permit tied to that one queued seed, with your conditions
     * (within about 20 ticks, same cart, same player still online, spot still empty, same crop)"). Proof, taken inside
     * a real player's own pulled-cart scope ({@link PlayerActionScopes#openPulled}) when the cart queued one later
     * block set (farm_and_charm's seeder queues a {@code PendingSow}), that this one set is that player's pull. It is
     * tied to the queued object (identity, held weakly), never to the position; it allows one place row, of exactly
     * its block state at exactly its position in exactly its level, and is used up at the first set that asks for it,
     * whatever that set's answer. It holds immutable identity and weak references only (the player, the cart, the
     * queued object, the level): it keeps nothing alive.
     */
    public static final class PulledPermit {
        private final ActorProvenance actor;
        private final Reference<ServerPlayer> player;
        private final Reference<Entity> cart;
        private final Reference<Object> queued;
        private final Reference<Object> level;
        private final BlockPos position;
        private final BlockState state;
        private final long gameTime;
        private final UUID serverRunId;
        private final long generation;

        PulledPermit(ActorProvenance actor, Reference<ServerPlayer> player, Reference<Entity> cart,
                     Reference<Object> queued, Reference<Object> level, BlockPos position, BlockState state,
                     long gameTime, UUID serverRunId, long generation) {
            this.actor = Objects.requireNonNull(actor, "actor");
            if (actor.actorKind() != ActorProvenance.ActorKind.PLAYER
                    || actor.causality() != ActorProvenance.Causality.IMMEDIATE_SECONDARY) {
                throw new IllegalArgumentException("a permit credits a human as an immediate-secondary actor");
            }
            this.player = Objects.requireNonNull(player, "player");
            this.cart = Objects.requireNonNull(cart, "cart");
            this.queued = Objects.requireNonNull(queued, "queued");
            this.level = Objects.requireNonNull(level, "level");
            this.position = Objects.requireNonNull(position, "position").immutable();
            this.state = Objects.requireNonNull(state, "state");
            if (state.isAir()) throw new IllegalArgumentException("a permit never places air");
            this.gameTime = gameTime;
            this.serverRunId = Objects.requireNonNull(serverRunId, "serverRunId");
            this.generation = generation;
        }

        ActorProvenance actor() {
            return actor;
        }

        Reference<ServerPlayer> player() {
            return player;
        }

        Reference<Entity> cart() {
            return cart;
        }

        BlockPos position() {
            return position;
        }

        BlockState state() {
            return state;
        }

        long gameTime() {
            return gameTime;
        }

        /** Whether this permit is tied to this very queued object (identity; a cleared reference ties to nothing). */
        boolean tiedTo(Object candidate) {
            Object tied = queued.get();
            return tied != null && tied == candidate;
        }

        /** Whether the permit's level is this very level object. */
        boolean inLevel(Object candidate) {
            Object issued = level.get();
            return issued != null && issued == candidate;
        }

        boolean sameRecording(UUID runId, long currentGeneration) {
            return serverRunId.equals(runId) && generation == currentGeneration;
        }
    }

    /**
     * FC-1: the live permits, by the identity of their queued objects (an instance, so tests use their own). Single
     * use: {@link #take} removes the permit it returns. Bounded: at most {@code capacity} permits; each issue first
     * drops the permits that can never be used again (expired at its game time, or their queued object gone) and the
     * older permit of the same queued object (replacement). Server thread only; synchronized all the same.
     */
    static final class PermitRegistry {
        private final int capacity;
        private final List<PulledPermit> permits = new ArrayList<>();
        private long refused;

        PermitRegistry(int capacity) {
            this.capacity = capacity;
        }

        synchronized boolean issue(PulledPermit permit, Object queued, long now) {
            if (permit == null || queued == null || !permit.tiedTo(queued)) {
                refused++;
                return false;
            }
            permits.removeIf(held -> held.queued.get() == null || held.tiedTo(queued)
                    || !permitUnexpired(held.gameTime, now));
            if (permits.size() >= capacity) {
                refused++;
                warnPermitsFull(capacity);
                return false;
            }
            permits.add(permit);
            return true;
        }

        /** Removes and returns the permit tied to {@code queued}, or null (never issued, replaced, or used). */
        synchronized PulledPermit take(Object queued) {
            if (queued == null) return null;
            Iterator<PulledPermit> held = permits.iterator();
            while (held.hasNext()) {
                PulledPermit permit = held.next();
                if (permit.tiedTo(queued)) {
                    held.remove();
                    return permit;
                }
            }
            return null;
        }

        synchronized int size() {
            return permits.size();
        }

        synchronized long refused() {
            return refused;
        }

        synchronized void clearAll() {
            permits.clear();
        }
    }

    /** Why {@link #permitPulled} issued no permit, in guard order. */
    enum PermitRefusal {
        NONE, NOT_SERVER_THREAD, NO_PULLED_SCOPE, CART_GONE, OTHER_LEVEL, AIR, MASKED, NOT_ADMITTED
    }

    /** Why {@link #setPermitted} writes no row, in guard order. */
    enum PermitUseRefusal {
        NONE, NO_PERMIT, NOT_SERVER_THREAD, OTHER_RECORDING, EXPIRED, OTHER_LEVEL, OTHER_POSITION, OTHER_STATE,
        CART_GONE, CART_OTHER_LEVEL, OFFLINE, PLAYER_OTHER_LEVEL, NOT_AIR, OWNED_BY_CALL, MASKED, NOT_ADMITTED,
        NOT_READY
    }

    /** FC-1: whether a permit issued at game time {@code issuedAt} is still live at {@code now} (never before it). */
    static boolean permitUnexpired(long issuedAt, long now) {
        return now >= issuedAt && now - issuedAt <= PERMIT_TICKS;
    }

    /**
     * FC-1: issues the permit for one later block set that {@code cart} queued as {@code queued}: {@code state} at
     * {@code position} in {@code level}. Called by an adapter inside the cart's own pulled scope, where the mod queues
     * the set. Issued only on the server thread, inside this thread's open pulled scope opened for exactly this cart
     * (its own frame, not suspended; {@link PlayerActionScopes#pulledActor}), the cart alive and not removed, the cart
     * and the scope's player in {@code level}, a non-air state, no command or explosion mask, the scope's player still
     * admitted (listed, not a FakePlayer). Creative is credited, as the scope is. A newer permit for the same queued
     * object replaces the older one. Never throws; false on any doubt.
     */
    public static boolean permitPulled(Object queued, Entity cart, Level level, BlockPos position, BlockState state) {
        try {
            if (queued == null || cart == null || !(level instanceof ServerLevel serverLevel)
                    || serverLevel.getServer() == null || position == null || state == null) return refuse(false);
            ServerPlayer player = PlayerActionScopes.pulledActor(cart);
            PermitRefusal refusal = permitDecision(
                    () -> serverLevel.getServer().isSameThread(),
                    () -> player != null,
                    () -> cart.isAlive() && !cart.isRemoved(),
                    () -> cart.level() == serverLevel && player.level() == serverLevel,
                    () -> !state.isAir(),
                    () -> !CommandCreditGuard.active() && !ExplosionRemovalAudit.removingBlocksNow(serverLevel),
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player));
            if (refusal != PermitRefusal.NONE) return refuse(false);
            String detail = DETAIL_PREFIX + PlayerActionScopes.pulledDetail(cart.getType());
            Optional<ActorProvenance> actor = NeoForgePlayerProvenance.capture(player,
                    ActorProvenance.Causality.IMMEDIATE_SECONDARY, detail);
            if (actor.isEmpty()) return refuse(false);
            RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
            PulledPermit permit = new PulledPermit(actor.get(), new WeakReference<>(player), new WeakReference<>(cart),
                    new WeakReference<>(queued), new WeakReference<>(serverLevel), position, state,
                    serverLevel.getGameTime(), recording.serverRunId(), recording.generation());
            return PERMITS.issue(permit, queued, serverLevel.getGameTime()) || refuse(false);
        } catch (Throwable failure) {
            try {
                report("permit", failure);
            } catch (Throwable ignored) {
                // Even an Error in EventTrail's own report never reaches the mod's sow.
            }
            return false;
        }
    }

    /**
     * The permit guards, in order, each asked only when the ones before it passed (the admission check counts its
     * refusals, so it is asked last).
     */
    static PermitRefusal permitDecision(BooleanSupplier sameThread, BooleanSupplier pulledScope,
                                        BooleanSupplier cartPresent, BooleanSupplier sameLevel,
                                        BooleanSupplier notAir, BooleanSupplier notMasked, BooleanSupplier admitted) {
        if (!sameThread.getAsBoolean()) return PermitRefusal.NOT_SERVER_THREAD;
        if (!pulledScope.getAsBoolean()) return PermitRefusal.NO_PULLED_SCOPE;
        if (!cartPresent.getAsBoolean()) return PermitRefusal.CART_GONE;
        if (!sameLevel.getAsBoolean()) return PermitRefusal.OTHER_LEVEL;
        if (!notAir.getAsBoolean()) return PermitRefusal.AIR;
        if (!notMasked.getAsBoolean()) return PermitRefusal.MASKED;
        if (!admitted.getAsBoolean()) return PermitRefusal.NOT_ADMITTED;
        return PermitRefusal.NONE;
    }

    /**
     * FC-1: runs the mod's own later block set {@code set} exactly once, unchanged, and returns its answer (its
     * exception, if any, is the mod's and passes through). Before it, the permit tied to {@code queued} is taken (used
     * up, whatever follows) and checked; after it, when every check passed, the set answered true and the world holds
     * exactly the permit's state at the position, one place row is written for the permit's player as an
     * immediate-secondary actor. No permit, or any doubt: no row. EventTrail's own failures, an Error included, never
     * reach the game and never skip or break the mod's set. {@code setter} is the entity running the set (the adapter
     * passes the cart itself, {@code this}); the row needs it to be the permit's very cart. {@code set} is the
     * adapter's call of the mod's own set and is never null.
     */
    public static boolean setPermitted(Object queued, Entity setter, Level level, BlockPos position, BlockState state,
                                       BooleanSupplier set) {
        PulledPermit armed = null;
        try {
            armed = arm(queued, setter, level, position, state);
        } catch (Throwable failure) {
            try {
                report("permit", failure);
            } catch (Throwable ignored) {
                // Even an Error in EventTrail's own report never skips the mod's set.
            }
        }
        boolean result = set.getAsBoolean();
        if (armed != null) {
            try {
                writePermitted(armed, (ServerLevel) level, position, result);
            } catch (Throwable failure) {
                try {
                    report("permit", failure);
                } catch (Throwable ignored) {
                    // Even an Error in EventTrail's own report never changes the mod's answer.
                }
            }
        }
        return result;
    }

    /**
     * Takes the permit of {@code queued} (single use) and checks it before the set; the permit, or null. No permit at
     * all (a sow nobody permitted: a FakePlayer's pull, a cart nobody pulls) is not a refusal and is not counted.
     */
    private static PulledPermit arm(Object queued, Entity setter, Level level, BlockPos position, BlockState state) {
        PulledPermit permit = PERMITS.take(queued);
        if (!(level instanceof ServerLevel serverLevel) || serverLevel.getServer() == null || position == null) {
            return permit == null ? null : refuse(null);
        }
        PermitUseRefusal refusal = permitUseDecision(
                () -> permit != null,
                () -> serverLevel.getServer().isSameThread(),
                () -> {
                    RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
                    return permit.sameRecording(recording.serverRunId(), recording.generation());
                },
                () -> permitUnexpired(permit.gameTime, serverLevel.getGameTime()),
                () -> permit.inLevel(serverLevel),
                () -> permit.position.equals(position),
                () -> permit.state == state,
                () -> present(permit.cart, setter, Entity::isRemoved, Entity::isAlive),
                () -> {
                    Entity cart = permit.cart.get();
                    return cart != null && cart.level() == serverLevel;
                },
                () -> {
                    PlayerList players = serverLevel.getServer().getPlayerList();
                    return players != null && stillOnline(permit.player, ServerPlayer::isRemoved,
                            () -> players.getPlayer(permit.actor.playerId()));
                },
                () -> {
                    ServerPlayer player = permit.player.get();
                    return player != null && player.level() == serverLevel;
                },
                () -> serverLevel.isLoaded(position) && serverLevel.getBlockState(position).isAir(),
                () -> !NeoForgePlacementAuditBridge.capturing() && !PlayerActionScopes.scopeOpenOnThread(),
                () -> !CommandCreditGuard.active() && !ExplosionRemovalAudit.removingBlocksNow(serverLevel),
                () -> NeoForgePlayerProvenance.isAdmittedPlayer(permit.player.get()),
                () -> EventTrailManager.getInstance().admitCapture());
        if (refusal == PermitUseRefusal.NO_PERMIT) return null;
        if (refusal != PermitUseRefusal.NONE) return refuse(null);
        return permit;
    }

    /**
     * The permit-use guards, in order, each asked only when the ones before it passed: a permit tied to the queued
     * object (taken, so used up, before any other guard), the server thread, the permit's own server run and recording
     * generation, unexpired ({@link #PERMIT_TICKS}), the very level, position and block state of the permit, the very
     * cart object, the one running the set, still alive and not removed and still in that level, the very player
     * object still online (the server's current player for its UUID) and in that level, the spot air just before the
     * set (read only where loaded), no placement boundary or player-action scope owning the call, no command or
     * explosion mask, the player still admitted (listed, not a FakePlayer; it counts its refusals, so it is asked
     * late), EventTrail ready.
     */
    static PermitUseRefusal permitUseDecision(BooleanSupplier permit, BooleanSupplier sameThread,
                                              BooleanSupplier sameRecording, BooleanSupplier unexpired,
                                              BooleanSupplier sameLevel, BooleanSupplier samePosition,
                                              BooleanSupplier sameState, BooleanSupplier cartPresent,
                                              BooleanSupplier cartInLevel, BooleanSupplier online,
                                              BooleanSupplier playerInLevel, BooleanSupplier air,
                                              BooleanSupplier notOwned, BooleanSupplier notMasked,
                                              BooleanSupplier admitted, BooleanSupplier ready) {
        if (!permit.getAsBoolean()) return PermitUseRefusal.NO_PERMIT;
        if (!sameThread.getAsBoolean()) return PermitUseRefusal.NOT_SERVER_THREAD;
        if (!sameRecording.getAsBoolean()) return PermitUseRefusal.OTHER_RECORDING;
        if (!unexpired.getAsBoolean()) return PermitUseRefusal.EXPIRED;
        if (!sameLevel.getAsBoolean()) return PermitUseRefusal.OTHER_LEVEL;
        if (!samePosition.getAsBoolean()) return PermitUseRefusal.OTHER_POSITION;
        if (!sameState.getAsBoolean()) return PermitUseRefusal.OTHER_STATE;
        if (!cartPresent.getAsBoolean()) return PermitUseRefusal.CART_GONE;
        if (!cartInLevel.getAsBoolean()) return PermitUseRefusal.CART_OTHER_LEVEL;
        if (!online.getAsBoolean()) return PermitUseRefusal.OFFLINE;
        if (!playerInLevel.getAsBoolean()) return PermitUseRefusal.PLAYER_OTHER_LEVEL;
        if (!air.getAsBoolean()) return PermitUseRefusal.NOT_AIR;
        if (!notOwned.getAsBoolean()) return PermitUseRefusal.OWNED_BY_CALL;
        if (!notMasked.getAsBoolean()) return PermitUseRefusal.MASKED;
        if (!admitted.getAsBoolean()) return PermitUseRefusal.NOT_ADMITTED;
        if (!ready.getAsBoolean()) return PermitUseRefusal.NOT_READY;
        return PermitUseRefusal.NONE;
    }

    /**
     * The CART_GONE guard: the very cart object is still referenced, is the entity running the set ({@code setter}),
     * and is not removed and alive.
     */
    static <E> boolean present(Reference<E> held, Object setter, Predicate<E> removed, Predicate<E> alive) {
        E entity = held == null ? null : held.get();
        return entity != null && entity == setter && !removed.test(entity) && alive.test(entity);
    }

    /** After the set: a row only when the set answered true and the world now holds exactly the permit's state. */
    static boolean permittedPlaced(boolean set, BlockState now, BlockState permitted) {
        return set && permitted != null && !permitted.isAir() && now == permitted;
    }

    private static boolean writePermitted(PulledPermit permit, ServerLevel level, BlockPos position, boolean set) {
        if (!permittedPlaced(set, level.getBlockState(position), permit.state)) return refuse(false);
        Optional<AuditLocation> location = AuditBlockLocations.capture(level, position)
                .flatMap(AuditBlockLocations.Frame::currentLocation);
        if (location.isEmpty()) return refuse(false);
        long now = System.currentTimeMillis();
        BlockEntityEvidence metadata = BlockAuditPreimage.capture(now, level, position, permit.state,
                EventTrailManager.getInstance().canAcceptAuditWrite()).blockEntityEvidence();
        AuditRecord row = permitRow(permit, location.get(), metadata, now);
        return EventTrailManager.getInstance().tryLogAll(List.of(row)) || refuse(false);
    }

    /** The permit's one place row: the existing scope writer's canonical block payload, the permit's actor. */
    static AuditRecord permitRow(PulledPermit permit, AuditLocation location, BlockEntityEvidence metadata, long now) {
        return ScopeBlockEvidenceNormalizer.committed(now, AuditAction.BLOCK_PLACE, permit.actor, location,
                permit.state, metadata);
    }

    /** FC-1: permits refused at issue (no room, no queued object), since this process started. */
    static long permitsRefused() {
        return PERMITS.refused();
    }

    /** FC-1: every live permit ends with the server ({@link ScopeTickets}' server-stop cleanup calls this). */
    static void clearPermits() {
        PERMITS.clearAll();
    }

    /** FC-1: a full registry refused a permit; warns at most once a minute, with the count held back since. */
    private static void warnPermitsFull(int capacity) {
        try {
            PERMITS_FULL.acquire().ifPresent(emission -> LOGGER.warn(
                    "[EVENTTRAIL_LATER_TICK] Pulled-cart permits are full ({} live); a new permit was refused, so that"
                            + " later sow is counted, not recorded; suppressed {} such refusal(s) since the last"
                            + " warning", capacity, emission.suppressedSinceLastEmission()));
        } catch (Throwable ignored) {
            // A logging failure must not reach the game; the refusal is already counted.
        }
    }

    /** Later places and stamps refused (no row, no stamp), since this process started. */
    public static long refused() {
        return REFUSED.sum();
    }

    private static <T> T refuse(T answer) {
        REFUSED.increment();
        return answer;
    }

    private static void report(String site, Throwable failure) {
        try {
            REFUSED.increment();
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_LATER_TICK] Later-tick placement {} failed ({}); counted, not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (RuntimeException | LinkageError ignored) {
            // The count above runs first; a logging failure must not reach the game.
        }
    }
}
