package io.github.betapetey.eventtrail.events.gnkinetics;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.platform.LaterTickPlacements;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.function.Supplier;

/** Carries the provenance of a player's gear placement through the gear's first scheduled tick. */
public final class GnKineticsGearTickets {
    private static final int MAX_STAMPS = 256;
    private static final LinkedHashMap<Key, LaterTickPlacements.Stamp> STAMPS = new LinkedHashMap<>();

    private GnKineticsGearTickets() {
    }

    public static InteractionResult placed(BlockPlaceContext context, Supplier<InteractionResult> call) {
        PlacementBefore before = null;
        try {
            Block expected = context.getItemInHand().getItem() instanceof BlockItem item ? item.getBlock() : null;
            BlockPos first = context.getClickedPos().immutable();
            BlockPos second = first.relative(context.getClickedFace());
            Level level = context.getLevel();
            before = new PlacementBefore(expected, first, second, level.getBlockState(first), level.getBlockState(second));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:GnKineticsGearTickets.read", failure);
        }

        InteractionResult result = call.get();

        try {
            if (result == null || result == InteractionResult.FAIL || !result.consumesAction()
                    || before == null || before.expected() == null
                    || !(context.getLevel() instanceof ServerLevel level)
                    || !(context.getPlayer() instanceof ServerPlayer player)) {
                return result;
            }

            // The item's retry may have shifted the placement. Only one new gear can prove the origin.
            Block expected = before.expected();
            boolean placedAtFirst = !before.firstBefore().is(expected) && level.getBlockState(before.first()).is(expected);
            boolean placedAtSecond = !before.secondBefore().is(expected) && level.getBlockState(before.second()).is(expected);
            if (placedAtFirst == placedAtSecond) {
                return result;
            }

            BlockPos origin = placedAtFirst ? before.first() : before.second();
            Optional<LaterTickPlacements.Stamp> stamp = LaterTickPlacements.stamp(player, level, origin);
            if (stamp.isPresent()) {
                remember(level, origin, stamp.get());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:GnKineticsGearTickets.stamp", failure);
        }
        return result;
    }

    public static void tick(ServerLevel level, BlockPos pos, Runnable call) {
        LaterTickPlacements.Stamp stamp = null;
        try {
            stamp = take(level, pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:GnKineticsGearTickets.take", failure);
        }
        if (stamp == null) {
            call.run();
            return;
        }

        PlayerActionScopes.Scope scope = null;
        try {
            scope = PlayerActionScopes.openTicket(stamp, level, pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:GnKineticsGearTickets.open", failure);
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
            LaterTickPlacements.Stamp old = STAMPS.put(key(level, origin), stamp);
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
            return STAMPS.remove(key(level, pos));
        }
    }

    private static Key key(ServerLevel level, BlockPos pos) {
        return new Key(level.dimension().location(), pos.asLong());
    }

    private static void close(PlayerActionScopes.Scope scope) {
        if (scope != null) {
            try {
                scope.close();
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                failed("hook:GnKineticsGearTickets.close", failure);
            }
        }
    }

    private static void end(LaterTickPlacements.Stamp stamp) {
        try {
            PlayerActionScopes.endTicket(stamp);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:GnKineticsGearTickets.end", failure);
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.GNKINETICS, site, failure);
    }

    private record PlacementBefore(Block expected, BlockPos first, BlockPos second,
                                   BlockState firstBefore, BlockState secondBefore) {
    }

    private record Key(ResourceLocation dimension, long pos) {
    }
}
