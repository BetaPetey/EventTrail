package io.github.betapetey.eventtrail.mixin.draconicevolution;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.draconicevolution.DraconicEnderCollectionReceipts;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.lang.reflect.Field;
import java.util.List;
import java.util.function.Consumer;

/** The native harvest and the subsequent ground sweep use different sites on the same tool path. */
@Pseudo
@Mixin(targets = "com.brandon3055.draconicevolution.items.equipment.IModularMiningTool", remap = false)
interface DraconicEnderCollectionMixin {
    @WrapMethod(method = "onBlockStartBreak(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)Z", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    default boolean eventtrail$miningAction(ItemStack tool, BlockPos origin, Player player, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.DRACONIC_ENDER_COLLECTION, "hook:DraconicEnderCollectionMixin.miningAction",
                original, once -> {
                    if (DraconicEnderCollectionReceipts.nativeMiningCall()) {
                        DraconicEnderCollectionReceipts.mine(player, tool, origin, once::call);
                    } else {
                        once.call();
                    }
                }, tool, origin, player);
    }

    @WrapOperation(method = "breakAOEBlocks(Lcom/brandon3055/draconicevolution/api/capability/ModuleHost;"
            + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;II"
            + "Lnet/minecraft/world/entity/player/Player;Z)Z",
            at = @At(value = "INVOKE", target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    default void eventtrail$harvestLoop(List<BlockPos> positions, Consumer<BlockPos> harvest, Operation<Void> original,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) ItemStack tool,
            @Local(argsOnly = true) BlockPos trigger) {
        // The guard keeps this very array and calls the mod with it, so the body swaps the consumer in place.
        Object[] callArgs = {positions, harvest};
        HookGuard.wrap(AdapterKey.DRACONIC_ENDER_COLLECTION, "hook:DraconicEnderCollectionMixin.harvestLoop",
                original, once -> {
                    if (!DraconicEnderCollectionReceipts.watchingMining()) {
                        once.call();
                        return;
                    }
                    Field capture = DraconicEnderCollectionReceipts.findBufferCapture(harvest);
                    // The handler is merged into the native interface, in the same module as its hidden lambda.
                    if (capture == null || !capture.trySetAccessible() || !(capture.get(harvest) instanceof Container buffer)) {
                        throw new IllegalStateException("Draconic mining did not expose its native harvest buffer");
                    }
                    DraconicEnderCollectionReceipts.beginHarvest(player, tool, trigger, buffer);
                    callArgs[1] = (Consumer<BlockPos>) pos -> HookGuard.<Void>wrap(AdapterKey.DRACONIC_ENDER_COLLECTION,
                            "hook:DraconicEnderCollectionMixin.harvestLoop", args -> {
                                harvest.accept(pos);
                                return null;
                            }, harvestOnce -> DraconicEnderCollectionReceipts.harvestBlock(buffer, pos, harvestOnce::call));
                    once.call();
                    DraconicEnderCollectionReceipts.finishHarvest(buffer);
                }, callArgs);
    }

    @WrapOperation(method = "breakAOEBlocks(Lcom/brandon3055/draconicevolution/api/capability/ModuleHost;"
            + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;II"
            + "Lnet/minecraft/world/entity/player/Player;Z)Z",
            at = @At(value = "INVOKE", target = "Lcodechicken/lib/inventory/InventoryUtils;"
                    + "insertItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/item/ItemStack;Z)I"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    default int eventtrail$groundSweep(Container buffer, ItemStack ground, boolean simulate, Operation<Integer> original) {
        return HookGuard.wrap(AdapterKey.DRACONIC_ENDER_COLLECTION, "hook:DraconicEnderCollectionMixin.groundSweep",
                original, once -> DraconicEnderCollectionReceipts.sweep(buffer, ground, simulate, once::call),
                buffer, ground, simulate);
    }
}
