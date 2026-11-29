package io.github.betapetey.eventtrail.mixin.electroenergetics;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.electroenergetics.ElectroenergeticsDirectActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.function.Consumer;

@Pseudo
@Mixin(targets = "com.george_vi.electroenergetics.content.electrical_panel.ElectricalPanelBlock", remap = false)
abstract class ElectroenergeticsPanelBlockMixin {
    private static final String USE = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";
    private static final String WRENCH = "onSneakWrenched(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;";

    @WrapMethod(method = USE, remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$panelUse(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                 Player player, InteractionHand hand, BlockHitResult hit,
                                                 Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsPanelBlockMixin.panelUse", original,
                once -> ElectroenergeticsDirectActions.use(((Object) this).getClass().getName(), stack, level, pos,
                        player, hand, once::call), stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = USE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$panelShrink(ItemStack stack, int count, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsPanelBlockMixin.panelShrink", original,
                once -> ElectroenergeticsDirectActions.shrink(stack, count, once::call), stack, count);
    }

    @WrapMethod(method = WRENCH, remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$panelWrench(BlockState state, UseOnContext context,
                                                   Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsPanelBlockMixin.panelWrench",
                original, once -> ElectroenergeticsDirectActions.wrench(
                        ((Object) this).getClass().getName(), context, once::call), state, context);
    }

    @WrapOperation(method = WRENCH, at = @At(value = "INVOKE",
            target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$panelHandBack(List<ItemStack> drops, Consumer<ItemStack> consumer,
                                        Operation<Void> original) {
        HookGuard.wrap(AdapterKey.ELECTROENERGETICS, "hook:ElectroenergeticsPanelBlockMixin.panelHandBack", original,
                once -> ElectroenergeticsDirectActions.handBack(drops, consumer, once::call), drops, consumer);
    }
}
