package io.github.betapetey.eventtrail.mixin.createmobspawners;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createmobspawners.CreateMobSpawnersActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "dev.kvnmtz.createmobspawners.common.block.MechanicalSpawnerBlock", remap = false)
abstract class CreateMobSpawnersSpawnerBlockMixin {
    @WrapMethod(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$spawnerPut(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                        Player player, InteractionHand hand, BlockHitResult hit,
                                                        Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersSpawnerBlockMixin.spawnerPut",
                original, once -> {
                    var interaction = CreateMobSpawnersActions.beginInteraction(level, pos, player);
                    boolean consumed = false;
                    try {
                        ItemInteractionResult result = once.call();
                        consumed = result != null && result.consumesAction();
                    } finally {
                        CreateMobSpawnersActions.finishInteraction(interaction, consumed);
                    }
                }, stack, state, level, pos, player, hand, hit);
    }

    @WrapOperation(method = "useItemOn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;shrink(I)V", remap = false),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$spawnerDeposit(ItemStack stack, int amount, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersSpawnerBlockMixin.spawnerDeposit",
                original, once -> CreateMobSpawnersActions.deposit(stack, amount, once::call), stack, amount);
    }

    @WrapMethod(method = "useWithoutItem(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$spawnerTake(BlockState state, Level level, BlockPos pos, Player player,
                                                    BlockHitResult hit, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersSpawnerBlockMixin.spawnerTake",
                original, once -> {
                    var interaction = player.isShiftKeyDown() && player.getItemInHand(InteractionHand.MAIN_HAND).isEmpty()
                            ? CreateMobSpawnersActions.beginInteraction(level, pos, player) : null;
                    boolean consumed = false;
                    try {
                        InteractionResult result = once.call();
                        consumed = result != null && result.consumesAction();
                    } finally {
                        CreateMobSpawnersActions.finishInteraction(interaction, consumed);
                    }
                }, state, level, pos, player, hit);
    }
}
