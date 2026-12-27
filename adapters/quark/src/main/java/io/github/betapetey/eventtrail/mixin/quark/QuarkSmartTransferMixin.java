package io.github.betapetey.eventtrail.mixin.quark;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.quark.QuarkSmartTransferActions;
import io.github.betapetey.eventtrail.inventory.adapters.quark.QuarkTransferButtonActions;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Observes Quark's transfer buttons. Smart Deposit into a single chest is followed move by move: the player,
 * native insertion and original-slot payment. Every other click is read before and after as a whole.
 */
@Pseudo
@Mixin(targets = "org.violetmoon.quark.base.handler.InventoryTransferHandler$Transfer", remap = false)
abstract class QuarkSmartTransferMixin {
    @Shadow @Final public Player player;
    @Shadow @Final public boolean smart;

    @Unique
    private QuarkSmartTransferActions eventtrail$action;

    @WrapMethod(method = "execute()V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$execute(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.execute", original, once -> {
            if (eventtrail$action != null) {
                eventtrail$action.refuse("nested transfer on the same receiver");
                once.call();
                return;
            }
            String receiver = getClass().getName();
            if (QuarkTransferButtonActions.run(player, smart, receiver, once::call)) return;
            var action = QuarkSmartTransferActions.beginNative(player, smart, receiver);
            eventtrail$action = action;
            try {
                once.call();
                if (action != null) action.finish();
            } finally {
                eventtrail$action = null;
            }
        });
    }

    @WrapMethod(method = "smartTransfer()V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$smart(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.smart", original, once -> {
            var action = eventtrail$action;
            if (action == null) {
                once.call();
            } else {
                action.smartTransfer(once::call);
            }
        });
    }

    @WrapOperation(method = "locateItemHandlers()V", at = @At(value = "INVOKE",
            target = "Lorg/violetmoon/quark/base/handler/InventoryTransferHandler$ContainerWrapper;provideWrapper("
                    + "Lnet/minecraft/world/inventory/Slot;Lnet/minecraft/world/inventory/AbstractContainerMenu;)"
                    + "Lnet/neoforged/neoforge/items/IItemHandler;"),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private IItemHandler eventtrail$select(Slot slot, AbstractContainerMenu menu, Operation<IItemHandler> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.select", original, once -> {
            IItemHandler handler = once.call();
            if (eventtrail$action != null) {
                eventtrail$action.selected(slot, menu, handler, handler != null && handler.getClass().getName().equals(
                        "org.violetmoon.quark.base.handler.InventoryTransferHandler$ContainerWrapper"));
            }
        }, slot, menu);
    }

    @WrapOperation(method = "transfer(Lorg/violetmoon/quark/base/handler/InventoryTransferHandler$TransferPredicate;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;getItem(I)"
                    + "Lnet/minecraft/world/item/ItemStack;"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$source(Inventory inventory, int slot, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.source", original, once -> {
            ItemStack stack = once.call();
            if (eventtrail$action != null) eventtrail$action.source(inventory, slot, stack);
        }, inventory, slot);
    }

    @WrapOperation(method = "insertInHandler(Lnet/neoforged/neoforge/items/IItemHandler;"
            + "Lnet/minecraft/world/item/ItemStack;"
            + "Lorg/violetmoon/quark/base/handler/InventoryTransferHandler$TransferPredicate;)"
            + "Lnet/minecraft/world/item/ItemStack;", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/items/ItemHandlerHelper;insertItemStacked("
                    + "Lnet/neoforged/neoforge/items/IItemHandler;Lnet/minecraft/world/item/ItemStack;Z)"
                    + "Lnet/minecraft/world/item/ItemStack;"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$insert(IItemHandler handler, ItemStack stack, boolean simulate,
                                       Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.insert", original, once -> {
            if (eventtrail$action == null) {
                once.call();
            } else {
                eventtrail$action.insert(handler, stack, simulate, once::call);
            }
        }, handler, stack, simulate);
    }

    @WrapOperation(method = "transfer(Lorg/violetmoon/quark/base/handler/InventoryTransferHandler$TransferPredicate;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;setItem("
                    + "ILnet/minecraft/world/item/ItemStack;)V"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$pay(Inventory inventory, int slot, ItemStack remainder, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSmartTransferMixin.pay", original, once -> {
            if (eventtrail$action == null) {
                once.call();
            } else {
                eventtrail$action.pay(inventory, slot, remainder, once::call);
            }
        }, inventory, slot, remainder);
    }
}
