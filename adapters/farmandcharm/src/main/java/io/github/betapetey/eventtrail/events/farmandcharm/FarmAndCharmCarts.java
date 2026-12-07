package io.github.betapetey.eventtrail.events.farmandcharm;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.platform.LaterTickPlacements;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.function.BooleanSupplier;

/** Attributes a pulled cart's work through the shared scope and its queued seed through the shared sow permit. */
public final class FarmAndCharmCarts {
    private FarmAndCharmCarts() {
    }

    public static void pulled(Object self, Runnable call) {
        PlayerActionScopes.Scope scope = null;
        try {
            if (self instanceof Entity cart && self instanceof FarmAndCharmCartAccess access
                    && access.eventtrail$farmAndCharmPulling() instanceof ServerPlayer puller) {
                scope = PlayerActionScopes.openPulled(cart, puller);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:FarmAndCharmCarts.open", failure);
        }
        try {
            call.run();
        } finally {
            if (scope != null) {
                try {
                    scope.close();
                } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                    failed("hook:FarmAndCharmCarts.close", failure);
                }
            }
        }
    }

    public static boolean queued(Object self, Object element, BooleanSupplier add) {
        boolean added = add.getAsBoolean();
        try {
            if (added && self instanceof Entity cart && element instanceof FarmAndCharmSowAccess sow) {
                LaterTickPlacements.permitPulled(element, cart, cart.level(),
                        sow.eventtrail$farmAndCharmSowPos(), sow.eventtrail$farmAndCharmSowState());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:FarmAndCharmCarts.queue", failure);
        }
        return added;
    }

    public static boolean planted(Object self, List<?> pending, Level level, BlockPos pos, BlockState state,
                                  BooleanSupplier set) {
        if (!(self instanceof Entity cart)) {
            return set.getAsBoolean();
        }
        Object sow = null;
        try {
            sow = matchingSow(pending, pos, state);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("hook:FarmAndCharmCarts.findSow", failure);
        }
        return sow == null ? set.getAsBoolean() : LaterTickPlacements.setPermitted(sow, cart, level, pos, state, set);
    }

    private static Object matchingSow(List<?> pending, BlockPos pos, BlockState state) {
        Object match = null;
        for (Object element : pending) {
            if (element instanceof FarmAndCharmSowAccess access
                    && access.eventtrail$farmAndCharmSowPos() == pos
                    && access.eventtrail$farmAndCharmSowState() == state) {
                if (match != null) {
                    return null;
                }
                match = element;
            }
        }
        return match;
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.FARM_AND_CHARM, site, failure);
    }
}
