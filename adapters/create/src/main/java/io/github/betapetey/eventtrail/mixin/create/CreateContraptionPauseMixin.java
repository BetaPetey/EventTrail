package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.simibubi.create.content.contraptions.StructureTransform;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * The blocks of a moving structure that Create sets back into the world or takes out of it, inside a player's click or
 * packet, aren't the player's own: whoever built the windmill placed them. The player's open action is paused for just
 * these two calls. It goes on right after them, also when Create throws.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.Contraption", remap = false)
public abstract class CreateContraptionPauseMixin {
    /** A structure is stopped or a train is taken apart: every block comes back. */
    @WrapMethod(method = "addBlocksToWorld(Lnet/minecraft/world/level/Level;"
            + "Lcom/simibubi/create/content/contraptions/StructureTransform;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$addBlocks(Level level, StructureTransform transform, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_CONTRAPTION_PAUSE, "hook:CreateContraptionPauseMixin.addBlocks", original,
                call -> {
                    boolean paused = PlayerActionScopes.suspendForChunkTask();
                    try {
                        call.call();
                    } finally {
                        if (paused) PlayerActionScopes.resume();
                    }
                }, level, transform);
    }

    /** A train is assembled at a station: every block is taken up. */
    @WrapMethod(method = "removeBlocksFromWorld(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$removeBlocks(Level level, BlockPos offset, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_CONTRAPTION_PAUSE, "hook:CreateContraptionPauseMixin.removeBlocks", original,
                call -> {
                    boolean paused = PlayerActionScopes.suspendForChunkTask();
                    try {
                        call.call();
                    } finally {
                        if (paused) PlayerActionScopes.resume();
                    }
                }, level, offset);
    }
}
