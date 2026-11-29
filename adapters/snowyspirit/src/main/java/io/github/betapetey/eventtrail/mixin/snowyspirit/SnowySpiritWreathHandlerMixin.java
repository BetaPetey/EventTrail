package io.github.betapetey.eventtrail.mixin.snowyspirit;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.snowyspirit.SnowySpiritWreathActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "net.mehvahdjukaar.snowyspirit.common.wreath.WreathHandler", remap = false)
abstract class SnowySpiritWreathHandlerMixin {
    @WrapMethod(method = "onRightClickBlock(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/InteractionResult;",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static InteractionResult eventtrail$wreathUse(Player player, Level level, ItemStack stack, BlockPos pos,
                                                         Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.SNOWY_SPIRIT, "hook:SnowySpiritWreathHandlerMixin.wreathUse", original,
                once -> {
                    var interaction = SnowySpiritWreathActions.beginInteraction(player, level, stack, pos);
                    boolean consumed = false;
                    try {
                        InteractionResult result = once.call();
                        consumed = result != null && result.consumesAction();
                    } finally {
                        SnowySpiritWreathActions.finishInteraction(interaction, consumed);
                    }
                }, player, level, stack, pos);
    }

    @WrapMethod(method = "placeWreathOnDoor(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Level;)Z",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$wreathPlaced(BlockPos pos, Level level, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SNOWY_SPIRIT, "hook:SnowySpiritWreathHandlerMixin.wreathPlaced", original,
                once -> SnowySpiritWreathActions.placed(pos, level, once::call), pos, level);
    }
}
