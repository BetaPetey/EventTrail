package io.github.betapetey.eventtrail.mixin.ae2inplace;

import appeng.api.parts.IPart;
import appeng.api.parts.IPartItem;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.Ae2PartPlacement;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * An AE2 cable or side part put onto a cable bus: the one {@code placePart} call of {@code PartPlacement.place}, which
 * every part item's use reaches, with the position AE2 chose. AE2's call runs exactly once through {@link HookGuard}
 * ({@link Ae2PartPlacement#part}).
 */
@Pseudo
@Mixin(targets = "appeng.parts.PartPlacement", remap = false)
public abstract class Ae2PartPlacementMixin {
    @Unique
    private static final String SITE = "hook:Ae2PartPlacementMixin.placePart";

    @WrapOperation(
            method = "place(Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lappeng/parts/PartPlacement;placePart("
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;"
                    + "Lappeng/api/parts/IPartItem;Lnet/minecraft/core/component/DataComponentMap;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Lappeng/api/parts/IPart;",
                    remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static IPart eventtrail$placePart(Player player, Level level, IPartItem<?> item, DataComponentMap components,
            BlockPos position, Direction side, Operation<IPart> original, UseOnContext context) {
        return HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, SITE, original,
                once -> Ae2PartPlacement.part(AdapterKey.PARTS_AE2_INPLACE, SITE, once, level, position, context),
                player, level, item, components, position, side);
    }
}
