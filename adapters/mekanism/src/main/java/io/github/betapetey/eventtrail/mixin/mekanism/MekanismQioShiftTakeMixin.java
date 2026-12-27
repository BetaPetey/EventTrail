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
import mekanism.common.lib.inventory.HashedItem;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** A shift-take at the QIO Dashboard; what the player has no room for goes back. */
@Pseudo
@Mixin(targets = "mekanism.common.network.to_server.qio.PacketQIOItemViewerSlotShiftTake", remap = false)
abstract class MekanismQioShiftTakeMixin {
    @WrapMethod(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$oneShiftTake(IPayloadContext context, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioShiftTakeMixin.oneShiftTake", original,
                once -> MekanismQioActions.packet(context, once::call), context);
    }

    @WrapOperation(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE", target = "Lmekanism/common/content/qio/QIOFrequency;removeByType"
                    + "(Lmekanism/common/lib/inventory/HashedItem;I)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$take(QIOFrequency frequency, HashedItem type, int count, Operation<ItemStack> original,
                                    @Local(argsOnly = true) IPayloadContext context) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioShiftTakeMixin.take", original,
                once -> MekanismQioActions.take(context.player(), once::call), frequency, type, count);
    }

    @WrapOperation(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE", target = "Lmekanism/common/content/qio/QIOFrequency;addItem"
                    + "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$putBack(QIOFrequency frequency, ItemStack stack, Operation<ItemStack> original,
                                    @Local(argsOnly = true) IPayloadContext context) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismQioShiftTakeMixin.putBack", original,
                once -> MekanismQioActions.put(context.player(), stack, once::call), frequency, stack);
    }
}
