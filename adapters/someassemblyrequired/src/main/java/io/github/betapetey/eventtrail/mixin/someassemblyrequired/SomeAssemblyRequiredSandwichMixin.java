package io.github.betapetey.eventtrail.mixin.someassemblyrequired;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.someassemblyrequired.SomeAssemblyRequiredActions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "someassemblyrequired.block.SandwichBlockEntity", remap = false)
abstract class SomeAssemblyRequiredSandwichMixin {
    @WrapMethod(method = "useItemOn(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$sandwichAdd(ItemStack stack, Player player, InteractionHand hand,
                                                         Operation<ItemInteractionResult> original) {
        return HookGuard.wrap(AdapterKey.SOME_ASSEMBLY_REQUIRED, "hook:SomeAssemblyRequiredSandwichMixin.sandwichAdd",
                original, once -> SomeAssemblyRequiredActions.add((Object) this, stack, player, hand, once::call),
                stack, player, hand);
    }

    @WrapMethod(method = "useWithoutItem(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/InteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$sandwichTake(Player player, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.SOME_ASSEMBLY_REQUIRED, "hook:SomeAssemblyRequiredSandwichMixin.sandwichTake",
                original, once -> SomeAssemblyRequiredActions.takeOut((Object) this, player, once::call), player);
    }

    @WrapOperation(method = "useWithoutItem(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$sandwichSpill(Level level, Entity entity, Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SOME_ASSEMBLY_REQUIRED, "hook:SomeAssemblyRequiredSandwichMixin.sandwichSpill",
                original, once -> SomeAssemblyRequiredActions.spill(level, entity, once::call), level, entity);
    }
}
