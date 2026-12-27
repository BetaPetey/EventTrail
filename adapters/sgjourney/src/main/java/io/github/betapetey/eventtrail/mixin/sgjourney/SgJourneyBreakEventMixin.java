package io.github.betapetey.eventtrail.mixin.sgjourney;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.sgjourney.SgJourneyCoverActions;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "net.povstalec.sgjourney.common.events.ForgeEvents", remap = false)
abstract class SgJourneyBreakEventMixin {
    @WrapMethod(method = "onBlockBreak(Lnet/neoforged/neoforge/event/level/BlockEvent$BreakEvent;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$mined(BlockEvent.BreakEvent event, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SGJOURNEY, "hook:SgJourneyBreakEventMixin.mined", original,
                once -> SgJourneyCoverActions.mine(event, once::call), event);
    }
}
