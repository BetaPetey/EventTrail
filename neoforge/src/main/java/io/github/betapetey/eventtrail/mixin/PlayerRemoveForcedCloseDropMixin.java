package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/**
 * deathdrop-fix-01 (Owner 3:40 AM, 4:03 AM and 4:47 AM 11-28): Player.remove, which PlayerList.respawn,
 * PlayerList.remove and a dimension change (ServerPlayer.changeDimension and showEndCredits, CHANGED_DIMENSION) reach
 * through removePlayerImmediately, runs the inventory menu's removed() (its carried stack and its crafting grid) before
 * doCloseContainer, with the player already removed, so every leftover falls. The whole call is one drop window; the
 * nested doCloseContainer joins it. The window opens while PlayerList still holds this object under its UUID, so its
 * actor is captured here. The take on the cursor is published here when it already falls (a full inventory), and
 * otherwise by the nested close, which runs after the removal: once either way, before the drop.
 */
@Mixin(Player.class)
abstract class PlayerRemoveForcedCloseDropMixin {
    @WrapMethod(
            method = "remove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$recordForcedRemoveDrops(Entity.RemovalReason reason, Operation<Void> original) {
        if (!((Object) this instanceof ServerPlayer self)) {
            original.call(reason);
            return;
        }
        UniversalContainerTracker.publishHeldTakeBeforeForcedClose(self);
        NeoForgeItemDropAuditBridge.Boundary boundary = NeoForgeItemDropAuditBridge.beginForcedCloseDrop(self);
        boolean completedNormally = false;
        try {
            original.call(reason);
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
