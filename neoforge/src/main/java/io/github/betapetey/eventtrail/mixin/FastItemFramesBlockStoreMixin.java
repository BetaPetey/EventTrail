package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Observes the vanilla methods called on FastItemFrames' block-owned receiver. */
@Mixin(ItemFrame.class)
abstract class FastItemFramesBlockStoreMixin {
    @Unique
    private static final StackWalker EVENTTRAIL_FRAME_CALLER = StackWalker.getInstance();
    @Unique
    private static final String EVENTTRAIL_FRAME_USE =
            "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;";
    @Unique
    private static final String EVENTTRAIL_FRAME_BREAK =
            "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/player/Player;"
                    + "Lnet/minecraft/world/item/ItemStack;)Lfuzs/puzzleslib/api/event/v1/core/EventResult;";

    @WrapMethod(
            method = "interact(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)"
                    + "Lnet/minecraft/world/InteractionResult;",
            require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$observeFrameUse(Player player, InteractionHand hand,
                                                         Operation<InteractionResult> original) {
        if (!PlayerActionScopes.watchingFastItemFrames()
                || !eventtrail$frameCaller("fuzs.fastitemframes.world.level.block.ItemFrameBlock",
                        "useItemOn", EVENTTRAIL_FRAME_USE)) {
            return original.call(player, hand);
        }
        return PlayerActionScopes.observeFrameUse((ItemFrame) (Object) this, player, hand,
                () -> original.call(player, hand));
    }

    @WrapMethod(method = "hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z", require = 1, expect = 1, allow = 1)
    private boolean eventtrail$observeFrameHurt(DamageSource source, float amount, Operation<Boolean> original) {
        if (!PlayerActionScopes.watchingFastItemFrames() || amount != 1.0F
                || !eventtrail$frameCaller("fuzs.fastitemframes.handler.ItemFrameHandler", "onBreakBlock",
                        EVENTTRAIL_FRAME_BREAK)) {
            return original.call(source, amount);
        }
        return PlayerActionScopes.observeFrameHurt((ItemFrame) (Object) this, source,
                () -> original.call(source, amount));
    }

    @WrapOperation(
            method = "hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/decoration/ItemFrame;dropItem(Lnet/minecraft/world/entity/Entity;Z)V"),
            require = 1, expect = 1, allow = 1)
    private void eventtrail$observeFrameDrop(ItemFrame receiver, Entity actor, boolean dropFrame, Operation<Void> original) {
        PlayerActionScopes.observeFrameDrop(receiver, actor, dropFrame, () -> original.call(receiver, actor, dropFrame));
    }

    @WrapOperation(
            method = "dropItem(Lnet/minecraft/world/entity/Entity;Z)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/decoration/ItemFrame;spawnAtLocation"
                            + "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/entity/item/ItemEntity;",
                    ordinal = 1),
            require = 1, expect = 1, allow = 1)
    private ItemEntity eventtrail$observeFrameSpill(ItemFrame receiver, ItemStack item, Operation<ItemEntity> original) {
        return PlayerActionScopes.observeFrameSpill(receiver, item, () -> original.call(receiver, item));
    }

    @Unique
    private static boolean eventtrail$frameCaller(String owner, String method, String descriptor) {
        try {
            return EVENTTRAIL_FRAME_CALLER.walk(frames -> frames
                    .dropWhile(frame -> frame.getClassName().equals(ItemFrame.class.getName()))
                    .findFirst()
                    .filter(frame -> frame.getClassName().equals(owner) && frame.getMethodName().equals(method)
                            && frame.getDescriptor().equals(descriptor))
                    .isPresent());
        } catch (Throwable failure) {
            // Runs inside every vanilla ItemFrame call on these required hooks: no match, so the original runs unchanged.
            PlayerActionScopes.frameCallerFailed(failure);
            return false;
        }
    }
}
