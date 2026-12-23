package io.github.betapetey.eventtrail.mixin.ae2inplace;

import appeng.api.inventories.InternalInventory;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.parts.Ae2ChargerMoves;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The one write to an AE2 Charger's slot in each of its two clicks: the item put in ({@code useItemOn}) and the item
 * taken out ({@code useWithoutItem}). AE2's call runs exactly once through {@link HookGuard}
 * ({@link Ae2ChargerMoves#slotWrite}).
 */
@Pseudo
@Mixin(targets = "appeng.block.misc.ChargerBlock", remap = false)
public abstract class Ae2ChargerClickMixin {
    @Unique
    private static final String PUT_SITE = "hook:Ae2ChargerClickMixin.chargerPut";
    @Unique
    private static final String TAKE_SITE = "hook:Ae2ChargerClickMixin.chargerTake";

    @WrapOperation(
            method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            at = @At(value = "INVOKE", target = "Lappeng/api/inventories/InternalInventory;setItemDirect("
                    + "ILnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$chargerPut(InternalInventory charger, int slot, ItemStack stack, Operation<Void> original,
            ItemStack held, BlockState state, Level level, BlockPos position, Player player, InteractionHand hand,
            BlockHitResult hit) {
        HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, PUT_SITE, original,
                once -> Ae2ChargerMoves.slotWrite(AdapterKey.PARTS_AE2_INPLACE, PUT_SITE, once, charger, slot, level,
                        position, player),
                charger, slot, stack);
    }

    @WrapOperation(
            method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)"
                    + "Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lappeng/api/inventories/InternalInventory;setItemDirect("
                    + "ILnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false,
            require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$chargerTake(InternalInventory charger, int slot, ItemStack stack, Operation<Void> original,
            BlockState state, Level level, BlockPos position, Player player, BlockHitResult hit) {
        HookGuard.wrap(AdapterKey.PARTS_AE2_INPLACE, TAKE_SITE, original,
                once -> Ae2ChargerMoves.slotWrite(AdapterKey.PARTS_AE2_INPLACE, TAKE_SITE, once, charger, slot, level,
                        position, player),
                charger, slot, stack);
    }
}
