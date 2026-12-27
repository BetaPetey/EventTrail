package io.github.betapetey.eventtrail.mixin.reliquifiedtwilightforest;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.reliquifiedtwilightforest.ReliquifiedSlotClickProof;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "it.hurts.sskirillss.relics.api.events.common.ContainerSlotClickEvent", remap = false)
abstract class ReliquifiedClickEventMixin {
    @Inject(method = "<init>(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/inventory/AbstractContainerMenu;Lnet/minecraft/world/inventory/Slot;Lnet/minecraft/world/inventory/ClickAction;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemStack;)V",
            at = @At("TAIL"), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$noted(
            Player player, AbstractContainerMenu menu, Slot slot, ClickAction action, ItemStack held, ItemStack slotStack,
            CallbackInfo ci) {
        HookGuard.observe(AdapterKey.RELIQUIFIED_TWILIGHT_FOREST, "hook:ReliquifiedClickEventMixin.noted",
                () -> ReliquifiedSlotClickProof.noted((Object) this, player, menu, slot, action, held, slotStack));
    }
}
