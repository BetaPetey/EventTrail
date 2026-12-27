package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.draconic.DraconicMeltdownBlasts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draconic #11 M: the meltdown's block-removal process, one explosion bracket per tick of removal. */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.lib.ExplosionHelper$RemovalProcess", remap = false)
abstract class DraconicMeltdownRemovalMixin {
    @Unique
    private DraconicMeltdownBlasts.Tag eventtrail$tag;

    @Inject(method = "<init>", at = @At("RETURN"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$built(CallbackInfo ci) {
        HookGuard.observe(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownRemovalMixin.built",
                () -> eventtrail$tag = DraconicMeltdownBlasts.removalBuilt());
    }

    @WrapMethod(method = "updateProcess()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$removalTick(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownRemovalMixin.removalTick", original,
                once -> DraconicMeltdownBlasts.removalTick(eventtrail$tag, () -> {
                    once.call();
                    return null;
                }));
    }
}
