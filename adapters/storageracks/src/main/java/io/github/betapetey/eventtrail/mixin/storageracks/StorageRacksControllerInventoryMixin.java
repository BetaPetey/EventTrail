package io.github.betapetey.eventtrail.mixin.storageracks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.storageracks.StorageRacksOperations;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.ldtteam.storageracks.tileentities.TileEntityController$ControllerInventory", remap = false)
abstract class StorageRacksControllerInventoryMixin {
    @WrapMethod(method = "setStackInSlot(ILnet/minecraft/world/item/ItemStack;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$setStackInSlot(int slot, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.STORAGE_RACKS, "hook:StorageRacksControllerInventoryMixin.setStackInSlot",
                original, once -> StorageRacksOperations.deposit(this, slot, stack, once::call), slot, stack);
    }
}
