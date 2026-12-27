package io.github.betapetey.eventtrail.mixin.storageracks;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.storageracks.StorageRacksOperations;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(AbstractContainerMenu.class)
abstract class StorageRacksClickMixin {
    @WrapMethod(method = "clicked(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$clicked(int slotId, int button, ClickType clickType, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.STORAGE_RACKS, "hook:StorageRacksClickMixin.clicked", original, once -> {
            AbstractContainerMenu menu = (AbstractContainerMenu) (Object) this;
            if (!StorageRacksOperations.isInsertMenu(menu)) {
                once.call();
                return;
            }
            StorageRacksOperations.click(menu, slotId, button, clickType, player, once::call);
        }, slotId, button, clickType, player);
    }
}
