package io.github.betapetey.eventtrail.mixin.createoreexcavation;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createoreexcavation.CreateOreExcavationDrillActions;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class CreateOreExcavationPlayerPacketMixin {
    @Shadow public ServerPlayer player;

    @WrapMethod(method = "handleUseItemOn(Lnet/minecraft/network/protocol/game/ServerboundUseItemOnPacket;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$drillUse(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_ORE_EXCAVATION, "hook:CreateOreExcavationPlayerPacketMixin.drillUse", original,
                once -> {
                    var scope = CreateOreExcavationDrillActions.beginPacket(player, packet.getHitResult().getBlockPos(),
                            packet.getHand());
                    boolean completed = false;
                    try {
                        once.call();
                        completed = true;
                    } finally {
                        CreateOreExcavationDrillActions.finishPacket(scope, completed);
                    }
                }, packet);
    }
}
