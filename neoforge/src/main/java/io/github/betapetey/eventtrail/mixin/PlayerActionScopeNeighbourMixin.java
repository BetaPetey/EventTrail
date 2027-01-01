package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-SCOPE mask: a neighbour-changed callback of any block other than the clicked one suspends the observer (a lever
 * reaching TNT, a mod machine reacting to a redstone change). Shape updates are never masked: a survival break
 * removes a door's or bed's partner half through one (lead ruling p2gf-5 #2). The second hook masks nothing, either: it
 * only tells the scope that a block asked for another shape by itself, so that a stem beside a harvested melon isn't
 * taken for something the player placed.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
abstract class PlayerActionScopeNeighbourMixin {
    @WrapMethod(
            method = "handleNeighborChanged(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/BlockPos;Z)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$maskNeighbourUpdate(
            Level level,
            BlockPos position,
            Block neighbour,
            BlockPos from,
            boolean movedByPiston,
            Operation<Void> original) {
        boolean suspended = PlayerActionScopes.suspendForNeighbourUpdate(level, position);
        // GF-LAUNCH: a neighbour callback inside a projectile's tick or a bolt's strike is not the launch's own work.
        boolean launchSuspended = NeoForgeLaunchEvidence.suspendBracket();
        try {
            original.call(level, position, neighbour, from, movedByPiston);
        } finally {
            if (launchSuspended) NeoForgeLaunchEvidence.resumeBracket();
            if (suspended) PlayerActionScopes.resume();
        }
    }

    /** Runs for every shape update of the game, so nothing is made here, and an unchanged block costs one comparison. */
    @ModifyReturnValue(
            method = "updateShape(Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"),
            require = 1,
            expect = 1,
            allow = 1)
    private BlockState eventtrail$noteTurn(
            BlockState shape,
            Direction side,
            BlockState neighbour,
            LevelAccessor level,
            BlockPos position,
            BlockPos neighbourPosition) {
        BlockState now = (BlockState) (Object) this;
        if (shape != now) PlayerActionScopes.turnsInto(level, position, now, shape);
        return shape;
    }
}
