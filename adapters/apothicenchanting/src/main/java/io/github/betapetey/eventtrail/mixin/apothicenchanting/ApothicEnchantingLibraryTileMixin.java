package io.github.betapetey.eventtrail.mixin.apothicenchanting;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting.ApothicEnchantingOperations;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "dev.shadowsoffire.apothic_enchanting.library.EnchLibraryTile", remap = false)
abstract class ApothicEnchantingLibraryTileMixin {
    @WrapMethod(method = "depositBook(Lnet/minecraft/world/item/ItemStack;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$depositBook(ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.APOTHIC_ENCHANTING, "hook:ApothicEnchantingLibraryTileMixin.depositBook", original,
                once -> ApothicEnchantingOperations.deposit((Object) this, stack, once::call), stack);
    }
}
