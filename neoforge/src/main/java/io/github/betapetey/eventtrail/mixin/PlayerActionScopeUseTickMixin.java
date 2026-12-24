package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.ItemStrikes;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-SCOPE-PAYLOAD (3): an item in use. {@code LivingEntity#updatingUsingItem} runs the item's {@code onUseTick} each
 * tick and, on the last one, {@code completeUsingItem} ({@code finishUsingItem}); {@code releaseUsingItem} runs its
 * {@code releaseUsing}. For a ServerPlayer using an item each call runs inside the player-action scope
 * ({@link PlayerActionScopes#openUseTick}, {@link PlayerActionScopes#openUseRelease}); a release inside
 * handlePlayerAction's scope joins that scope. Any other living entity runs unchanged with no scope.
 *
 * <p>The last hook tells {@link ItemStrikes} when the item's own {@code onUseTick} runs; the game's use event comes before
 * it. Without it only the kill line's item is missing, so it is not required.</p>
 */
@Mixin(LivingEntity.class)
abstract class PlayerActionScopeUseTickMixin {
    @WrapMethod(method = "updatingUsingItem()V", require = 1, expect = 1, allow = 1)
    private void eventtrail$useTickScope(Operation<Void> original) {
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openUseTick((LivingEntity) (Object) this)) {
            original.call();
        }
    }

    @WrapMethod(method = "releaseUsingItem()V", require = 1, expect = 1, allow = 1)
    private void eventtrail$useReleaseScope(Operation<Void> original) {
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openUseRelease((LivingEntity) (Object) this)) {
            original.call();
        }
    }

    @WrapOperation(
            method = "updateUsingItem(Lnet/minecraft/world/item/ItemStack;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;onUseTick(Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/world/entity/LivingEntity;I)V"),
            require = 0,
            expect = 1,
            allow = 1)
    private void eventtrail$ownUseTick(ItemStack stack, Level level, LivingEntity user, int remaining,
                                       Operation<Void> tick) {
        ItemStrikes.useTick(user, stack, () -> tick.call(stack, level, user, remaining));
    }
}
