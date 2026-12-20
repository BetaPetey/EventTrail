package io.github.betapetey.eventtrail.mixin.waystones;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.waystones.WaystoneModifierMenuAdapter;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "net.blay09.mods.waystones.network.message.RequestManageWaystoneModifiersMessage", remap = false)
public abstract class WaystoneModifierPacketMixin {
    @WrapMethod(method = "lambda$handle$0(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/MenuProvider;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$open(ServerPlayer player, MenuProvider provider, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.WAYSTONES_MODIFIERS, "hook:WaystoneModifierPacketMixin.open", original,
                once -> WaystoneModifierMenuAdapter.observeOpen(player, provider, once::call), player, provider);
    }
}
