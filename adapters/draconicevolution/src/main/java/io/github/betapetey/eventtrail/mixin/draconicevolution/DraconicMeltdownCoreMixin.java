package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.draconic.DraconicMeltdownBlasts;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draconic #11 M: the reactor core's meltdown (its detonation and its own block removal) and, M2, the component break
 * that set it BEYOND_HOPE (whose player the meltdown's rows name).
 */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.blocks.reactor.tileentity.TileReactorCore", remap = false)
abstract class DraconicMeltdownCoreMixin {
    @WrapMethod(method = "updateCriticalState()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$criticalState(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownCoreMixin.criticalState", original,
                once -> DraconicMeltdownBlasts.criticalState((BlockEntity) (Object) this, () -> {
                    once.call();
                    return null;
                }));
    }

    @WrapOperation(method = "updateCriticalState()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;removeBlock(Lnet/minecraft/core/BlockPos;Z)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$coreRemoval(Level level, BlockPos position, boolean moving,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownCoreMixin.coreRemoval",
                original, once -> DraconicMeltdownBlasts.coreRemoval(level, position, once::call),
                level, position, moving);
    }

    // M2: componentBroken (a component removed from a formed reactor) sets BEYOND_HOPE above 2000 C. Its first
    // argument is a Draconic type, so the handlers take only the CallbackInfo. TAIL is its last return (offset 214);
    // the early return at offset 23 (already BEYOND_HOPE or no structure) never reaches it.

    @Inject(method = "componentBroken(Lcom/brandon3055/draconicevolution/blocks/reactor/tileentity/"
            + "TileReactorComponent;Lnet/minecraft/core/Direction;)V", at = @At("HEAD"), remap = false, require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$componentBreaking(CallbackInfo ci) {
        HookGuard.observe(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownCoreMixin.componentBreaking",
                () -> DraconicMeltdownBlasts.componentBreaking((BlockEntity) (Object) this));
    }

    @Inject(method = "componentBroken(Lcom/brandon3055/draconicevolution/blocks/reactor/tileentity/"
            + "TileReactorComponent;Lnet/minecraft/core/Direction;)V", at = @At("TAIL"), remap = false, require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$componentBroken(CallbackInfo ci) {
        HookGuard.observe(AdapterKey.DRACONIC_REACTOR_MELTDOWN, "hook:DraconicMeltdownCoreMixin.componentBroken",
                () -> DraconicMeltdownBlasts.componentBroken((BlockEntity) (Object) this));
    }
}
