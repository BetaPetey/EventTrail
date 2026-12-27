package io.github.betapetey.eventtrail.mixin.farmersdelight;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Farmer's Delight 1.3.4: the Stove's native food placement (row farmersdelight#3). Three sites on the shared Stove
 * block entity: the constructor's return captures the original private {@code items} handler; the wrap of
 * {@code placeFood} reports the call only when its caller is the native {@code AbstractStoveBlock.tryToPlaceFoodItem}
 * (a direct or another mod's call cannot borrow the player's click); the wrap of the one {@code setStackInSlot} inside
 * {@code placeFood} reports the exact stack the native setter stored. The credit decision is in
 * {@link DirectStoreActions}; every site only forwards what the pinned code did, and the mod's call runs once.
 */
@Pseudo
@Mixin(targets = "vectorwing.farmersdelight.common.block.entity.AbstractStoveBlockEntity", remap = false)
abstract class FarmersDelightStoveEntityMixin {
    @Unique
    private static final String PLACE = "placeFood(Lnet/minecraft/world/entity/Entity;"
            + "Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/crafting/RecipeHolder;)Z";
    @Unique
    private static final String CONSTRUCT = "<init>(Lnet/minecraft/world/level/block/entity/BlockEntityType;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/world/item/crafting/RecipeType;)V";
    @Unique
    private static final String OWNER = "vectorwing.farmersdelight.common.block.entity.AbstractStoveBlockEntity";
    @Unique
    private static final String NATIVE_CALLER = "vectorwing.farmersdelight.common.block.AbstractStoveBlock";
    @Unique
    private static final String NATIVE_CALLER_METHOD = "tryToPlaceFoodItem";

    @Shadow
    @Final
    private ItemStackHandler items;
    @Unique
    private ItemStackHandler eventtrail$constructed;

    @Inject(method = CONSTRUCT, at = @At("RETURN"), require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$construct(BlockEntityType<?> type, BlockPos pos, BlockState state, RecipeType<?> recipe,
                                      CallbackInfo ci) {
        HookGuard.observe(AdapterKey.FARMERS_DELIGHT, "hook:FarmersDelightStoveEntityMixin.construct",
                () -> eventtrail$constructed = items);
    }

    @WrapMethod(method = PLACE, require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private boolean eventtrail$place(Entity actor, ItemStack food, RecipeHolder<?> recipe,
                                    Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.FARMERS_DELIGHT, "hook:FarmersDelightStoveEntityMixin.place", original, once -> {
            if (eventtrail$calledByNativePlacement()) {
                DirectStoreActions.observeStovePlacement((BlockEntity) (Object) this, actor, food,
                        eventtrail$constructed, () -> once.call());
            } else {
                once.call();
            }
        }, actor, food, recipe);
    }

    @WrapOperation(method = PLACE, at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/items/ItemStackHandler;setStackInSlot(ILnet/minecraft/world/item/ItemStack;)V",
            remap = false), require = 0, expect = 0, remap = false)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$set(ItemStackHandler handler, int slot, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.FARMERS_DELIGHT, "hook:FarmersDelightStoveEntityMixin.set", original, once -> {
            once.call();
            DirectStoreActions.noteStoveCell(handler, slot, stack);
        }, handler, slot, stack);
    }

    /**
     * True only when the first frame outside the Stove block entity, EventTrail, the wrap library and the {@code java.*}
     * frames (lambdas and reflection between them) is the native {@code AbstractStoveBlock.tryToPlaceFoodItem}; any
     * other caller, including a wrapped or replaced one, is refused.
     */
    @Unique
    private static boolean eventtrail$calledByNativePlacement() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String type = frame.getClassName();
            if (type.startsWith(OWNER) || type.startsWith("io.github.betapetey.eventtrail.")
                    || type.startsWith("com.llamalad7.mixinextras.") || type.startsWith("java.")) {
                continue;
            }
            return type.equals(NATIVE_CALLER) && frame.getMethodName().equals(NATIVE_CALLER_METHOD);
        }
        return false;
    }
}
