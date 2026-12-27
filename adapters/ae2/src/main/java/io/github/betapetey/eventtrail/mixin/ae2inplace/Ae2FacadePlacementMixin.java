package io.github.betapetey.eventtrail.mixin.ae2inplace;

import appeng.facade.FacadePart;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.Ae2PartPlacement;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * An AE2 facade put onto a cable bus: the one {@code placeFacade} call of {@code FacadeItem.onItemUseFirst}. AE2's call
 * runs exactly once through {@link HookGuard} ({@link Ae2PartPlacement#facade}).
 */
@Pseudo
@Mixin(targets = "appeng.items.parts.FacadeItem", remap = false)
public abstract class Ae2FacadePlacementMixin {
    @Unique
    private static final String SITE = "hook:Ae2FacadePlacementMixin.placeFacade";

    @WrapOperation(
            method = "onItemUseFirst(Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lappeng/items/parts/FacadeItem;placeFacade("
                    + "Lappeng/facade/FacadePart;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)Z",
                    remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$placeFacade(FacadePart facade, Level level, BlockPos position,
            Operation<Boolean> original, ItemStack used, UseOnContext context) {
        return HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, SITE, original,
                once -> Ae2PartPlacement.facade(AdapterKey.PARTS_AE2_INPLACE, SITE, once, facade, level, position,
                        context),
                facade, level, position);
    }
}
