package io.github.betapetey.eventtrail.mixin.transferlabels;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.transferlabels.TransferLabelsRemovals;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Brackets the server's start-dig packet to identify the player who initiated a label removal. */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class TransferLabelsPlayerPacketMixin {
    @Shadow public ServerPlayer player;

    @WrapMethod(method = "handlePlayerAction(Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$labelDig(ServerboundPlayerActionPacket packet, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TRANSFER_LABELS, "hook:TransferLabelsPlayerPacketMixin.labelDig", original, once -> {
            if (!TransferLabelsRemovals.isLabelDig(packet.getAction())) {
                once.call();
                return;
            }
            var scope = TransferLabelsRemovals.beginPacket(player);
            try {
                once.call();
            } finally {
                TransferLabelsRemovals.finishPacket(scope);
            }
        }, packet);
    }
}
