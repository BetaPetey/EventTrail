package io.github.betapetey.eventtrail.mixin.quark;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "org.violetmoon.quark.content.tools.item.SeedPouchItem", remap = false)
abstract class QuarkSeedPouchPlantingMixin {
    private static final String CONTEXT = "Lnet/minecraft/world/item/context/UseOnContext;";
    private static final String RESULT = "Lnet/minecraft/world/InteractionResult;";
    private static final String STACK = "Lnet/minecraft/world/item/ItemStack;";
    private static final String CONTENTS =
            "Lorg/violetmoon/quark/content/tools/item/SeedPouchItem$PouchContents;";
    private static final String NATIVE_USE = "lambda$useOn$4(" + CONTEXT + CONTENTS + ")" + RESULT;

    @WrapMethod(method = "useOn(" + CONTEXT + ")" + RESULT, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$use(UseOnContext context, Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSeedPouchPlantingMixin.use", original,
                once -> PlayerActionScopes.observeQuarkPlantingUse(context, once::call), context);
    }

    @WrapOperation(method = NATIVE_USE,
            at = @At(value = "INVOKE", target = STACK + "copy()" + STACK, ordinal = 0),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$seed(ItemStack representative, Operation<ItemStack> original,
                                      @Local(argsOnly = true) UseOnContext context) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSeedPouchPlantingMixin.seed", original, once -> {
            once.call();
            PlayerActionScopes.observeQuarkPlantingSeed(context, representative);
        }, representative);
    }

    @WrapOperation(method = NATIVE_USE,
            at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/items/ItemHandlerHelper;insertItem("
                    + "Lnet/neoforged/neoforge/items/IItemHandler;" + STACK + "Z)" + STACK),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$chest(IItemHandler handler, ItemStack offered, boolean simulate,
                                       Operation<ItemStack> original, @Local(argsOnly = true) UseOnContext context) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSeedPouchPlantingMixin.chest", original, once -> {
            int before = offered.getCount();
            ItemStack remainder = once.call();
            PlayerActionScopes.observeQuarkPlantingChestDebit(context, before - remainder.getCount());
        }, handler, offered, simulate);
    }

    @WrapOperation(method = "placeSeed(" + CONTENTS + CONTEXT + STACK + "Lnet/minecraft/core/BlockPos;)" + RESULT,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/Item;useOn(" + CONTEXT + ")" + RESULT,
                    ordinal = 1),
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$plant(Item item, UseOnContext seedContext,
                                               Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.QUARK, "hook:QuarkSeedPouchPlantingMixin.plant", original,
                once -> PlayerActionScopes.observeQuarkPlantingAttempt(item, seedContext, once::call), item, seedContext);
    }
}
