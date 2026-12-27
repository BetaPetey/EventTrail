package io.github.betapetey.eventtrail.mixin.mekanism;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismBinActions;
import mekanism.api.Action;
import mekanism.api.AutomationType;
import mekanism.common.inventory.slot.BinInventorySlot;
import mekanism.common.tier.BinTier;
import mekanism.common.tile.TileEntityBin;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import static io.github.betapetey.eventtrail.adapters.AdapterKey.MEKANISM_BIN;
import static io.github.betapetey.eventtrail.inventory.core.TransactionDirection.DEPOSIT;
import static io.github.betapetey.eventtrail.inventory.core.TransactionDirection.WITHDRAWAL;

@Pseudo
@Mixin(targets = "mekanism.common.block.basic.BlockBin", remap = false)
abstract class MekanismBinMixin {
    @Unique
    private static final String EVENTTRAIL_BIN_USE = "useItemOn(Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;"
            + "Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)"
            + "Lnet/minecraft/world/ItemInteractionResult;";
    @Unique
    private static final String EVENTTRAIL_BIN_ATTACK = "attack(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;)V";

    @WrapMethod(method = EVENTTRAIL_BIN_USE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$binDeposit(ItemStack offered, BlockState state, Level level, BlockPos pos,
                                                        Player player, InteractionHand hand, BlockHitResult hit,
                                                        Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binDeposit", original, once ->
                MekanismBinActions.click(level, pos, state, player, hand, DEPOSIT,
                        entity -> eventtrail$binBacking(entity), once::call),
                offered, state, level, pos, player, hand, hit);
    }

    @WrapMethod(method = EVENTTRAIL_BIN_ATTACK, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$binWithdrawal(BlockState state, Level level, BlockPos pos, Player player,
                                          Operation<Void> original) {
        HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binWithdrawal", original, once ->
                MekanismBinActions.click(level, pos, state, player, InteractionHand.MAIN_HAND, WITHDRAWAL,
                        entity -> eventtrail$binBacking(entity), once::call),
                state, level, pos, player);
    }

    @Unique
    private static MekanismBinActions.Backing eventtrail$binBacking(BlockEntity entity) {
        if (!(entity instanceof TileEntityBin tile)) return null;
        return new MekanismBinActions.Backing(tile::getBinSlot, () -> tile.getBinSlot().getStack(),
                tile.getDirection(), tile.getTier() == BinTier.CREATIVE);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_USE, at = @At(value = "INVOKE",
            target = "Lmekanism/common/inventory/slot/BinInventorySlot;insertItem(Lnet/minecraft/world/item/ItemStack;"
                    + "Lmekanism/api/Action;Lmekanism/api/AutomationType;)Lnet/minecraft/world/item/ItemStack;",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 2, expect = 2, allow = 2)
    private ItemStack eventtrail$binInsert(BinInventorySlot slot, ItemStack offered, Action action,
                                           AutomationType automation, Operation<ItemStack> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binInsert", original, once ->
                MekanismBinActions.insert(slot, offered, action == Action.EXECUTE && automation == AutomationType.MANUAL,
                        once::call), slot, offered, action, automation);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_USE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;setItemInHand(Lnet/minecraft/world/InteractionHand;"
                    + "Lnet/minecraft/world/item/ItemStack;)V", remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$binWriteHand(Player player, InteractionHand hand, ItemStack remainder,
                                         Operation<Void> original) {
        HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binWriteHand", original, once ->
                MekanismBinActions.writeHand(player, hand, remainder, once::call), player, hand, remainder);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_USE, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/core/NonNullList;set(ILjava/lang/Object;)Ljava/lang/Object;",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private Object eventtrail$binWriteCell(NonNullList<?> cells, int index, Object remainder, Operation<Object> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binWriteCell", original, once ->
                MekanismBinActions.writeCell(cells, index, remainder, once::call), cells, index, remainder);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_ATTACK, at = @At(value = "INVOKE",
            target = "Lmekanism/common/inventory/slot/BinInventorySlot;shrinkStack(ILmekanism/api/Action;)I",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 2, expect = 2, allow = 2)
    private int eventtrail$binShrink(BinInventorySlot slot, int requested, Action action, Operation<Integer> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binShrink", original, once ->
                MekanismBinActions.shrink(slot, requested, action == Action.EXECUTE, once::call),
                slot, requested, action);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_ATTACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Inventory;add(Lnet/minecraft/world/item/ItemStack;)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$binDeliver(Inventory inventory, ItemStack offered, Operation<Boolean> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binDeliver", original, once ->
                MekanismBinActions.deliver(inventory, offered, once::call), inventory, offered);
    }

    @WrapOperation(method = EVENTTRAIL_BIN_ATTACK, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z",
            remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$binEject(Level level, Entity entity, Operation<Boolean> original) {
        return HookGuard.wrap(MEKANISM_BIN, "hook:MekanismBinMixin.binEject", original, once ->
                MekanismBinActions.eject(level, entity, once::call), level, entity);
    }
}
