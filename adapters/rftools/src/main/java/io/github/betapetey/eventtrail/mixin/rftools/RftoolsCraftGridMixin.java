package io.github.betapetey.eventtrail.mixin.rftools;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.rftools.RftoolsCraftOperations;
import mcjty.rftoolsstorage.craftinggrid.IItemSource;
import mcjty.rftoolsstorage.craftinggrid.RFCraftingRecipe;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "mcjty.rftoolsstorage.craftinggrid.StorageCraftingTools", remap = false)
public abstract class RftoolsCraftGridMixin {
    @WrapMethod(method = "craftFromGrid(Lnet/minecraft/world/entity/player/Player;IZLnet/minecraft/core/BlockPos;Lnet/minecraft/resources/ResourceKey;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$craftFromGrid(Player player, int count, boolean test, BlockPos pos,
            ResourceKey<Level> dimension, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.RFTOOLS_STORAGE, "hook:RftoolsCraftGridMixin.craftFromGrid", original,
                once -> RftoolsCraftOperations.craftFromGrid(player, count, test, pos, dimension, once::call),
                player, count, test, pos, dimension);
    }

    @WrapMethod(method = "craftItems(Lnet/minecraft/world/entity/player/Player;ILmcjty/rftoolsstorage/craftinggrid/RFCraftingRecipe;Lmcjty/rftoolsstorage/craftinggrid/IItemSource;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$craftItems(Player player, int count, RFCraftingRecipe recipe,
            IItemSource source, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.RFTOOLS_STORAGE, "hook:RftoolsCraftGridMixin.craftItems", original,
                once -> RftoolsCraftOperations.craftItems(player, count, recipe, source, once::call),
                player, count, recipe, source);
    }
}
