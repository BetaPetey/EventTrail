package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.events.evidence.BlockAuditPreimage;
import io.github.betapetey.eventtrail.events.evidence.BlockEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.PlayerBreakAuditSession;
import io.github.betapetey.eventtrail.events.evidence.PlayerBreakAuditSession.MekanismBreak;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.parts.PartRemovalAuditBridge;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Observes committed player breaks, a block's own attack and Turbine Rotor item use at their native boundaries. */
@Mixin(ServerPlayerGameMode.class)
abstract class ServerPlayerGameModeMixin {
    @Unique
    private static final Logger EVENTTRAIL_LOGGER = LogManager.getLogger("eventtrail");

    @Shadow
    protected ServerLevel level;

    @Shadow
    @Final
    protected ServerPlayer player;

    /** Server-thread-owned and restored around nested destroyBlock invocations. */
    @Unique
    private PlayerBreakAuditSession eventtrail$activeBreak;
    @Unique
    private AuditBlockLocations.Frame eventtrail$breakFrame;
    @Unique
    private MekanismBreak eventtrail$mekanismBreak;

    /** The one place the game runs a clicked block's own attack, after every left-click listener. */
    @WrapOperation(
            method = "handleBlockBreakAction(Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket$Action;"
                    + "Lnet/minecraft/core/Direction;II)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;attack"
                            + "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/entity/player/Player;)V"),
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$observeBlockAttack(BlockState state, Level level, BlockPos position, Player player,
            Operation<Void> original) {
        PlayerActionScopes.observeBlockAttack(state, level, position, player, original::call);
    }

    @WrapOperation(
            method = "useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;useItemOn"
                            + "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;"
                            + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;"),
            require = 1,
            expect = 1,
            allow = 1)
    private ItemInteractionResult eventtrail$observeRotorBlockUse(BlockState state, ItemStack stack, Level level,
            Player player, InteractionHand hand, BlockHitResult hit, Operation<ItemInteractionResult> original) {
        return PlayerActionScopes.observeRotorBlockUse(state, stack, level, player, hand, hit, original::call);
    }

    @WrapMethod(
            method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z",
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$recordCommittedBreak(
            BlockPos position,
            Operation<Boolean> original) {
        // GF-SCOPE (p2gf-5 #1): a survival break finished in ServerPlayerGameMode#tick runs outside every packet
        // handler, so destroyBlock opens its own scope (inside an open scope it only marks the break session).
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openDestroy(this.player, position)) {
            return eventtrail$recordCommittedBreakInScope(position, original);
        }
    }

    @Unique
    private boolean eventtrail$recordCommittedBreakInScope(
            BlockPos position,
            Operation<Boolean> original) {
        PlayerBreakAuditSession session = new PlayerBreakAuditSession(position);
        PlayerBreakAuditSession previous = this.eventtrail$activeBreak;
        AuditBlockLocations.Frame previousFrame = this.eventtrail$breakFrame;
        AuditBlockLocations.Frame frame = AuditBlockLocations.capture(this.level, position).orElse(null);
        this.eventtrail$breakFrame = frame;
        this.eventtrail$activeBreak = session;

        MekanismBreak previousMekanism = this.eventtrail$mekanismBreak;
        MekanismBreak mekanism = null;
        try {
            mekanism = session.watchMekanism(this.level);
            // Without the bounding-block hooks a harvested side's machine is the ordinary scope's to record.
            if (!AdapterFailSafe.active(AdapterKey.MEKANISM)) mekanism = null;
        } catch (RuntimeException failure) {
            EVENTTRAIL_LOGGER.error("Could not capture the Mekanism break target at {} ({})", position,
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
        this.eventtrail$mekanismBreak = mekanism;
        PlayerActionScopes.MekanismDestroy previousDestroy = PlayerActionScopes.enterMekanismDestroy(mekanism);

        boolean completedNormally = false;
        boolean destroySucceeded = false;
        try {
            destroySucceeded = original.call(position);
            completedNormally = true;
            return destroySucceeded;
        } finally {
            this.eventtrail$activeBreak = previous;
            this.eventtrail$breakFrame = previousFrame;
            this.eventtrail$mekanismBreak = previousMekanism;
            PlayerActionScopes.leaveMekanismDestroy(previousDestroy, this.level, completedNormally && destroySucceeded);
            if (!completedNormally) {
                session.abort();
            } else {
                eventtrail$finishBreak(session, position, destroySucceeded, frame);
                if (mekanism != null) {
                    try {
                        boolean accepted = destroySucceeded && frame != null && frame.isCurrent();
                        mekanism.complete(accepted).ifPresent(entry -> EventTrailManager.getInstance().log(entry));
                    } catch (RuntimeException failure) {
                        EVENTTRAIL_LOGGER.error("Could not finalize the Mekanism machine break at {} ({})", position,
                                EventTrailDiagnostics.safeFailureSummary(failure));
                    }
                }
            }
        }
    }

    @WrapOperation(
            method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/neoforge/common/CommonHooks;fireBlockBreak"
                            + "(Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/world/level/GameType;"
                            + "Lnet/minecraft/server/level/ServerPlayer;"
                            + "Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/level/block/state/BlockState;)"
                            + "Lnet/neoforged/neoforge/event/level/BlockEvent$BreakEvent;"),
            require = 1,
            expect = 1,
            allow = 1)
    private BlockEvent.BreakEvent eventtrail$observeFinalBreakEventDecision(
            Level level,
            GameType gameType,
            ServerPlayer player,
            BlockPos position,
            BlockState state,
            Operation<BlockEvent.BreakEvent> original) {
        BlockEvent.BreakEvent event = PlayerActionScopes.observeFrameBreak(level, player, position,
                () -> original.call(level, gameType, player, position, state));
        PlayerBreakAuditSession session = this.eventtrail$activeBreak;
        if (session == null || event.isCanceled() || !EventTrailManager.getInstance().admitCapture()) {
            return event;
        }

        try {
            NeoForgePlayerProvenance.capture(
                            player,
                            ActorProvenance.Causality.DIRECT,
                            null)
                    .ifPresent(actor -> session.acceptBreakEvent(
                            actor, level.dimension().location(), position));
        } catch (RuntimeException failure) {
            session.abort();
            EVENTTRAIL_LOGGER.error(
                    "Could not capture EventTrail block-break actor evidence at {} ({})",
                    position,
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
        return event;
    }

    @WrapOperation(
            method = "removeBlock(Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;Z)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;onDestroyedByPlayer"
                            + "(Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/entity/player/Player;Z"
                            + "Lnet/minecraft/world/level/material/FluidState;)Z"),
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$observeRemovalResult(
            BlockState state,
            Level level,
            BlockPos position,
            Player player,
            boolean canHarvest,
            FluidState fluidState,
            Operation<Boolean> original) {
        PlayerBreakAuditSession session = this.eventtrail$activeBreak;
        BlockAuditPreimage preimage = null;
        if (session != null && player != null) {
            try {
                BlockState liveState = level.getBlockState(position);
                if (this.eventtrail$breakFrame != null && this.eventtrail$breakFrame.isCurrent()
                        && session.beginRemovalBoundary(
                        level.dimension().location(),
                        position,
                        player.getUUID(),
                        liveState,
                        state)) {
                    preimage = BlockAuditPreimage.capture(
                            System.currentTimeMillis(),
                            level,
                            position,
                            liveState,
                            EventTrailManager.getInstance().canAcceptAuditWrite());
                }
            } catch (RuntimeException failure) {
                session.abort();
                EVENTTRAIL_LOGGER.error(
                        "Could not capture EventTrail block-break preimage at {} ({})",
                        position,
                        EventTrailDiagnostics.safeFailureSummary(failure));
            }
        }

        MekanismBreak mekanism = this.eventtrail$mekanismBreak;
        if (mekanism != null && preimage != null && player == this.player && PlayerActionScopes.unmaskedMekanismDestroy(level)) {
            session.admitMekanism(mekanism, level, player, state, canHarvest);
        }

        // Parts A: a part removal inside the mod's call is bracketed only after the existing checks passed and a
        // preimage exists (without one it only ends another player's click here), outside the try above, so the bridge
        // can never abort or skip the existing break row.
        PartRemovalAuditBridge.Removal parts =
                PartRemovalAuditBridge.beginRemoval(level, position, player, preimage, this.eventtrail$breakFrame);
        boolean returned = false;
        boolean removed;
        try {
            removed = original.call(state, level, position, player, canHarvest, fluidState);
            returned = true;
        } finally {
            if (!returned) parts.abandon();
        }
        try {
            if (session != null && preimage != null) {
                try {
                    // GF-BLOCKIDENTITY: the state right after the removal step decides whether the Block was removed
                    // (a later same-call re-set, such as a replant, does not hide a real break).
                    session.recordRemovalResult(preimage, removed, level.getBlockState(position));
                } catch (RuntimeException failure) {
                    session.abort();
                    EVENTTRAIL_LOGGER.error(
                            "Could not retain EventTrail block-break removal evidence at {} ({})",
                            position,
                            EventTrailDiagnostics.safeFailureSummary(failure));
                }
            }
        } finally {
            // After the existing result, on every path (recheck-02 R2-1); it catches every throwable itself.
            parts.finish(removed);
        }
        if (mekanism != null) {
            try {
                mekanism.finishInitial(removed);
            } catch (RuntimeException failure) {
                EVENTTRAIL_LOGGER.error("Could not retain the Mekanism machine removal at {} ({})", position,
                        EventTrailDiagnostics.safeFailureSummary(failure));
            }
        }
        return removed;
    }

    @Unique
    private void eventtrail$finishBreak(
            PlayerBreakAuditSession session,
            BlockPos position,
            boolean destroySucceeded,
            AuditBlockLocations.Frame frame) {
        try {
            if (frame == null || !frame.isCurrent()) { session.abort(); return; }
            session.complete(
                            this.level.dimension().location(),
                            position,
                            this.level.getBlockState(position),
                            destroySucceeded)
                    .flatMap(evidence -> frame.currentLocation()
                            .map(location -> BlockEvidenceNormalizer.toAuditRecord(evidence, location)))
                    .ifPresent(entry -> EventTrailManager.getInstance().log(entry));
        } catch (RuntimeException failure) {
            session.abort();
            EVENTTRAIL_LOGGER.error(
                    "Could not finalize EventTrail block-break evidence at {} ({})",
                    position,
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    /**
     * A script can run another player's use inside a click, with no packet of its own. It is never the click's. The whole
     * method is wrapped because a wrench acts in the right-click event, before the block's own use. A fake player's use
     * stays the click's, except at a cable or conduit, where that click ends unwritten.
     */
    @WrapMethod(
            method = "useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            require = 1,
            expect = 1,
            allow = 1)
    private InteractionResult eventtrail$separateAnotherPlayersUse(ServerPlayer player, Level level, ItemStack stack,
            InteractionHand hand, BlockHitResult hit, Operation<InteractionResult> original) {
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openInnerUse(player);
             PartRemovalAuditBridge.UseBoundary parts =
                     PartRemovalAuditBridge.beginInnerUse(player, hand, hit.getBlockPos())) {
            InteractionResult result = original.call(player, level, stack, hand, hit);
            parts.success();
            return result;
        }
    }
}
