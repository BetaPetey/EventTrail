package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.sophisticated.BackpackUpgradeTransferActions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Names the player and the block for the one helper the interaction key and a crouch-use both call. */
@Pseudo
@Mixin(targets = "net.p3pp3rf1y.sophisticatedbackpacks.util.InventoryInteractionHelper", remap = false)
public abstract class SophisticatedBackpackInteractionMixin {
    @WrapMethod(method = "tryInventoryInteraction(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/Direction;"
            + "Lnet/minecraft/world/entity/player/Player;)Z", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$interaction(BlockPos pos, Level level, ItemStack backpack, Direction face,
                                                  Player player, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SOPHISTICATED_BACKPACKS,
                "hook:SophisticatedBackpackInteractionMixin.interaction", original,
                call -> BackpackUpgradeTransferActions.interaction(pos, level, backpack, player, call::call),
                pos, level, backpack, face, player);
    }
}
