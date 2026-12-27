package io.github.betapetey.eventtrail.mixin.quark;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Observes one native chest-to-shulker conversion; the temporary shulker identifies the invocation. */
@Pseudo
@Mixin(targets = "org.violetmoon.quark.content.tweaks.module.ShulkerPackingModule", remap = false)
abstract class QuarkShulkerPackingMixin {
    private static final String eventtrail$PACK = "callFedEnd(Lorg/violetmoon/zeta/event/play/entity/player/ZRightClickBlock;)V";

    @WrapOperation(method = eventtrail$PACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockEntity(Lnet/minecraft/core/BlockPos;)"
                    + "Lnet/minecraft/world/level/block/entity/BlockEntity;", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private BlockEntity eventtrail$source(Level level, BlockPos pos, Operation<BlockEntity> original,
            @Local Player actor, @Local ShulkerBoxBlockEntity operation) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkShulkerPackingMixin.source", original,
                once -> PlayerActionScopes.observeQuarkPackingSource(level, pos, actor, operation, once::call),
                level, pos);
    }

    @WrapOperation(method = eventtrail$PACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/Container;setItem(ILnet/minecraft/world/item/ItemStack;)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$clear(Container source, int slot, ItemStack replacement, Operation<Void> original,
            @Local ShulkerBoxBlockEntity operation, @Local NonNullList<ItemStack> gathered) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkShulkerPackingMixin.clear", original,
                once -> PlayerActionScopes.observeQuarkPackingClear(
                        source, slot, replacement, operation, gathered, once::call),
                source, slot, replacement);
    }

    @WrapOperation(method = eventtrail$PACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;destroyBlock(Lnet/minecraft/core/BlockPos;"
                    + "ZLnet/minecraft/world/entity/Entity;)Z", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$destroy(Level level, BlockPos pos, boolean drops, Entity actor,
            Operation<Boolean> original, @Local ShulkerBoxBlockEntity operation, @Local NonNullList<ItemStack> gathered) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkShulkerPackingMixin.destroy", original,
                once -> PlayerActionScopes.observeQuarkPackingRemoval(
                        level, pos, drops, actor, operation, gathered, once::call),
                level, pos, drops, actor);
    }

    @WrapOperation(method = eventtrail$PACK, at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/items/ItemHandlerHelper;giveItemToPlayer("
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;I)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$give(Player actor, ItemStack offered, int preferredSlot, Operation<Void> original,
            @Local ShulkerBoxBlockEntity operation) {
        HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkShulkerPackingMixin.give", original,
                once -> PlayerActionScopes.observeQuarkPackingOffer(actor, offered, preferredSlot, operation, once::call),
                actor, offered, preferredSlot);
    }
}
