package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * GF-SCOPE-PAYLOAD (3): an item in use. {@code LivingEntity#updatingUsingItem} runs the item's {@code onUseTick} each
 * tick and, on the last one, {@code completeUsingItem} ({@code finishUsingItem}); {@code releaseUsingItem} runs its
 * {@code releaseUsing}. For a ServerPlayer using an item each call runs inside the player-action scope
 * ({@link PlayerActionScopes#openUseTick}, {@link PlayerActionScopes#openUseRelease}); a release inside
 * handlePlayerAction's scope joins that scope. Any other living entity runs unchanged with no scope.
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
}
