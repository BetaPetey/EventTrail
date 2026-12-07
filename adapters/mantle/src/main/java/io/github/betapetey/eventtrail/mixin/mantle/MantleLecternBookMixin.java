package io.github.betapetey.eventtrail.mixin.mantle;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mantle.MantleLecternActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Wraps Mantle's take-book packet and its two hand-over calls to prove the player's withdrawal. */
@Pseudo
@Mixin(targets = "slimeknights.mantle.network.packet.DropLecternBookPacket", remap = false)
abstract class MantleLecternBookMixin {
    @Shadow
    public abstract BlockPos pos();

    @WrapMethod(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$takeBook(IPayloadContext context, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.MANTLE, "hook:MantleLecternBookMixin.takeBook", original,
                once -> MantleLecternActions.take(context, pos(), once::call), (Object) context);
    }

    @WrapOperation(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;addItem(Lnet/minecraft/world/item/ItemStack;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$giveBook(Player player, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.MANTLE, "hook:MantleLecternBookMixin.giveBook", original,
                once -> MantleLecternActions.give(player, stack, once::call), player, stack);
    }

    @WrapOperation(method = "handle(Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;drop(Lnet/minecraft/world/item/ItemStack;ZZ)Lnet/minecraft/world/entity/item/ItemEntity;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemEntity eventtrail$dropBook(Player player, ItemStack stack, boolean flag1, boolean flag2,
                                         Operation<ItemEntity> original) {
        return HookGuard.wrap(AdapterKey.MANTLE, "hook:MantleLecternBookMixin.dropBook", original,
                once -> MantleLecternActions.drop(player, stack, flag1, flag2, once::call), player, stack, flag1, flag2);
    }
}
