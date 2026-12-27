package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.betapetey.eventtrail.events.platform.FrameTakeWitness;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 9141: the witness at the frame's own write. Wraps the one {@code setItem(ItemStack)} call inside
 * {@code ItemFrame.dropItem(entity, dropSelf)} (inherited by GlowItemFrame), which empties the frame before any drop,
 * creative or doEntityDrops check. The witness reads the live frame before and after the write itself; this hook
 * passes no stack. A throw from the write poisons the take and is rethrown unchanged.
 *
 * <p>The second wrap is the one {@code dropItem} call of the frame's own {@code hurt}, the only place that still knows
 * which projectile hit: it brackets that call with a shot's token, or with none for any other damage.</p>
 */
@Mixin(ItemFrame.class)
abstract class ItemFrameTakeWitnessMixin {
    @WrapOperation(
            method = "dropItem(Lnet/minecraft/world/entity/Entity;Z)V",
            at = @At(value = "INVOKE", target =
                    "Lnet/minecraft/world/entity/decoration/ItemFrame;setItem(Lnet/minecraft/world/item/ItemStack;)V"),
            require = 1,
            expect = 1)
    private void eventtrail$witnessFrameClear(ItemFrame self, ItemStack stack, Operation<Void> original,
                                              @Local(argsOnly = true) Entity entity,
                                              @Local(argsOnly = true) boolean dropSelf) {
        FrameTakeWitness.Probe probe = FrameTakeWitness.beforeClear(self, entity, dropSelf);
        try {
            original.call(self, stack);
        } catch (Throwable failure) {
            FrameTakeWitness.failedClear(probe);
            throw failure;
        }
        FrameTakeWitness.afterClear(probe);
    }

    @WrapOperation(
            method = "hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z",
            at = @At(value = "INVOKE", target =
                    "Lnet/minecraft/world/entity/decoration/ItemFrame;dropItem(Lnet/minecraft/world/entity/Entity;Z)V"),
            require = 1,
            expect = 1)
    private void eventtrail$witnessFrameShot(ItemFrame self, Entity entity, boolean dropSelf, Operation<Void> original,
                                             @Local(argsOnly = true) DamageSource source) {
        FrameTakeWitness.Token shot = FrameTakeWitness.enterShot(self, source);
        boolean normal = false;
        try {
            original.call(self, entity, dropSelf);
            normal = true;
        } finally {
            FrameTakeWitness.exit(shot, normal);
        }
    }
}
