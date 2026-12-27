package io.github.betapetey.eventtrail.mixin.gnkinetics;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.gnkinetics.GnKineticsGearTickets;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.BlockPlaceContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = {
        "dev.lopyluna.gnkinetics.content.blocks.kinetics.planetary_gear.PlanetaryGearItem",
        "dev.lopyluna.gnkinetics.content.blocks.kinetics.ring_gear.RingGearItem"
}, remap = false)
abstract class GnKineticsGearItemMixin {
    @WrapMethod(method = "place(Lnet/minecraft/world/item/context/BlockPlaceContext;)"
            + "Lnet/minecraft/world/InteractionResult;", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$placed(BlockPlaceContext context, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.GNKINETICS, "hook:GnKineticsGearItemMixin.placed", original,
                once -> GnKineticsGearTickets.placed(context, once::call), context);
    }
}
