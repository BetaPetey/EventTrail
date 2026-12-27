package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateCopycatActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.decoration.copycat.CopycatBlock", remap = false)
public abstract class CreateCopycatMixin {
    @WrapMethod(method = "setPlacedBy(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/LivingEntity;"
            + "Lnet/minecraft/world/item/ItemStack;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$placed(Level level, BlockPos pos, BlockState state, LivingEntity placer, ItemStack stack,
            Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateCopycatMixin.placed", original,
                call -> CreateCopycatActions.placed(level, pos, placer, call::call), level, pos, state, placer, stack);
    }

    @WrapMethod(method = "onSneakWrenched(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/item/context/UseOnContext;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$dismantled(BlockState state, UseOnContext context,
            Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateCopycatMixin.dismantled", original,
                call -> CreateCopycatActions.dismantled(context, call::call), state, context);
    }
}
