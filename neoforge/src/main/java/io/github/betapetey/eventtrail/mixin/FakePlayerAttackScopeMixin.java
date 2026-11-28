package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.EntityRemovalKills;
import io.github.betapetey.eventtrail.events.platform.FakePlayerAttackGuard;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Fix 4a: marks "a FakePlayer attack is in progress" for the synchronous extent of a FakePlayer's own vanilla
 * {@code Player.attack}. Presence only: no attacker, target or source is kept. Every other attack goes to
 * GF-ENTITYREMOVAL's attack frame, which opens only for an admitted real player's attack made by his own attack packet
 * on that same target (bound B2) and otherwise opens nothing; a FakePlayer never reaches it.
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
                original.call(target);
            }
            return;
        }
        try {
            original.call(target);
        } finally {
            FakePlayerAttackGuard.exit();
        }
    }
}
