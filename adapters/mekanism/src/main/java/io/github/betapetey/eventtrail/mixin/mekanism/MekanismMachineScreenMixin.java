package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.OptionalInt;
import java.util.function.Consumer;

/** Observes the one call in which a machine opens its own screen. */
@Pseudo
@Mixin(targets = "mekanism.common.tile.base.TileEntityMekanism", remap = false)
abstract class MekanismMachineScreenMixin {
    @WrapOperation(
            method = "openGui(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;openMenu"
                    + "(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;",
                    ordinal = 0, remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private OptionalInt eventtrail$openScreen(Player player, MenuProvider provider,
                                              Consumer<RegistryFriendlyByteBuf> data, Operation<OptionalInt> original) {
        return HookGuard.wrap(AdapterKey.MEKANISM, "hook:MekanismMachineScreenMixin.openScreen", original,
                once -> UniversalContainerTracker.withDigitalMinerNativeOpen((BlockEntity) (Object) this, player,
                        once::call), player, provider, data);
    }
}
