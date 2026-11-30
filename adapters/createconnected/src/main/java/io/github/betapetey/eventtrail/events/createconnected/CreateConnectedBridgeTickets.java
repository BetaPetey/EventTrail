package io.github.betapetey.eventtrail.events.createconnected;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.platform.LaterTickPlacements;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.LinkedHashMap;
import java.util.function.Supplier;

/** Carries the player's placement stamp into the Kinetic Bridge's first scheduled tick. */
public final class CreateConnectedBridgeTickets {
    private static final int MAX_STAMPS = 256;
    private static final LinkedHashMap<Key, LaterTickPlacements.Stamp> STAMPS = new LinkedHashMap<>();

    private CreateConnectedBridgeTickets() {
    }

    private record Key(ResourceLocation dimension, long pos) {
    }

    public static InteractionResult placed(BlockPlaceContext context, Block expected, BlockState before,
                                           Supplier<InteractionResult> call) {
        InteractionResult result = call.get();
        try {
            if (result != null && result != InteractionResult.FAIL && result.consumesAction()
                    && context != null && context.getLevel() instanceof ServerLevel level
                    && context.getPlayer() instanceof ServerPlayer player
                    && expected != null && before != null && !before.is(expected)) {
                BlockPos origin = context.getClickedPos().immutable();
                if (level.getBlockState(origin).is(expected)) {
                    LaterTickPlacements.stamp(player, level, origin)
                            .ifPresent(stamp -> remember(level, origin, stamp));
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:CreateConnectedBridgeTickets.placed", failure);
        }
        return result;
    }

    public static void tick(ServerLevel level, BlockPos pos, Runnable call) {
        LaterTickPlacements.Stamp stamp = null;
        try {
            stamp = take(level, pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:CreateConnectedBridgeTickets.take", failure);
        }

        if (stamp == null) {
            call.run();
            return;
        }

        PlayerActionScopes.Scope scope = null;
        try {
            scope = PlayerActionScopes.openTicket(stamp, level, pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:CreateConnectedBridgeTickets.open", failure);
        }

        try {
            call.run();
        } finally {
            close(scope);
            end(stamp);
        }
    }

    private static void remember(ServerLevel level, BlockPos origin, LaterTickPlacements.Stamp stamp) {
        synchronized (STAMPS) {
            LaterTickPlacements.Stamp old = STAMPS.put(new Key(level.dimension().location(), origin.asLong()), stamp);
            if (old != null && old != stamp) {
                end(old);
            }
            while (STAMPS.size() > MAX_STAMPS) {
                end(STAMPS.pollFirstEntry().getValue());
            }
        }
    }

    private static LaterTickPlacements.Stamp take(ServerLevel level, BlockPos pos) {
        synchronized (STAMPS) {
            return STAMPS.remove(new Key(level.dimension().location(), pos.asLong()));
        }
    }

    private static void close(PlayerActionScopes.Scope scope) {
        if (scope == null) return;
        try {
            scope.close();
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:CreateConnectedBridgeTickets.close", failure);
        }
    }

    private static void end(LaterTickPlacements.Stamp stamp) {
        try {
            PlayerActionScopes.endTicket(stamp);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:CreateConnectedBridgeTickets.end", failure);
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE_CONNECTED, site, failure);
    }
}
