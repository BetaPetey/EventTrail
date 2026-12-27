package io.github.betapetey.eventtrail.mixin.integrated;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.integrated.IntegratedDirectMachineActions;
import io.github.betapetey.eventtrail.inventory.adapters.integrated.IntegratedDirectMachineActions.Machine;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import org.cyclops.cyclopscore.inventory.SimpleInventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.function.Function;

@Pseudo
@Mixin(targets = "org.cyclops.integrateddynamics.block.BlockDryingBasin", remap = false)
public abstract class IntegratedDryingBasinClickMixin {
    @Unique
    private static final String EVENTTRAIL_NATIVE_CLICK = "lambda$useWithoutItem$0(Lnet/minecraft/world/entity/player/Player;"
            + "Lorg/cyclops/integrateddynamics/blockentity/BlockEntityDryingBasin;)Lnet/minecraft/world/InteractionResult;";

    @WrapOperation(method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Ljava/util/Optional;map(Ljava/util/function/Function;)Ljava/util/Optional;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private Optional<?> eventtrail$click(Optional<?> tile, Function<?, ?> dispatch, Operation<Optional<?>> original,
            @Local(argsOnly = true) Level level, @Local(argsOnly = true) BlockPos position,
            @Local(argsOnly = true) Player player, @Local(argsOnly = true) BlockHitResult hit) {
        return HookGuard.wrap(AdapterKey.INTEGRATED_DIRECT_MACHINES, "hook:IntegratedDryingBasinClickMixin.click", original,
                once -> IntegratedDirectMachineActions.observe(Machine.DRYING_BASIN, (Block) (Object) this,
                        level, position, player, hit, tile, once), tile, dispatch);
    }

    @WrapOperation(method = EVENTTRAIL_NATIVE_CLICK,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;split(I)Lnet/minecraft/world/item/ItemStack;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static ItemStack eventtrail$split(ItemStack stack, int count, Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.INTEGRATED_DIRECT_MACHINES, "hook:IntegratedDryingBasinClickMixin.split", original,
                once -> IntegratedDirectMachineActions.split(stack, count, once), stack, count);
    }

    @WrapOperation(method = EVENTTRAIL_NATIVE_CLICK,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;setItem(ILnet/minecraft/world/item/ItemStack;)V",
                    ordinal = 0), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$setSelected(Inventory inventory, int slot, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.INTEGRATED_DIRECT_MACHINES, "hook:IntegratedDryingBasinClickMixin.setSelected", original,
                once -> IntegratedDirectMachineActions.setSelected(inventory, slot, stack, once), inventory, slot, stack);
    }

    @WrapOperation(method = EVENTTRAIL_NATIVE_CLICK,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$add(Inventory inventory, ItemStack stack, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.INTEGRATED_DIRECT_MACHINES, "hook:IntegratedDryingBasinClickMixin.add", original,
                once -> IntegratedDirectMachineActions.add(inventory, stack, once), inventory, stack);
    }

    @WrapOperation(method = EVENTTRAIL_NATIVE_CLICK,
            at = @At(value = "INVOKE", target = "Lorg/cyclops/cyclopscore/inventory/SimpleInventory;setItem(ILnet/minecraft/world/item/ItemStack;)V"),
            require = 0, expect = 0)
    @HookSite(require = 3, expect = 3, allow = 3)
    private static void eventtrail$setCell(SimpleInventory cell, int slot, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.INTEGRATED_DIRECT_MACHINES, "hook:IntegratedDryingBasinClickMixin.setCell", original,
                once -> IntegratedDirectMachineActions.setCell(cell, slot, stack, once), cell, slot, stack);
    }
}
