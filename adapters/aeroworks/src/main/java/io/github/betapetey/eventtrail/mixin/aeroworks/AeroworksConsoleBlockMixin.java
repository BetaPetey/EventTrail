package io.github.betapetey.eventtrail.mixin.aeroworks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.aeroworks.AeroworksDirectActions;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.mred231.aeroworks.content.controls.console.ConsoleBlock", remap = false)
abstract class AeroworksConsoleBlockMixin {
    @WrapMethod(method = "onWrenched(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$wrenched(BlockState state, UseOnContext context,
                                                  Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleBlockMixin.wrenched", original,
                once -> AeroworksDirectActions.wrenched(context, once::call), state, context);
    }

    @WrapMethod(method = "giveOrDrop(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$giveOrDrop(Player player, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleBlockMixin.giveOrDrop", original,
                once -> AeroworksDirectActions.given(player, stack, once::call), player, stack);
    }
}
