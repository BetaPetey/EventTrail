package io.github.betapetey.eventtrail.mixin.supplementaries;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.DispensibleContainerItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * What a slingshot shot does to the block it hits: an urn it breaks, a bucket it empties. Like the brick, its base class
 * never goes through the vanilla method whose hook opens a player's impact scope.
 *
 * <p>What it then pours or places can land in the very spot of the urn it just broke, so the scope of the hit writes its
 * rows first, and the pour or the placement gets a scope of its own. A block item goes through the ordinary placement,
 * which logs the shooter's block itself and keeps it out of that scope. An item the mod gives a block of its own (a stick,
 * a rod, a pancake, gunpowder, a book) is placed without the ordinary placement, so that scope logs it. One that only
 * joins a block of its own kind already there (a second pancake on a pancake) is not logged.</p>
 */
@Mixin(targets = "net.mehvahdjukaar.supplementaries.common.entities.SlingshotProjectileEntity", remap = false)
abstract class SupplementariesSlingshotImpactMixin {
    @Unique
    private PlayerActionScopes.Scope eventtrail$struck;
    @Unique
    private BlockHitResult eventtrail$struckAt;

    @WrapMethod(method = "onHitBlock(Lnet/minecraft/world/phys/BlockHitResult;)V", remap = false, require = 0,
            expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$shotHit(BlockHitResult hit, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesSlingshotImpactMixin.shotHit", original, once -> {
            try (var scope = PlayerActionScopes.openImpact((Projectile) (Object) this, hit)) {
                this.eventtrail$struck = scope;
                this.eventtrail$struckAt = hit;
                once.call();
            } finally {
                this.eventtrail$struck = null;
                this.eventtrail$struckAt = null;
            }
        }, hit);
    }

    @WrapOperation(method = "onHitBlock(Lnet/minecraft/world/phys/BlockHitResult;)V", at = @At(value = "INVOKE",
            target = "Lnet/mehvahdjukaar/supplementaries/SuppPlatformStuff;dispenseContent("
                    + "Lnet/minecraft/world/item/DispensibleContainerItem;Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/phys/BlockHitResult;Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/world/entity/player/Player;)V"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$pourShotBucket(DispensibleContainerItem item, ItemStack stack, BlockHitResult hit,
            Level level, Player player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesSlingshotImpactMixin.pourShotBucket",
                original, once -> {
                    if (this.eventtrail$struck != null) this.eventtrail$struck.close();
                    try (var scope = PlayerActionScopes.openImpact((Projectile) (Object) this, hit)) {
                        once.call();
                    }
                }, item, stack, hit, level, player);
    }

    @WrapOperation(method = "onHitBlock(Lnet/minecraft/world/phys/BlockHitResult;)V", at = @At(value = "INVOKE",
            target = "Lnet/mehvahdjukaar/supplementaries/common/utils/ItemsUtil;place(Lnet/minecraft/world/item/Item;"
                    + "Lnet/minecraft/world/item/context/BlockPlaceContext;)Lnet/minecraft/world/InteractionResult;"),
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private InteractionResult eventtrail$placeShotBlock(Item item, BlockPlaceContext context,
            Operation<InteractionResult> original) {
        return HookGuard.wrap(AdapterKey.SUPPLEMENTARIES, "hook:SupplementariesSlingshotImpactMixin.placeShotBlock",
                original, once -> {
                    if (this.eventtrail$struck != null) this.eventtrail$struck.close();
                    try (var scope = PlayerActionScopes.openImpact((Projectile) (Object) this,
                            this.eventtrail$struckAt)) {
                        once.call();
                    }
                }, item, context);
    }
}
