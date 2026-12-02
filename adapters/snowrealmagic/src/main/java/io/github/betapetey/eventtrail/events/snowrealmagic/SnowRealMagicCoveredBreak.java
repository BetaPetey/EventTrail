package io.github.betapetey.eventtrail.events.snowrealmagic;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditAction;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.block.BlockEntityEvidence;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.GadgetBlockEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.function.BooleanSupplier;

/** Records the block uncovered by Snow! Real Magic's player attack. */
public final class SnowRealMagicCoveredBreak {
    private static final ThreadLocal<Action> ACTION = new ThreadLocal<>();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private SnowRealMagicCoveredBreak() {}

    public static void attack(BlockState state, Level level, BlockPos pos, Player player, Runnable call) {
        Action action = null;
        try {
            action = open(state, level, pos, player);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:SnowRealMagicCoveredBreak.open", failure);
        }
        if (action == null) {
            call.run();
            return;
        }

        ACTION.set(action);
        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            finish(action, completed);
        }
    }

    private static Action open(BlockState state, Level level, BlockPos pos, Player player) {
        Action nested = ACTION.get();
        if (nested != null) {
            nested.valid = false;
            return null;
        }
        if (!(player instanceof ServerPlayer serverPlayer) || !eligible(serverPlayer)
                || !(level instanceof ServerLevel serverLevel) || serverPlayer.serverLevel() != serverLevel
                || pos == null || state == null || !(state.getBlock() instanceof SnowLayerBlock)
                || state.is(Blocks.SNOW) || !level.getBlockState(pos).equals(state)) {
            return null;
        }
        var frame = AuditBlockLocations.capture(serverLevel, pos).orElse(null);
        if (frame == null) return null;
        return new Action(serverPlayer, serverLevel, pos.immutable(), frame, System.currentTimeMillis());
    }

    public static void covered(BlockState covered, Level level, BlockPos pos, BlockEntity blockEntity,
                               Entity entity, ItemStack tool, Runnable call) {
        Action action = ACTION.get();
        if (action != null && action.valid) {
            if (action.covered != null || level != action.level || !action.pos.equals(pos)
                    || entity != action.player || blockEntity != null || tool == null || !tool.isEmpty()
                    || covered == null || covered.isAir()) {
                action.valid = false;
            } else {
                action.covered = covered;
            }
        }
        call.run();
    }

    public static boolean replaced(Level level, BlockPos pos, BlockState newState, BooleanSupplier call) {
        Action action = ACTION.get();
        if (action == null || !action.valid) return call.getAsBoolean();
        if (action.covered == null || action.replaced || level != action.level || !action.pos.equals(pos)
                || newState == null || !newState.is(Blocks.SNOW)) {
            action.valid = false;
            return call.getAsBoolean();
        }
        // attack catches failures from its own call sites. Only a successful return proves replacement.
        boolean replaced = call.getAsBoolean();
        if (replaced) action.replaced = true;
        return replaced;
    }

    private static void finish(Action action, boolean completed) {
        try {
            if (ACTION.get() != action || !completed || !action.valid || action.covered == null
                    || action.covered.isAir() || !action.replaced || action.player.serverLevel() != action.level
                    || !action.level.getBlockState(action.pos).is(Blocks.SNOW) || !action.frame.isCurrent()) {
                return;
            }
            var physical = action.frame.currentLocation().orElse(null);
            if (physical == null || !enabled(action.player)
                    || action.mode != action.player.gameMode.getGameModeForPlayer()) return;
            var actor = NeoForgePlayerProvenance.capture(
                    action.player, ActorProvenance.Causality.DIRECT, AdapterKey.SNOW_REAL_MAGIC.modId()).orElse(null);
            if (actor == null) return;

            ActionRecordBatch.collect(EventTrailManager.getInstance()::tryLogAll,
                    batch -> batch.add(GadgetBlockEvidenceNormalizer.committed(action.when, AuditAction.BLOCK_BREAK,
                            actor, physical.dimensionId(), physical.position(), action.covered,
                            BlockEntityEvidence.absent())));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            if (ACTION.get() == action) ACTION.remove();
            action.valid = false;
        }
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("hook:SnowRealMagicCoveredBreak.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Snow! Real Magic covered-block break ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must never affect the mod's attack.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.SNOW_REAL_MAGIC, site, failure);
    }

    private static final class Action {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos pos;
        final AuditBlockLocations.Frame frame;
        final GameType mode;
        final long when;
        boolean valid = true;
        BlockState covered;
        boolean replaced;

        Action(ServerPlayer player, ServerLevel level, BlockPos pos, AuditBlockLocations.Frame frame, long when) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.frame = frame;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.when = when;
        }
    }
}
