package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * deathdrop-fix-01 (Owner 3:40 AM, 4:03 AM and 4:47 AM 11-28): every server menu close (a close packet, the tick's
 * stillValid check, a mod's or command's closeContainer, Player.remove for a death, a disconnect or a dimension change)
 * runs ServerPlayer.doCloseContainer, whose menu removed() puts the carried stack and the menu's returned items on the
 * ground through Player.drop: all of them when the player is not alive or has disconnected, and on a live close what
 * the inventory cannot take. Whatever closed the screen, a take still on the cursor that falls is published first;
 * then the drop window records each toss as a plain drop by that player.
 */
@Mixin(ServerPlayer.class)
abstract class ServerPlayerForcedCloseDropMixin {
    @WrapMethod(
            method = "doCloseContainer()V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$recordForcedCloseDrops(Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        UniversalContainerTracker.publishHeldTakeBeforeForcedClose(self);
        NeoForgeItemDropAuditBridge.Boundary boundary = NeoForgeItemDropAuditBridge.beginForcedCloseDrop(self);
        boolean completedNormally = false;
        try {
            original.call();
            completedNormally = true;
        } finally {
            if (completedNormally) {
                NeoForgeItemDropAuditBridge.finish(boundary);
            } else {
                NeoForgeItemDropAuditBridge.abort(boundary);
            }
        }
    }
}
