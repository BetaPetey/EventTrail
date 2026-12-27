package io.github.betapetey.eventtrail.mixin;

import appeng.menu.me.common.MEStorageMenu;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2TerminalActions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** The Crafting Terminal's button that moves its crafting cells into the bag. */
@Pseudo
@Mixin(targets = "appeng.menu.me.items.CraftingTermMenu", remap = false)
abstract class Ae2CraftingTerminalClearMixin {
    @WrapMethod(method = "clearToPlayerInventory()V", remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeClear(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AE2, "hook:Ae2CraftingTerminalClearMixin.observeClear", original,
                once -> Ae2TerminalActions.button(once, this, ((MEStorageMenu) (Object) this).getPlayer()));
    }
}
