package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.ItemFinish;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlacementAuditBridge;
import io.github.betapetey.eventtrail.events.platform.OwnDeathRoutine;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.neoforged.neoforge.common.CommonHooks;
import org.spongepowered.asm.mixin.Mixin;

/** Verifies final world outcomes for placement and explicit item-discard hooks, and the death event's final answer. */
@Mixin(value = CommonHooks.class, remap = false)
abstract class CommonHooksMixin {
    @WrapMethod(
            method = "onPlayerTossEvent("
                    + "Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/item/ItemStack;Z)"
                    + "Lnet/minecraft/world/entity/item/ItemEntity;",
            remap = false,
            require = 1,
            expect = 1,
            allow = 1)
    private static ItemEntity eventtrail$observeWorldAdmittedItemDrop(
            Player player,
            ItemStack stack,
            boolean includeThrowerName,
            Operation<ItemEntity> original) {
        NeoForgeItemDropAuditBridge.observeTossCandidate(player, stack);
        // fu324-dropwin-01: a toss that throws still closes its candidate (the throw passes on unchanged), so code
        // that catches it inside a drop window does not leave the window's later tosses looking nested in it.
        boolean returned = false;
        try {
            ItemEntity entity = original.call(player, stack, includeThrowerName);
            returned = true;
            NeoForgeItemDropAuditBridge.observeTossResult(player, entity);
            return entity;
        } finally {
            if (!returned) {
                NeoForgeItemDropAuditBridge.observeTossFailure(player);
            }
        }
    }

    /**
     * Read only: a mob's own copy of die() asks here too. Its cancelled death is no kill, and its accepted one is the kill of
     * the hit around it ({@link ItemFinish}, {@link OwnDeathRoutine}).
     */
    @WrapMethod(
            method = "onLivingDeath("
                    + "Lnet/minecraft/world/entity/LivingEntity;"
                    + "Lnet/minecraft/world/damagesource/DamageSource;)Z",
            remap = false,
            require = 1,
            expect = 1,
            allow = 1)
    private static boolean eventtrail$observeDeathDecision(
            LivingEntity victim,
            DamageSource source,
            Operation<Boolean> original) {
        boolean canceled = original.call(victim, source);
        ItemFinish.deathDecided(victim, canceled);
        OwnDeathRoutine.deathDecided(victim, source, canceled);
        return canceled;
    }

    @WrapMethod(
            method = "onPlaceItemIntoWorld("
                    + "Lnet/minecraft/world/item/context/UseOnContext;)"
                    + "Lnet/minecraft/world/InteractionResult;",
            remap = false,
            require = 1,
            expect = 1,
            allow = 1)
    private static InteractionResult eventtrail$verifyCommittedPlacement(
            UseOnContext context,
            Operation<InteractionResult> original) {
        NeoForgePlacementAuditBridge.Boundary boundary =
                NeoForgePlacementAuditBridge.begin(context);
        InteractionResult result = null;
        boolean completedNormally = false;
        try {
            result = original.call(context);
            completedNormally = true;
            return result;
        } finally {
            if (completedNormally) {
                NeoForgePlacementAuditBridge.finish(boundary, result);
            } else {
                NeoForgePlacementAuditBridge.abort(boundary);
            }
        }
    }
}
