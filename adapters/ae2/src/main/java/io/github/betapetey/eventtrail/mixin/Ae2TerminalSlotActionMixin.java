package io.github.betapetey.eventtrail.mixin;

import appeng.helpers.InventoryAction;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2TerminalActions;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** A terminal's crafted result, and the cells or bag rows that AE2 moves at once. Every AE2 screen shares this method. */
@Pseudo
@Mixin(targets = "appeng.menu.AEBaseMenu", remap = false)
abstract class Ae2TerminalSlotActionMixin {
    @WrapMethod(
            method = "doAction(Lnet/minecraft/server/level/ServerPlayer;Lappeng/helpers/InventoryAction;IJ)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeSlotAction(
            ServerPlayer player, InventoryAction action, int slot, long id, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AE2, "hook:Ae2TerminalSlotActionMixin.observeSlotAction", original,
                once -> Ae2TerminalActions.slot(once, this, player, action, slot), player, action, slot, id);
    }
}
