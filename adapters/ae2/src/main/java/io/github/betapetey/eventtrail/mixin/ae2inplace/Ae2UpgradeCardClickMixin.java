package io.github.betapetey.eventtrail.mixin.ae2inplace;

import appeng.api.upgrades.IUpgradeInventory;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.Ae2UpgradeCardMoves;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Upgrade cards put into an AE2 machine or cable part with a sneaking click: the one {@code addItems} call of
 * {@code UpgradeCardItem.onItemUseFirst}. AE2's call runs exactly once through {@link HookGuard}
 * ({@link Ae2UpgradeCardMoves#addCards}).
 */
@Pseudo
@Mixin(targets = "appeng.items.materials.UpgradeCardItem", remap = false)
public abstract class Ae2UpgradeCardClickMixin {
    @Unique
    private static final String SITE = "hook:Ae2UpgradeCardClickMixin.addCards";

    @WrapOperation(
            method = "onItemUseFirst(Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lappeng/api/upgrades/IUpgradeInventory;addItems("
                    + "Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;", remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$addCards(IUpgradeInventory cards, ItemStack held, Operation<ItemStack> original,
            ItemStack used, UseOnContext context) {
        return HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, SITE, original,
                once -> Ae2UpgradeCardMoves.addCards(AdapterKey.PARTS_AE2_INPLACE, SITE, once, cards, context),
                cards, held);
    }
}
