package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.draconicevolution.DraconicReactorFuelActions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Draconic Evolution #8: one click in the reactor's screen, whose cells show fuel that is no item in any store. */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.inventory.ReactorMenu", remap = false)
public abstract class DraconicReactorFuelMixin {
    @WrapMethod(method = "clicked(IILnet/minecraft/world/inventory/ClickType;Lnet/minecraft/world/entity/player/Player;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$click(int slot, int button, ClickType type, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.DRACONIC_REACTOR_FUEL, "hook:DraconicReactorFuelMixin.click", original,
                once -> DraconicReactorFuelActions.observe((AbstractContainerMenu) (Object) this, slot, player, once),
                slot, button, type, player);
    }
}
