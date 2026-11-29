package io.github.betapetey.eventtrail.mixin.integrated;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.IntegratedDynamicsPartPlacement;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.UseOnContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

/**
 * SA-integrated-parts (build-plan :1796, Owner Q24's rule): an Integrated Dynamics part put onto a cable that is
 * already there ({@code ItemPart.useOn}, every part item's placement). The mod's call runs exactly once through
 * {@link HookGuard} ({@link IntegratedDynamicsPartPlacement#around}).
 */
@Pseudo
@Mixin(targets = "org.cyclops.integrateddynamics.core.item.ItemPart", remap = false)
public abstract class IntegratedPartPlacementMixin {
    @Unique
    private static final String PLACEMENT_SITE = "hook:IntegratedPartPlacementMixin.partPlacement";

    @WrapMethod(
            method = "useOn(Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$partPlacement(UseOnContext context, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.PARTS_INTEGRATED_DYNAMICS_PLACE, PLACEMENT_SITE, original,
                once -> IntegratedDynamicsPartPlacement.around(AdapterKey.PARTS_INTEGRATED_DYNAMICS_PLACE,
                        PLACEMENT_SITE, once, (Object) this, context),
                context);
    }
}
