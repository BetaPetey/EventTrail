package io.github.betapetey.eventtrail.mixin.createsubmarine;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.submarine.CreateSubmarineMineBlasts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.maxenonyme.createsubmarine.submarine.block.entity.UnderwaterMineBlockEntity", remap = false)
abstract class CreateSubmarineMineMixin {
    @WrapMethod(method = "explode(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/server/level/ServerLevel;Lorg/joml/Vector3d;Ldev/ryanhcode/sable/companion/SubLevelAccess;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$mineBlast(Level level, BlockPos pos, ServerLevel serverLevel, Vector3d worldCenter,
            SubLevelAccess submarine, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_SUBMARINE, "hook:CreateSubmarineMineMixin.mineBlast", original,
                once -> CreateSubmarineMineBlasts.blast(serverLevel,
                        CreateSubmarineMineBlasts.center(worldCenter.x, worldCenter.y, worldCenter.z), () -> {
                            once.call();
                            return null;
                        }),
                level, pos, serverLevel, worldCenter, submarine);
    }

    @WrapOperation(method = "explode", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;removeBlock(Lnet/minecraft/core/BlockPos;Z)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$mineRemoval(Level level, BlockPos position, boolean moving,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.CREATE_SUBMARINE, "hook:CreateSubmarineMineMixin.mineRemoval", original,
                once -> CreateSubmarineMineBlasts.removal(level, position, once::call),
                level, position, moving);
    }

    @WrapOperation(method = "launchBlock", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;removeBlock(Lnet/minecraft/core/BlockPos;Z)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$launchRemoval(Level level, BlockPos position, boolean moving,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.CREATE_SUBMARINE, "hook:CreateSubmarineMineMixin.launchRemoval", original,
                once -> CreateSubmarineMineBlasts.removal(level, position, once::call),
                level, position, moving);
    }
}
