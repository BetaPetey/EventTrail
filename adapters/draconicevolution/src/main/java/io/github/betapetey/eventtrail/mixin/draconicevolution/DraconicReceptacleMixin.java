package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.draconicevolution.DraconicReceptacleActions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.blocks.tileentity.TileDislocatorReceptacle", remap = false)
public abstract class DraconicReceptacleMixin {
    @WrapOperation(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;",
            at = @At(value = "INVOKE", target = "Lcom/brandon3055/brandonscore/utils/InventoryUtils;"
                    + "handleHeldStackTransfer(ILnet/neoforged/neoforge/items/IItemHandlerModifiable;"
                    + "Lnet/minecraft/world/entity/player/Player;)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$transfer(int slot, IItemHandlerModifiable handler, Player player,
                                    Operation<Void> original, @Local(argsOnly = true) BlockHitResult hit) {
        HookGuard.wrap(AdapterKey.DRACONIC_RECEPTACLE, "hook:DraconicReceptacleMixin.transfer", original,
                once -> DraconicReceptacleActions.observe((BlockEntity) (Object) this, hit.getBlockPos(), slot, handler, player, once),
                slot, handler, player);
    }
}
