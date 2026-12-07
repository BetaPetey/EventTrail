package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * GF-MENUBUTTON: the tracker's bracket for the one clickMenuButton call in handleContainerButtonClick.
 * Like PlayerActionScopeButtonMixin and PlayerActionScopeMoveVehicleMixin, it uses a separate class to
 * preserve the existing hook's pins. The capture and scope work independently in either wrap order.
 */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class MenuButtonCaptureMixin {
    @WrapOperation(
            method = "handleContainerButtonClick("
                    + "Lnet/minecraft/network/protocol/game/ServerboundContainerButtonClickPacket;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;clickMenuButton("
                            + "Lnet/minecraft/world/entity/player/Player;I)Z"),
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$menuButtonCapture(AbstractContainerMenu menu, Player player, int button,
                                                  Operation<Boolean> original) {
        UniversalContainerTracker.ActionToken token = UniversalContainerTracker.beforeMenuButton(player, menu);
        boolean clicked;
        try {
            clicked = original.call(menu, player, button);
        } catch (Throwable failure) {
            UniversalContainerTracker.menuActionFailed(token);
            throw failure;
        }
        UniversalContainerTracker.afterMenuButton(player, menu, token);
        return clicked;
    }
}
