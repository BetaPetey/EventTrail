package io.github.betapetey.eventtrail.mixin.apothicenchanting;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting.ApothicEnchantingOperations;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "dev.shadowsoffire.apothic_enchanting.library.EnchLibraryContainer", remap = false)
abstract class ApothicEnchantingMenuRemovedMixin {
    @WrapMethod(method = "removed(Lnet/minecraft/world/entity/player/Player;)V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$removed(Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.APOTHIC_ENCHANTING, "hook:ApothicEnchantingMenuRemovedMixin.removed", original, once -> {
            AbstractContainerMenu menu = (AbstractContainerMenu) (Object) this;
            // A dead or disconnected player's close items are a plain drop, left to the general drop window.
            if (!ApothicEnchantingOperations.isLibraryMenu(menu)
                    || player instanceof ServerPlayer server && (!server.isAlive() || server.hasDisconnected())) {
                once.call();
                return;
            }
            ApothicEnchantingOperations.close(menu, player, once::call);
        }, player);
    }
}
