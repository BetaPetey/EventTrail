package io.github.betapetey.eventtrail.mixin.aeroworks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.aeroworks.AeroworksDirectActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.mred231.aeroworks.content.controls.console.ConsoleBlockEntity", remap = false)
abstract class AeroworksConsoleEntityMixin {
    @WrapMethod(method = "mount(ILnet/minecraft/world/item/ItemStack;)Z", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$mount(int socket, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleEntityMixin.mount", original,
                once -> AeroworksDirectActions.mount((BlockEntity) (Object) this, stack, once::call), socket, stack);
    }

    @WrapMethod(method = "attachHead(ILjava/lang/String;Lnet/minecraft/world/item/ItemStack;)Z",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$attachHead(int socket, String subPath, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleEntityMixin.attachHead", original,
                once -> AeroworksDirectActions.attachHead((BlockEntity) (Object) this, stack, once::call),
                socket, subPath, stack);
    }

    @WrapOperation(method = "mount(ILnet/minecraft/world/item/ItemStack;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/Block;popResource(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$spillMount(Level level, BlockPos pos, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleEntityMixin.spillMount", original,
                once -> AeroworksDirectActions.spilled(level, pos, stack, once::call), level, pos, stack);
    }

    @WrapOperation(method = "attachHead(ILjava/lang/String;Lnet/minecraft/world/item/ItemStack;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/Block;popResource(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$spillAttach(Level level, BlockPos pos, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AEROWORKS, "hook:AeroworksConsoleEntityMixin.spillAttach", original,
                once -> AeroworksDirectActions.spilled(level, pos, stack, once::call), level, pos, stack);
    }
}
