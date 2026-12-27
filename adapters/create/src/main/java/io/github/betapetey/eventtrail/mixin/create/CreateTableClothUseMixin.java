package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateTableClothActions;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.logistics.tableCloth.TableClothBlockEntity", remap = false)
public abstract class CreateTableClothUseMixin {
    @Shadow public List<ItemStack> manuallyAddedItems;
    @Shadow public abstract boolean isShop();

    @WrapMethod(method = "use(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/ItemInteractionResult;",
            require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemInteractionResult eventtrail$use(Player player, BlockHitResult hit, Operation<ItemInteractionResult> original) {
        // The original runs only through HookGuard (CreateTableClothActions.use calls it at once when no watch).
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateTableClothUseMixin.use", original,
                call -> CreateTableClothActions.use((BlockEntity) (Object) this, player, hit,
                        this::isShop, () -> manuallyAddedItems, call::call), player, hit);
    }
}
