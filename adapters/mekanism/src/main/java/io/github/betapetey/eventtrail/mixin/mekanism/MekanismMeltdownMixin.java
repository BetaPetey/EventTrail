package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.mekanism.MekanismMeltdownBlasts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.BiConsumer;

@Pseudo
@Mixin(targets = "mekanism.common.lib.radiation.Meltdown", remap = false)
abstract class MekanismMeltdownMixin {
    @WrapMethod(
            method = "createExplosion(Lnet/minecraft/server/level/ServerLevel;DDDFZ"
                    + "Lnet/minecraft/world/level/Explosion$BlockInteraction;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$meltdownBlast(ServerLevel level, double x, double y, double z, float radius,
                                          boolean fire, Explosion.BlockInteraction interaction,
                                          Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MEKANISM_MELTDOWN, "hook:MekanismMeltdownMixin.meltdownBlast", original,
                once -> MekanismMeltdownBlasts.blast(level, () -> {
                    once.call();
                    return null;
                }), level, x, y, z, radius, fire, interaction);
    }

    @WrapOperation(
            method = "createExplosion",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;onExplosionHit"
                            + "(Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/level/Explosion;"
                            + "Ljava/util/function/BiConsumer;)V",
                    remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$meltdownHit(BlockState state, Level level, BlockPos position, Explosion explosion,
                                        BiConsumer<ItemStack, BlockPos> drops, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MEKANISM_MELTDOWN, "hook:MekanismMeltdownMixin.meltdownHit", original,
                once -> MekanismMeltdownBlasts.hit(level, position, explosion, () -> {
                    once.call();
                    return null;
                }), state, level, position, explosion, drops);
    }
}
