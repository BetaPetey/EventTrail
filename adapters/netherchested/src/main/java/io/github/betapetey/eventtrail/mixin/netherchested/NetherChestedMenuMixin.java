package io.github.betapetey.eventtrail.mixin.netherchested;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.netherchested.NetherChestedMenuBinding;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "fuzs.netherchested.world.level.block.entity.NetherChestBlockEntity", remap = false)
abstract class NetherChestedMenuMixin {
    @WrapMethod(method = "createMenu(ILnet/minecraft/world/entity/player/Inventory;)Lnet/minecraft/world/inventory/AbstractContainerMenu;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private AbstractContainerMenu eventtrail$bind(int id, Inventory inventory, Operation<AbstractContainerMenu> original) {
        return HookGuard.wrap(AdapterKey.NETHER_CHESTED, "hook:NetherChestedMenuMixin.createMenu", original,
                once -> NetherChestedMenuBinding.bind((BlockEntity) (Object) this, inventory, once.call()), id, inventory);
    }
}
