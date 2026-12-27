package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Several Rope Pulleys can hold one load. When a player breaks the leading one, each of the others sets its own ropes
 * and magnet, in Create's code and outside {@link CreateContraptionPauseMixin}'s two calls. They aren't the player's.
 */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity", remap = false)
public abstract class CreatePulleyPauseMixin {
    @WrapMethod(method = "disassemble()V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$disassemble(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_CONTRAPTION_PAUSE, "hook:CreatePulleyPauseMixin.disassemble", original, call -> {
            boolean paused = PlayerActionScopes.suspendForChunkTask();
            try {
                call.call();
            } finally {
                if (paused) PlayerActionScopes.resume();
            }
        });
    }
}
