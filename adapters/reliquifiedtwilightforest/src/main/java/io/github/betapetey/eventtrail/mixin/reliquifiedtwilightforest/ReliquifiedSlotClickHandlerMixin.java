package io.github.betapetey.eventtrail.mixin.reliquifiedtwilightforest;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.reliquifiedtwilightforest.ReliquifiedSlotClickProof;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "it.hurts.octostudios.reliquified_twilight_forest.handler.BundleLikeEventHandler", remap = false)
abstract class ReliquifiedSlotClickHandlerMixin {
    @Inject(method = "onSlotClick(Lit/hurts/sskirillss/relics/api/events/common/ContainerSlotClickEvent;)V",
            at = @At("TAIL"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$finished(CallbackInfo ci) {
        HookGuard.observe(AdapterKey.RELIQUIFIED_TWILIGHT_FOREST, "hook:ReliquifiedSlotClickHandlerMixin.finished",
                () -> ReliquifiedSlotClickProof.finished());
    }
}
