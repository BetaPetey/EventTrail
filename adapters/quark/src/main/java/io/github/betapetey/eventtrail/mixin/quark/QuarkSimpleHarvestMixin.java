package io.github.betapetey.eventtrail.mixin.quark;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.IEventBus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Binds Quark's player click, the post-event target and the actual crop reset. */
@Pseudo
@Mixin(targets = "org.violetmoon.quark.content.tweaks.module.SimpleHarvestModule", remap = false)
abstract class QuarkSimpleHarvestMixin {
    private static final String eventtrail$CLICK = "click(Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/phys/BlockHitResult;)Z";
    private static final String eventtrail$TRY = "tryHarvestOrClickCrop(Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;"
            + "Lnet/minecraft/world/InteractionHand;Z)Z";
    private static final String eventtrail$HARVEST = "harvestAndReplant(Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/InteractionHand;)Z";

    @WrapMethod(method = eventtrail$CLICK, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$click(Player player, InteractionHand hand, BlockPos position, BlockHitResult hit,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSimpleHarvestMixin.click", original,
                once -> PlayerActionScopes.observeQuarkHarvestClick(player, hand, position, hit, once::call),
                player, hand, position, hit);
    }

    // Inspect the event after its listeners ran, before Quark reads its target and selects a candidate.
    @WrapOperation(method = eventtrail$TRY, at = @At(value = "INVOKE",
            target = "Lnet/neoforged/bus/api/IEventBus;post(Lnet/neoforged/bus/api/Event;)Lnet/neoforged/bus/api/Event;"),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static Event eventtrail$target(IEventBus bus, Event event, Operation<Event> original, Level level,
            BlockPos position, LivingEntity actor, InteractionHand hand) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSimpleHarvestMixin.target", original,
                once -> PlayerActionScopes.observeQuarkHarvestTarget(level, position, actor, hand, event, once::call),
                bus, event);
    }

    @WrapOperation(method = eventtrail$HARVEST, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;)Z", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$reset(Level level, BlockPos position, BlockState reset, Operation<Boolean> original,
            Level harvestLevel, BlockPos harvestPosition, BlockState candidate, LivingEntity actor, InteractionHand hand) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSimpleHarvestMixin.reset", original,
                once -> PlayerActionScopes.observeQuarkHarvestReset(level, position, reset, candidate, actor, hand,
                        once::call),
                level, position, reset);
    }
}
