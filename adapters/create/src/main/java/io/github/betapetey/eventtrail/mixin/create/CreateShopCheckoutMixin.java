package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.logistics.packager.IdentifiedInventory;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.logistics.stockTicker.PackageOrder;
import com.simibubi.create.content.logistics.stockTicker.StockTickerBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateShopCheckoutActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.stockTicker.StockTickerInteractionHandler", remap = false)
public abstract class CreateShopCheckoutMixin {
    private static final String CHECKOUT = "interactWithShop(Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemStack;)V";
    private static final String REQUEST = "Lcom/simibubi/create/content/logistics/stockTicker/StockTickerBlockEntity;"
            + "broadcastPackageRequest("
            + "Lcom/simibubi/create/content/logistics/packagerLink/LogisticallyLinkedBehaviour$RequestType;"
            + "Lcom/simibubi/create/content/logistics/stockTicker/PackageOrder;"
            + "Lcom/simibubi/create/content/logistics/packager/IdentifiedInventory;Ljava/lang/String;)Z";

    @WrapMethod(method = CHECKOUT, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$checkout(Player player, Level level, BlockPos pos, ItemStack list,
            Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateShopCheckoutMixin.checkout", original,
                call -> CreateShopCheckoutActions.checkout(player, level, pos, call::call), player, level, pos, list);
    }

    @WrapOperation(method = CHECKOUT, at = @At(value = "INVOKE", target = REQUEST), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$dispatch(StockTickerBlockEntity ticker,
            LogisticallyLinkedBehaviour.RequestType type, PackageOrder order, IdentifiedInventory ignored,
            String address, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateShopCheckoutMixin.dispatch", original,
                call -> CreateShopCheckoutActions.dispatch(order, call::call), ticker, type, order, ignored, address);
    }
}
