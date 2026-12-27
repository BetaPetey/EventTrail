package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.EntityRemovalKills;
import io.github.betapetey.eventtrail.events.platform.FakePlayerAttackGuard;
import io.github.betapetey.eventtrail.events.platform.FrameTakeWitness;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Fix 4a: marks "a FakePlayer attack is in progress" for the synchronous extent of a FakePlayer's own vanilla
 * {@code Player.attack}. Presence only: no attacker, target or source is kept. Every other attack goes to
 * GF-ENTITYREMOVAL's attack frame, which opens only for an admitted real player's attack made by his own attack packet
 * on that same target (bound B2) and otherwise opens nothing; a FakePlayer never reaches it.
 *
 * <p>9141: every call, on both branches, pushes one item-frame take token and pops it in a finally. The token is
 * admitted only when this call's own attack frame opened (never for a refused or nested call); the FakePlayer branch's
 * token is masked (never admitted). A take is sealed only when the game's call returned normally.</p>
 */
@Mixin(Player.class)
abstract class FakePlayerAttackScopeMixin {
    @WrapMethod(
            method = "attack(Lnet/minecraft/world/entity/Entity;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private void eventtrail$scopeFakePlayerAttack(Entity target, Operation<Void> original) {
        if (!FakePlayerAttackGuard.enter((Player) (Object) this)) {
            try (EntityRemovalKills.Scope frame = EntityRemovalKills.openAttack((Player) (Object) this, target)) {
                FrameTakeWitness.Token token = FrameTakeWitness.enter((Player) (Object) this, target,
                        EntityRemovalKills.admitted(frame));
                boolean normal = false;
                try {
                    original.call(target);
                    normal = true;
                } finally {
                    FrameTakeWitness.exit(token, normal);
                }
            }
            return;
        }
        FrameTakeWitness.Token masked = FrameTakeWitness.enter((Player) (Object) this, target, false);
        try {
            original.call(target);
        } finally {
            try {
                FrameTakeWitness.exit(masked, false);
            } finally {
                FakePlayerAttackGuard.exit();
            }
        }
    }
}
