package io.github.betapetey.eventtrail.mixin.createoreexcavation;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createoreexcavation.CreateOreExcavationDrillActions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

@Pseudo
@Mixin(targets = "com.tom.createores.block.entity.ExcavatingBlockEntity", remap = false)
abstract class CreateOreExcavationExcavatorMixin {
    @Shadow protected ItemStack drillStack;

    @WrapMethod(method = "onClick(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$drillInsert(Player player, InteractionHand hand,
                                                        Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_ORE_EXCAVATION, "hook:CreateOreExcavationExcavatorMixin.drillInsert",
                original, once -> {
                    BlockEntity controller = (BlockEntity) (Object) this;
                    CreateOreExcavationDrillActions.insertClick(controller.getLevel(), controller.getBlockPos(), player,
                            hand, () -> drillStack, once::call);
                }, player, hand);
    }

    @WrapMethod(method = "onClick(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$drillTake(Player player, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE_ORE_EXCAVATION, "hook:CreateOreExcavationExcavatorMixin.drillTake",
                original, once -> {
                    BlockEntity controller = (BlockEntity) (Object) this;
                    CreateOreExcavationDrillActions.takeClick(controller.getLevel(), controller.getBlockPos(), player,
                            () -> drillStack, once::call);
                }, player);
    }
}
