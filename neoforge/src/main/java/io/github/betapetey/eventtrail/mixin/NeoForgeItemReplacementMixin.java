package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.ReplacedToss;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.common.NeoForgeEventHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Follows a thrown item through NeoForge's swap of its ground entity for the item's own one. Optional: on a NeoForge
 * without one of the two calls the server starts all the same, and such a throw has no row.
 */
@Mixin(value = NeoForgeEventHandler.class, remap = false)
abstract class NeoForgeItemReplacementMixin {
    @WrapOperation(
            method = "onEntityJoinWorld(Lnet/neoforged/neoforge/event/entity/EntityJoinLevelEvent;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/Item;createEntity("
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/Entity;"
                    + "Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/entity/Entity;", remap = false),
            remap = false,
            require = 0,
            expect = 0,
            allow = 1)
    private Entity eventtrail$createReplacement(
            Item item, Level level, Entity joining, ItemStack stack, Operation<Entity> original) {
        return ReplacedToss.create(joining, stack, () -> original.call(item, level, joining, stack));
    }

    @WrapOperation(
            method = "onEntityJoinWorld(Lnet/neoforged/neoforge/event/entity/EntityJoinLevelEvent;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/thread/BlockableEventLoop;tell("
                    + "Ljava/lang/Runnable;)V", remap = false),
            remap = false,
            require = 0,
            expect = 0,
            allow = 1)
    private void eventtrail$queueReplacement(
            BlockableEventLoop<?> queue, Runnable task, Operation<Void> original) {
        original.call(queue, ReplacedToss.queue(task));
    }
}
