package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismQioActions;
import mekanism.common.content.qio.QIOFrequency;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** A put with the cursor at the QIO Dashboard. */
@Pseudo
@Mixin(targets = "mekanism.common.network.to_server.qio.PacketQIOItemViewerSlotPlace", remap = false)
abstract class MekanismQioPlaceMixin {
    @WrapMethod(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$onePut(IPayloadContext context, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioPlaceMixin.onePut", original,
                once -> MekanismQioActions.packet(context, once::call), context);
    }

    @WrapOperation(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE", target = "Lmekanism/common/content/qio/QIOFrequency;addItem"
                    + "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$put(QIOFrequency frequency, ItemStack stack, Operation<ItemStack> original,
                                    @Local(argsOnly = true) IPayloadContext context) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioPlaceMixin.put", original,
                once -> MekanismQioActions.put(context.player(), stack, once::call), frequency, stack);
    }
}
