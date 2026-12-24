package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.ItemClickOverrideProof;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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

    @Shadow private int quickcraftType;
    @Shadow private int quickcraftStatus;

    @Inject(
            method = "doClick(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            at = @At("HEAD"),
            require = 0,
            expect = 1,
            allow = 1)
    private void eventtrail$observeChestDragEntry(int slot, int button, ClickType type, Player player, CallbackInfo ci) {
        UniversalContainerTracker.observeNativeChestDrag(player, (AbstractContainerMenu) (Object) this,
                slot, button, type, quickcraftType, quickcraftStatus);
    }

    @WrapOperation(
            method = "doClick(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            slice = @Slice(
                    from = @At(value = "INVOKE",
                            target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;getQuickCraftPlaceCount"
                                    + "(Ljava/util/Set;ILnet/minecraft/world/item/ItemStack;)I"),
                    to = @At(value = "INVOKE",
                            target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;setCarried"
                                    + "(Lnet/minecraft/world/item/ItemStack;)V", ordinal = 0)),
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/Slot;setByPlayer(Lnet/minecraft/world/item/ItemStack;)V"),
            require = 0,
            expect = 1,
            allow = 1)
    private void eventtrail$observeChestDragWrite(
            Slot slot, ItemStack stack, Operation<Void> nativeWrite,
            int clickedSlot, int button, ClickType type, Player player) {
        Runnable observed = UniversalContainerTracker.beforeNativeChestDragWrite(
                player, (AbstractContainerMenu) (Object) this, slot, stack);
        nativeWrite.call(slot, stack);
        if (observed != null) observed.run();
    }
}
