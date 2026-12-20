package io.github.betapetey.eventtrail.mixin.mcjtylib;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "mcjty.lib.blocks.BaseBlock", remap = false)
public abstract class McjtylibModuleInstallMixin {
    @WrapOperation(method = "handleModule(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/phys/BlockHitResult;)Z",
            at = @At(value = "INVOKE", target = "Lmcjty/lib/varia/ModuleTools;installModule("
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/core/BlockPos;II)Z"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$installModule(Player actor, ItemStack stack, InteractionHand hand, BlockPos position,
                                              int first, int last, Operation<Boolean> original) {
        // This invocation is reached only after BaseBlock checks the clicked device's native module predicate.
        return HookGuard.wrap(AdapterKey.MCJTYLIB_MODULE_INSTALL, "hook:McjtylibModuleInstallMixin.installModule",
                original, call -> PlayerActionScopes.observeModuleInstall(actor, stack, hand, position, first, last,
                        call::call),
                actor, stack, hand, position, first, last);
    }
}
