package io.github.betapetey.eventtrail.mixin.apothicenchanting;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting.ApothicEnchantingOperations;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(AbstractContainerMenu.class)
abstract class ApothicEnchantingClickMixin {
    @WrapMethod(method = "clicked(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$clicked(int slotId, int button, ClickType clickType, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.APOTHIC_ENCHANTING, "hook:ApothicEnchantingClickMixin.clicked", original, once -> {
            AbstractContainerMenu menu = (AbstractContainerMenu) (Object) this;
            if (!ApothicEnchantingOperations.isLibraryMenu(menu)) {
                once.call();
                return;
            }
            ApothicEnchantingOperations.click(menu, slotId, button, clickType, player, once::call);
        }, slotId, button, clickType, player);
    }
}
