package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeAmmoUseAuditBridge;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

/**
 * Wraps {@link ProjectileWeaponItem}'s one ammunition take. A bow's release calls it after its cancel and power
 * checks; a crossbow calls it when it finishes loading, and never again when it shoots. A mod weapon or mod arrow
 * that goes through this vanilla method is covered by the same wrap.
 */
@Mixin(ProjectileWeaponItem.class)
abstract class ProjectileWeaponDrawMixin {
    @WrapMethod(
            method = "draw(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/entity/LivingEntity;)Ljava/util/List;",
            require = 1,
            expect = 1,
            allow = 1)
    private static List<ItemStack> eventtrail$ammoUseCapture(
            ItemStack weapon, ItemStack ammo, LivingEntity shooter, Operation<List<ItemStack>> original) {
        NeoForgeAmmoUseAuditBridge.Boundary boundary = NeoForgeAmmoUseAuditBridge.begin(ammo, shooter);
        List<ItemStack> drawn = original.call(weapon, ammo, shooter);
        NeoForgeAmmoUseAuditBridge.finish(boundary, drawn);
        return drawn;
    }
}
