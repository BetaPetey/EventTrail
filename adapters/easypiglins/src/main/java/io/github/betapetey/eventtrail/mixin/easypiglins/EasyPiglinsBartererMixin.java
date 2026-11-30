package io.github.betapetey.eventtrail.mixin.easypiglins;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.easypiglins.EasyPiglinsDirectActions;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "de.maxhenkel.easypiglins.blocks.tileentity.PiglinTileentity", remap = false)
abstract class EasyPiglinsBartererMixin {
    @WrapMethod(method = "removePiglin()Lnet/minecraft/world/item/ItemStack;", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$removed(Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.EASY_PIGLINS, "hook:EasyPiglinsBartererMixin.removed", original,
                once -> EasyPiglinsDirectActions.removed((BlockEntity) (Object) this, once::call));
    }
}
