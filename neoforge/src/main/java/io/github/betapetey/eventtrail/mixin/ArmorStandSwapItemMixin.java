package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.CreativeSkips;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ArmorStand.class)
abstract class ArmorStandSwapItemMixin {
    @WrapOperation(
            method = "swapItem(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/entity/EquipmentSlot;"
                    + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;copyWithCount(I)Lnet/minecraft/world/item/ItemStack;"),
            require = 1,
            allow = 1)
    private ItemStack eventtrail$noteCreativeEquip(ItemStack held, int count, Operation<ItemStack> original,
                                                  Player player) {
        ItemStack equipped = original.call(held, count);
        CreativeSkips.skippedUse(player, held, count);
        return equipped;
    }
}
