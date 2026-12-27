package io.github.betapetey.eventtrail.mixin.ae2inplace;

import appeng.parts.AEBasePart;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.Ae2MonitorMoves;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

/**
 * The three item moves of a click on an AE2 Conversion Monitor: the held stack in, every matching item in, and items out.
 * AE2's call runs exactly once through {@link HookGuard} ({@link Ae2MonitorMoves#around}).
 */
@Pseudo
@Mixin(targets = "appeng.parts.reporting.ConversionMonitorPart", remap = false)
public abstract class Ae2ConversionMonitorMixin {
    @Unique
    private static final String PUT_SITE = "hook:Ae2ConversionMonitorMixin.monitorPut";
    @Unique
    private static final String PUT_ALL_SITE = "hook:Ae2ConversionMonitorMixin.monitorPutAll";
    @Unique
    private static final String TAKE_SITE = "hook:Ae2ConversionMonitorMixin.monitorTake";

    @WrapMethod(
            method = "insertItem(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$monitorPut(Player player, ItemStack held, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, PUT_SITE, original,
                once -> Ae2MonitorMoves.around(AdapterKey.PARTS_AE2_INPLACE, PUT_SITE, once,
                        (AEBasePart) (Object) this, player),
                player, held);
    }

    @WrapMethod(
            method = "insertAllItem(Lnet/minecraft/world/entity/player/Player;)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$monitorPutAll(Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, PUT_ALL_SITE, original,
                once -> Ae2MonitorMoves.around(AdapterKey.PARTS_AE2_INPLACE, PUT_ALL_SITE, once,
                        (AEBasePart) (Object) this, player),
                player);
    }

    @WrapMethod(
            method = "extractItem(Lnet/minecraft/world/entity/player/Player;I)V",
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$monitorTake(Player player, int count, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, TAKE_SITE, original,
                once -> Ae2MonitorMoves.around(AdapterKey.PARTS_AE2_INPLACE, TAKE_SITE, once,
                        (AEBasePart) (Object) this, player),
                player, count);
    }
}
