package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-SCOPE-PAYLOAD (2): the one {@code AbstractContainerMenu#clickMenuButton(Player, int)} call of
 * {@code handleContainerButtonClick}, where a menu button the player clicked runs (after the game's own container id,
 * spectator and still-valid checks). A separate class, so the pinned call count of
 * {@link ServerGamePacketListenerImplMixin} is unchanged (the {@link PlayerActionScopeMoveVehicleMixin} precedent).
 * The guards are {@link PlayerActionScopes#openMenuButton}'s.
 */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class PlayerActionScopeButtonMixin {
    @WrapOperation(
            method = "handleContainerButtonClick("
                    + "Lnet/minecraft/network/protocol/game/ServerboundContainerButtonClickPacket;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;clickMenuButton("
                            + "Lnet/minecraft/world/entity/player/Player;I)Z"),
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$menuButtonScope(AbstractContainerMenu menu, Player player, int button,
                                               Operation<Boolean> original) {
        try (PlayerActionScopes.Scope scope = PlayerActionScopes.openMenuButton(player, menu, button)) {
            boolean accepted = original.call(menu, player, button);
            PlayerActionScopes.completeMenuButton(scope, accepted);
            return accepted;
        }
    }
}
