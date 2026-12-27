package io.github.betapetey.eventtrail.mixin.createmobspawners;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createmobspawners.CreateMobSpawnersActions;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class CreateMobSpawnersPlayerPacketMixin {
    @Shadow public ServerPlayer player;

    @WrapMethod(method = "handleUseItemOn(Lnet/minecraft/network/protocol/game/ServerboundUseItemOnPacket;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$spawnerUse(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersPlayerPacketMixin.spawnerUse", original,
                once -> {
                    var scope = CreateMobSpawnersActions.beginPacket(
                            player, packet.getHitResult().getBlockPos(), packet.getHand());
                    boolean completed = false;
                    try {
                        once.call();
                        completed = true;
                    } finally {
                        CreateMobSpawnersActions.finishPacket(scope, completed);
                    }
                }, packet);
    }
}
