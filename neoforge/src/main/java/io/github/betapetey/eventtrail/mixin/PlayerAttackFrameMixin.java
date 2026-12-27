package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.events.platform.ItemStrikes;
import io.github.betapetey.eventtrail.events.platform.PlayerAttackFrames;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Item 2 F4 option A (KL-3 4a): marks "this real player's own attack is running" for the synchronous extent of
 * {@code Player.attack}, so a source naming another real player inside it credits nobody. A separate class from
 * FakePlayerAttackScopeMixin, so that hook's pinned shape is unchanged. The frame holds the attacker only during the
 * call; nothing is stored on any entity.
 *
 * <p>The three other hooks tell {@link ItemStrikes} what the hand holds before the attack's first event, and which damage
 * calls are the attack's own, the blow and each sweep hit. A mod that takes such a call out of the game only costs the
 * kill line its item, so those two are not required.</p>
 */
@Mixin(Player.class)
abstract class PlayerAttackFrameMixin {
    @WrapMethod(
            method = "attack(Lnet/minecraft/world/entity/Entity;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$frameOwnAttack(Entity target, Operation<Void> original) {
        PlayerAttackFrames.Frame frame = PlayerAttackFrames.frame((Player) (Object) this);
        try {
            frame.open();
            original.call(target);
        } finally {
            frame.close();
        }
    }

    @WrapMethod(
            method = "attack(Lnet/minecraft/world/entity/Entity;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$ownSwing(Entity target, Operation<Void> swing) {
        ItemStrikes.swing((Player) (Object) this, () -> swing.call(target));
    }

    @WrapOperation(
            method = "attack(Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z"),
            require = 0,
            expect = 1,
            allow = 1)
    private boolean eventtrail$ownBlow(Entity struck, DamageSource source, float amount, Operation<Boolean> hurt) {
        return ItemStrikes.strike((Player) (Object) this, struck, source, () -> hurt.call(struck, source, amount));
    }

    @WrapOperation(
            method = "attack(Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/LivingEntity;hurt(Lnet/minecraft/world/damagesource/DamageSource;F)Z"),
            require = 0,
            expect = 1,
            allow = 1)
    private boolean eventtrail$ownSweep(LivingEntity struck, DamageSource source, float amount, Operation<Boolean> hurt) {
        return ItemStrikes.strike((Player) (Object) this, struck, source, () -> hurt.call(struck, source, amount));
    }
}
