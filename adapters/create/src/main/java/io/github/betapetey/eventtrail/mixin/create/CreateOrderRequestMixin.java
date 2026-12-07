package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.simibubi.create.content.logistics.stockTicker.StockTickerBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateLogisticsActions;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.stockTicker.PackageOrderRequestPacket", remap = false)
public abstract class CreateOrderRequestMixin {
    @Shadow @Final private PackageOrderWithCrafts order;
    @Shadow @Final private boolean encodeRequester;

    @WrapMethod(method = "applySettings(Lnet/minecraft/server/level/ServerPlayer;Lcom/simibubi/create/content/logistics/stockTicker/StockTickerBlockEntity;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$order(ServerPlayer player, StockTickerBlockEntity ticker, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateOrderRequestMixin.order", original,
                call -> CreateLogisticsActions.packet(player, order, encodeRequester, call::call), player, ticker);
    }
}
