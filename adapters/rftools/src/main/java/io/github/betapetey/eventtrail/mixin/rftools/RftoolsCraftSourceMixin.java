package io.github.betapetey.eventtrail.mixin.rftools;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.rftools.RftoolsCraftOperations;
import mcjty.rftoolsstorage.craftinggrid.TileEntityItemSource;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "mcjty.rftoolsstorage.craftinggrid.TileEntityItemSource", remap = false)
public abstract class RftoolsCraftSourceMixin {
    @WrapOperation(method = "decrStackSize", at = @At(value = "INVOKE", remap = false,
            target = "Lnet/neoforged/neoforge/items/IItemHandler;extractItem(IIZ)Lnet/minecraft/world/item/ItemStack;"),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$extractIngredient(IItemHandler handler, int slot, int amount, boolean simulate,
            Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.RFTOOLS_STORAGE, "hook:RftoolsCraftSourceMixin.extractIngredient", original,
                once -> RftoolsCraftOperations.extracted((TileEntityItemSource) (Object) this, handler, slot,
                        amount, simulate, once::call), handler, slot, amount, simulate);
    }

    @WrapOperation(method = "insertStack", at = @At(value = "INVOKE", remap = false,
            target = "Lmcjty/rftoolsstorage/craftinggrid/TileEntityItemSource;insertStackInSlot(Ljava/lang/Object;ILnet/minecraft/world/item/ItemStack;)Z"),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$returnIngredient(Object handler, int slot, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.RFTOOLS_STORAGE, "hook:RftoolsCraftSourceMixin.returnIngredient", original,
                once -> RftoolsCraftOperations.returned((TileEntityItemSource) (Object) this, handler, slot,
                        stack, once::call), handler, slot, stack);
    }

    @WrapOperation(method = "insertStackAnySlot", at = @At(value = "INVOKE", remap = false,
            target = "Lmcjty/rftoolsstorage/craftinggrid/TileEntityItemSource;insertStackInAnySlot(Ljava/lang/Object;Lnet/minecraft/world/item/ItemStack;)I"),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private int eventtrail$returnIngredientAnySlot(Object handler, ItemStack stack, Operation<Integer> original) {
        return HookGuard.wrap(AdapterKey.RFTOOLS_STORAGE, "hook:RftoolsCraftSourceMixin.returnIngredientAnySlot", original,
                once -> RftoolsCraftOperations.returnedAnySlot((TileEntityItemSource) (Object) this, handler, stack,
                        once::call), handler, stack);
    }
}
