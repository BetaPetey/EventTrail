package io.github.betapetey.eventtrail.events.evidence;

import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Operation-scoped state for one {@code ServerPlayerGameMode.destroyBlock}
 * invocation. The enclosing mixin owns the lifetime, so evidence cannot outlive
 * or be confused with a later break at the same coordinates.
 */
public final class PlayerBreakAuditSession {
    private final BlockPos requestedPosition;

    private ActorProvenance actor;
    private ResourceLocation dimensionId;
    private BlockState removalState;
    private BlockAuditPreimage preimage;
    private boolean eventAccepted;
    private boolean removalBoundaryClaimed;
    private boolean removalCommitted;
    private boolean invalid;
    private boolean closed;
    /** The clicked block is a Digital Miner's side: only the machine's main block has a row. */
    private boolean minerSide;

    public PlayerBreakAuditSession(BlockPos requestedPosition) {
        this.requestedPosition = Objects.requireNonNull(requestedPosition, "requestedPosition").immutable();
    }

    /** Admits the candidate only after every BreakEvent listener has returned. */
    public boolean acceptBreakEvent(
            ActorProvenance actor,
            ResourceLocation dimensionId,
            BlockPos position) {
        if (closed || invalid || eventAccepted
                || !requestedPosition.equals(position)
                || actor == null
                || actor.playerId() == null
                || actor.causality() != ActorProvenance.Causality.DIRECT) {
            invalidate();
            return false;
        }

        this.actor = actor;
        this.dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
        this.eventAccepted = true;
        return true;
    }

    /**
     * Claims the exact removal boundary and rejects stale/replaced state before
     * metadata is captured. A second boundary in one operation is ambiguous.
     */
    public boolean beginRemovalBoundary(
            ResourceLocation dimensionId,
            BlockPos position,
            UUID playerId,
            BlockState liveState,
            BlockState operationState) {
        if (closed || invalid || !eventAccepted || removalBoundaryClaimed) {
            invalidate();
            return false;
        }
        removalBoundaryClaimed = true;

        if (!this.dimensionId.equals(dimensionId)
                || !requestedPosition.equals(position)
                || !actor.playerId().equals(playerId)
                || liveState == null
                || operationState == null
                || !liveState.equals(operationState)) {
            invalidate();
            return false;
        }

        this.removalState = operationState;
        return true;
    }

    /**
     * Records the platform's authoritative onDestroyedByPlayer result and the state read right after it returned.
     * GF-BLOCKIDENTITY: the block counts as removed only when the Block at that moment differs from the preimage
     * Block; a block that only lost a stage or a property (a crystal cluster one stage lower) is no break, and a
     * block on the Q38 list never is.
     */
    public void recordRemovalResult(BlockAuditPreimage preimage, boolean removed, BlockState postRemovalState) {
        if (closed || invalid || !removalBoundaryClaimed || preimage == null
                || !preimage.dimensionId().equals(dimensionId)
                || !preimage.position().equals(requestedPosition)
                || !preimage.blockState().equals(removalState)) {
            invalidate();
            return;
        }
        if (!removed
                || !BlockIdentity.blockDiffers(preimage.blockState(), postRemovalState)
                || BlockIdentity.excluded(preimage.blockState())) {
            invalidate();
            return;
        }

        this.preimage = preimage;
        this.removalCommitted = true;
    }

    /**
     * Closes this exact operation and returns evidence only when both the
     * authoritative removal result and the final post-operation state agree.
     */
    public Optional<CommittedBlockEvidence> complete(
            ResourceLocation dimensionId,
            BlockPos position,
            BlockState finalState,
            boolean destroyBlockSucceeded) {
        if (closed) return Optional.empty();
        closed = true;

        if (invalid || minerSide || !eventAccepted || !removalCommitted
                || preimage == null
                || !this.dimensionId.equals(dimensionId)
                || !requestedPosition.equals(position)) {
            clearRetainedEvidence();
            return Optional.empty();
        }

        Optional<CommittedBlockEvidence> result = CommittedBlockEvidence.verify(
                AuditAction.BLOCK_BREAK,
                actor,
                preimage,
                finalState,
                destroyBlockSucceeded,
                CommittedBlockEvidence.ProofKind.PLAYER_REMOVAL_RESULT_AND_POST_STATE);
        clearRetainedEvidence();
        return result;
    }

    /**
     * The bounding helper forwards a real destroy to a different block. Keep the two preimages
     * independent: the harvesting branch returns true before the helper or the machine has gone.
     */
    public MekanismBreak watchMekanism(ServerLevel level) {
        BlockState state = level.getBlockState(requestedPosition);
        boolean helperBreak = DigitalMinerParts.isSide(state);
        if (!helperBreak && !DigitalMinerParts.isMiner(state)) return null;
        MekanismBreak watch = new MekanismBreak(level, requestedPosition, state, helperBreak);
        minerSide = watch.breaksSideAt(level, requestedPosition);
        return watch;
    }

    public void admitMekanism(MekanismBreak watch, Level level, Player player, BlockState state, boolean canHarvest) {
        if (watch == null || invalid || !removalBoundaryClaimed || watch.level != level
                || watch.rootState != state || !actor.playerId().equals(player.getUUID())) return;
        watch.actor = actor;
        watch.player = player;
        watch.initial = true;
        watch.harvests = canHarvest;
    }

    public static final class MekanismBreak {
        private final ServerLevel level;
        private final BlockPos root;
        private final BlockState rootState;
        private final boolean helperBreak;
        private final BlockEntity helper;
        private final BlockPos main;
        private final BlockEntity mainEntity;
        private final BlockAuditPreimage mainPreimage;
        private final AuditBlockLocations.Frame mainFrame;

        private ActorProvenance actor;
        private Player player;
        private boolean initial;
        private boolean harvests;
        private boolean readyToHarvest;
        private boolean harvesting;
        private boolean sawMainWrite;
        private boolean keptByScope;
        private boolean ambiguous;
        private BlockState committed;
        private DeferredCall deferred;
        private record DeferredCall(BlockPos target, boolean ownsRemoval) {}

        private MekanismBreak(ServerLevel level, BlockPos root, BlockState rootState, boolean helperBreak) {
            this.level = level;
            this.root = root;
            this.rootState = rootState;
            this.helperBreak = helperBreak;
            helper = helperBreak ? level.getBlockEntity(root) : null;
            main = DigitalMinerParts.linkedMain(level, root, helper);
            BlockState state = main != null && level.hasChunkAt(main) ? level.getBlockState(main) : null;
            if (DigitalMinerParts.isMiner(state) && DigitalMinerParts.inFootprint(main, root)) {
                mainEntity = level.getBlockEntity(main);
                mainFrame = AuditBlockLocations.capture(level, main).orElse(null);
                mainPreimage = BlockAuditPreimage.capture(System.currentTimeMillis(), level, main, state,
                        EventTrailManager.getInstance().canAcceptAuditWrite());
            } else {
                mainEntity = null;
                mainFrame = null;
                mainPreimage = null;
            }
        }

        /** Whether {@code position} is the broken block and a side of a Digital Miner. */
        public boolean breaksSideAt(Level level, BlockPos position) {
            return this.level == level && helperBreak && mainPreimage != null && root.equals(position);
        }

        /** Whether {@code position} is the main block of the Digital Miner being broken. */
        public boolean minerAt(Level level, BlockPos position) {
            return this.level == level && (helperBreak ? mainPreimage != null && main.equals(position)
                    : root.equals(position));
        }

        private boolean sameOwner(BlockState before) {
            return mainPreimage != null && mainFrame != null && mainFrame.isCurrent()
                    && before == mainPreimage.blockState() && mainEntity != null && !mainEntity.isRemoved()
                    && mainEntity.getLevel() == level && main.equals(mainEntity.getBlockPos())
                    && level.getBlockEntity(main) == mainEntity && level.getBlockEntity(root) == helper
                    && main.equals(DigitalMinerParts.linkedMain(level, root, helper));
        }

        public void finishInitial(boolean removed) {
            if (initial && !harvests && committed == null) commitObservedWrite();
            readyToHarvest = initial && harvests && removed;
            initial = false;
        }

        public boolean beginHarvest(Level level, Player player, BlockPos position) {
            if (!readyToHarvest || !helperBreak || this.level != level || this.player != player
                    || !root.equals(position) || helper == null || level.getBlockEntity(root) != helper
                    || level.getBlockState(root) != rootState) return false;
            readyToHarvest = false;
            harvesting = true;
            return true;
        }

        public void endHarvest() {
            harvesting = false;
        }

        public boolean handlesDeferred(Level level) {
            return helperBreak && this.level == level;
        }

        public boolean observeDeferred(BlockPos target, BlockPos source, BlockState state, BlockState replacement,
                                       boolean unmasked, BooleanSupplier original) {
            DeferredCall previous = deferred;
            boolean ownsRemoval = previous == null && unmasked && actor != null && (harvesting || initial && !harvests)
                    && state == rootState && root.equals(source) && target.equals(main)
                    && level.getBlockState(root) == replacement && BlockIdentity.blockDiffers(state, replacement)
                    && sameOwner(level.getBlockState(target));
            deferred = new DeferredCall(target.immutable(), ownsRemoval);
            try {
                boolean removed = original.getAsBoolean();
                if (ownsRemoval && removed) commitObservedWrite();
                if (ownsRemoval && !removed) ambiguous = true;
                return removed;
            } finally {
                deferred = previous;
            }
        }

        /**
         * Claim only the machine cell during this helper operation. The side blocks stay on the ordinary scope path,
         * which gives a Digital Miner's sides no row.
         */
        public boolean beforeWrite(Level level, BlockPos position, BlockState after, boolean unmasked, Player scopePlayer) {
            if (this.level != level) {
                // The outer generic frame must not turn the watched machine's coordinates in another
                // level into evidence for this accepted helper break.
                return helperBreak && mainPreimage != null && position.equals(main);
            }
            // Before the dig itself is admitted, a tool may take the machine down in the break event and cancel the
            // dig. That is the player's ordinary action, and the ordinary scope writes its one row.
            if (actor == null) return false;
            if (!helperBreak) return false;
            boolean mainCell = position.equals(main) || deferred != null && position.equals(deferred.target());
            boolean mayForward = initial && !harvests;
            if (!mainCell && !mayForward) return false;
            BlockState before = level.getBlockState(position);
            if (!mainCell && DigitalMinerParts.isMiner(before) && helper != null && !helper.isRemoved()
                    && level.getBlockState(root) == rootState && level.getBlockEntity(root) == helper) {
                mainCell = position.equals(DigitalMinerParts.linkedMain(level, root, helper));
            }
            if (mainCell && (position.equals(main) && mainPreimage != null || DigitalMinerParts.isMiner(before))) {
                if (before == after) return false;
                boolean owns = deferred != null ? deferred.ownsRemoval() : initial && !harvests;
                if (!owns || !unmasked || sawMainWrite || !position.equals(main) || !sameOwner(before)
                        || after != before.getFluidState().createLegacyBlock()) {
                    ambiguous = true;
                    return true;
                }
                sawMainWrite = true;
                // Preserve the existing immediate row when this player's ordinary scope can see the write.
                keptByScope = deferred == null && scopePlayer == player;
                return !keptByScope;
            }
            return false;
        }

        private void commitObservedWrite() {
            if (!sawMainWrite || ambiguous) return;
            BlockState after = level.getBlockState(main);
            if (after == mainPreimage.blockState().getFluidState().createLegacyBlock()
                    && BlockIdentity.blockDiffers(mainPreimage.blockState(), after)) committed = after;
        }

        public BlockPos unprovenScopeWrite(boolean destroySucceeded) {
            if (!keptByScope) return null;
            try {
                return committed(destroySucceeded) ? null : main;
            } catch (RuntimeException failure) {
                return main;
            }
        }

        private boolean committed(boolean destroySucceeded) {
            return destroySucceeded && !ambiguous && committed != null && mainFrame.isCurrent()
                    && player.level() == level && level.getBlockState(main) == committed
                    && level.getBlockEntity(main) == null;
        }

        public Optional<AuditRecord> complete(boolean destroySucceeded) {
            if (keptByScope || !committed(destroySucceeded)) return Optional.empty();
            return CommittedBlockEvidence.verify(AuditAction.BLOCK_BREAK, actor, mainPreimage, committed, true,
                            CommittedBlockEvidence.ProofKind.PLAYER_REMOVAL_RESULT_AND_POST_STATE)
                    .flatMap(evidence -> mainFrame.currentLocation()
                            .map(location -> BlockEvidenceNormalizer.toAuditRecord(evidence, location)));
        }
    }

    public void abort() {
        if (!closed) {
            invalid = true;
            closed = true;
            clearRetainedEvidence();
        }
    }

    private void invalidate() {
        invalid = true;
        clearRetainedEvidence();
    }

    private void clearRetainedEvidence() {
        preimage = null;
        removalState = null;
    }
}
