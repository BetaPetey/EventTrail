package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateBracketActions;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** The three blocks whose wrench click first takes the bracket off; every cogwheel is the first one's subclass. */
@Pseudo
@Mixin(targets = {
        "com.simibubi.create.content.kinetics.simpleRelays.AbstractSimpleShaftBlock",
        "com.simibubi.create.content.fluids.pipes.FluidPipeBlock",
        "com.simibubi.create.content.fluids.pipes.GlassFluidPipeBlock"}, remap = false)
public abstract class CreateBracketWrenchMixin {
    @WrapMethod(method = "onWrenched(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$wrench(BlockState state, UseOnContext context,
            Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateBracketWrenchMixin.wrench", original,
                call -> CreateBracketActions.click(context, call::call), state, context);
    }
}
