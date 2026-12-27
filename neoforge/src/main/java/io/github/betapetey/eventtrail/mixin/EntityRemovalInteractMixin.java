package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.EntityRemovalKills;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * GF-ENTITYREMOVAL: the player's own entity packet. An attack packet marks the one attack the attack frame may open
 * for (bound B2); an interaction packet opens the interaction frame (KILLED only). A separate class, so the pinned
 * shapes of {@link PlayerActionScopeInteractMixin} and {@link ServerGamePacketListenerImplMixin} are unchanged.
 */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class EntityRemovalInteractMixin {
    @Shadow
    public ServerPlayer player;

    @WrapMethod(
            method = "handleInteract(Lnet/minecraft/network/protocol/game/ServerboundInteractPacket;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$entityRemovalPacket(ServerboundInteractPacket packet, Operation<Void> original) {
        try (EntityRemovalKills.Scope scope = EntityRemovalKills.openInteractPacket(this.player, packet)) {
            original.call(packet);
        }
    }
}
