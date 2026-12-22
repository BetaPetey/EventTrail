package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.ItemClickOverrideProof;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * GF-NESTED: records that vanilla's item-click override step (ItemStackedOnOtherEvent, then
 * {@code ItemStack#overrideStackedOnOther} and {@code #overrideOtherStackedOnMe}) handled a click. The wrap never
 * changes the step's result, always calls the original exactly once, and never throws into vanilla: both recording
 * calls catch every failure themselves.
 */
@Mixin(AbstractContainerMenu.class)
abstract class AbstractContainerMenuItemOverrideMixin {
    @WrapMethod(
            method = "tryItemClickBehaviourOverride("
                    + "Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/inventory/ClickAction;"
                    + "Lnet/minecraft/world/inventory/Slot;"
                    + "Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/item/ItemStack;)Z",
            require = 1,
            expect = 1,
            allow = 1)
    private boolean eventtrail$proveItemClickOverride(
            Player player,
            ClickAction action,
            Slot slot,
            ItemStack clicked,
            ItemStack carried,
            Operation<Boolean> original) {
        ItemClickOverrideProof.Recording recording = ItemClickOverrideProof.begin(
                player, (AbstractContainerMenu) (Object) this, slot, clicked, carried);
        boolean handled = original.call(player, action, slot, clicked, carried);
        ItemClickOverrideProof.end(recording, handled);
        return handled;
    }

    @WrapOperation(
            method = "doClick(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            slice = @Slice(
                    from = @At(value = "FIELD",
                            target = "Lnet/minecraft/world/inventory/ClickType;THROW:Lnet/minecraft/world/inventory/ClickType;"),
                    to = @At(value = "FIELD",
                            target = "Lnet/minecraft/world/inventory/ClickType;PICKUP_ALL:Lnet/minecraft/world/inventory/ClickType;")),
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;drop"
                    + "(Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/entity/item/ItemEntity;"),
            require = 1,
            expect = 1,
            allow = 1)
    private ItemEntity eventtrail$observeCannonBoatThrow(Player player, ItemStack extracted, boolean includeThrowerName,
            Operation<ItemEntity> original, int slot, int button, ClickType type, Player actor) {
        if (type != ClickType.THROW || actor != player) return original.call(player, extracted, includeThrowerName);
        return NeoForgeItemDropAuditBridge.cannonBoatThrow((AbstractContainerMenu) (Object) this,
                slot, button, player, extracted, () -> original.call(player, extracted, includeThrowerName));
    }
}
