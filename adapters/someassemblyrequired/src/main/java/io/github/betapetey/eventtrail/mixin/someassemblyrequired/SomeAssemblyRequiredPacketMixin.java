package io.github.betapetey.eventtrail.mixin.someassemblyrequired;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.adapters.someassemblyrequired.SomeAssemblyRequiredActions;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class SomeAssemblyRequiredPacketMixin {
    @Shadow public ServerPlayer player;

    @WrapMethod(method = "handleUseItemOn(Lnet/minecraft/network/protocol/game/ServerboundUseItemOnPacket;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$sandwichPacket(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        // GF-DIRECTSTORE (Owner Q523): a sandwich's position is this adapter's for the whole packet. Claimed outside
        // the guard (as the Functional Storage drawer), so it holds while this adapter is OFF or stopped;
        // claimSandwich and close never throw.
        try (DirectStoreClaims.Claim claim = SomeAssemblyRequiredActions.claimSandwich(player,
                packet.getHitResult().getBlockPos())) {
            HookGuard.wrap(AdapterKey.SOME_ASSEMBLY_REQUIRED, "hook:SomeAssemblyRequiredPacketMixin.sandwichPacket",
                    original, once -> {
                        var scope = SomeAssemblyRequiredActions.beginPacket(
                                player, packet.getHitResult().getBlockPos(), packet.getHand());
                        boolean completed = false;
                        try {
                            once.call();
                            completed = true;
                        } finally {
                            SomeAssemblyRequiredActions.finishPacket(scope, completed);
                        }
                    }, packet);
        }
    }
}
