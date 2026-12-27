package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.draconic.DraconicMeltdownBlasts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draconic #11 M: the explosion helper the detonation builds. It keeps the meltdown's tag, hands it to the removal
 * process its finish() builds, and wraps each block removal (the chunk-section write and the level's removeBlock).
 */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.lib.ExplosionHelper", remap = false)
abstract class DraconicMeltdownHelperMixin {
    @Unique
    private DraconicMeltdownBlasts.Tag eventtrail$tag;

    @Inject(method = "<init>(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)V",
            at = @At("RETURN"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$built(ServerLevel level, BlockPos start, CallbackInfo ci) {
        HookGuard.observe(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownHelperMixin.built",
                () -> eventtrail$tag = DraconicMeltdownBlasts.helperBuilt(level, start));
    }

    @WrapMethod(method = "finish()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$finish(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownHelperMixin.finish", original,
                once -> DraconicMeltdownBlasts.finishing(eventtrail$tag, () -> {
                    once.call();
                    return null;
                }));
    }

    @WrapMethod(method = "removeBlock(Lnet/minecraft/core/BlockPos;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$removeBlock(BlockPos position, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownHelperMixin.removeBlock", original,
                once -> DraconicMeltdownBlasts.removeBlock(eventtrail$tag, position, () -> {
                    once.call();
                    return null;
                }), position);
    }
}
