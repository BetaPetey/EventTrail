package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.SupplementariesPickupAuditBridge;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.events.ServerEvents", remap = false)
abstract class SupplementariesQuiverPickupMixin {
    @Unique
    private static final String TAKE_ARROW = "takeArrow(Lnet/minecraft/world/entity/Entity;"
            + "Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)Z";

    @WrapOperation(method = "onItemPickup(Lnet/minecraft/world/entity/item/ItemEntity;"
            + "Lnet/minecraft/world/entity/player/Player;)Z", at = @At(value = "INVOKE",
            target = "Lnet/mehvahdjukaar/supplementaries/common/events/ServerEvents;" + TAKE_ARROW),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$groundQuiver(Entity source, Player player, ItemStack arrows,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesQuiverPickupMixin.groundQuiver",
                original, once -> SupplementariesPickupAuditBridge.quiverPickup(source, player, arrows, once::call),
                source, player, arrows);
    }

    /**
     * A shot arrow that stuck in a block. The mod offers it to the Quiver at the head of the game's own touch and ends
     * the touch if the Quiver took it, so the game's arrow pickup ({@code ArrowPickupMixin}) never sees the same arrow.
     */
    @WrapOperation(method = "onArrowPickup(Lnet/minecraft/world/entity/projectile/AbstractArrow;"
            + "Lnet/minecraft/world/entity/player/Player;Ljava/util/function/Supplier;)Z", at = @At(value = "INVOKE",
            target = "Lnet/mehvahdjukaar/supplementaries/common/events/ServerEvents;" + TAKE_ARROW),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static boolean eventtrail$shotQuiver(Entity source, Player player, ItemStack arrows,
            Operation<Boolean> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesQuiverPickupMixin.shotQuiver",
                original, once -> SupplementariesPickupAuditBridge.quiverPickup(source, player, arrows, once::call),
                source, player, arrows);
    }

    @WrapOperation(method = TAKE_ARROW, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;setCount(I)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$quiverRemainder(ItemStack stack, int count, Operation<Void> original,
            Entity source, Player player) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesQuiverPickupMixin.quiverRemainder",
                original, once -> SupplementariesPickupAuditBridge.quiverSetCount(source, player, stack, once::call),
                stack, count);
    }

    @WrapOperation(method = TAKE_ARROW, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;set(Lnet/minecraft/core/component/DataComponentType;"
                    + "Ljava/lang/Object;)Ljava/lang/Object;"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static <T> T eventtrail$quiverCommit(ItemStack quiver, DataComponentType<T> component, T value,
            Operation<T> original, Entity source, Player player, ItemStack arrows) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesQuiverPickupMixin.quiverCommit",
                original, once -> SupplementariesPickupAuditBridge.quiverSetComponent(
                        source, player, arrows, quiver, component, value, once::call), quiver, component, value);
    }
}
