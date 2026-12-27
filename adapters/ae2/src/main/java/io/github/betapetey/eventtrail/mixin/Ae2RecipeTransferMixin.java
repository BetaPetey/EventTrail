package io.github.betapetey.eventtrail.mixin;

import appeng.helpers.ICraftingGridMenu;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2TerminalActions;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** A recipe laid into a Crafting Terminal from a recipe viewer: the items come from the network and the bag. */
@Pseudo
@Mixin(targets = "appeng.core.network.serverbound.FillCraftingGridFromRecipePacket", remap = false)
abstract class Ae2RecipeTransferMixin {
    @WrapMethod(
            method = "handleOnServer(Lnet/minecraft/server/level/ServerPlayer;)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$observeRecipeTransfer(ServerPlayer player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AE2, "hook:Ae2RecipeTransferMixin.observeRecipeTransfer", original,
                once -> Ae2TerminalActions.button(once, player.containerMenu, player), player);
    }

    /** With something missing, AE2 ends the transfer by opening its crafting screen in place of the terminal. */
    @WrapOperation(
            method = "handleOnServer(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At(value = "INVOKE",
                    target = "Lappeng/helpers/ICraftingGridMenu;startAutoCrafting(Ljava/util/List;)V", remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$settleBeforeCraftScreen(
            ICraftingGridMenu menu, List<ICraftingGridMenu.AutoCraftEntry> missing, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.AE2, "hook:Ae2RecipeTransferMixin.settleBeforeCraftScreen", original, once -> {
            Ae2TerminalActions.beforeOtherScreen();
            once.call();
        }, menu, missing);
    }
}
