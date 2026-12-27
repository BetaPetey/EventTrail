package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.equipment.toolbox.ToolboxInventory;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateToolboxWheelActions;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.equipment.toolbox.ToolboxBlockEntity", remap = false)
public abstract class CreateToolboxDeliveryMixin {
    private static final String TICK = "tickPlayers()V";
    private static final String TAKE = "Lcom/simibubi/create/content/equipment/toolbox/ToolboxInventory;"
            + "takeFromCompartment(IIZ)Lnet/minecraft/world/item/ItemStack;";
    private static final String SET = "Lnet/minecraft/world/entity/player/Inventory;"
            + "setItem(ILnet/minecraft/world/item/ItemStack;)V";

    @WrapMethod(method = TICK, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$tick(Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxDeliveryMixin.tick", original,
                call -> CreateToolboxWheelActions.tick((BlockEntity) (Object) this, call::call));
    }

    /** The second take in the method is the real one; the first only asks. */
    @WrapOperation(method = TICK, at = @At(value = "INVOKE", target = TAKE, ordinal = 1), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private ItemStack eventtrail$take(ToolboxInventory store, int amount, int compartment, boolean simulate,
            Operation<ItemStack> original) {
        return HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxDeliveryMixin.take", original,
                call -> CreateToolboxWheelActions.take(store, compartment, call::call),
                store, amount, compartment, simulate);
    }

    @WrapOperation(method = TICK, at = @At(value = "INVOKE", target = SET, ordinal = 0), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$receive(Inventory inventory, int slot, ItemStack stack, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxDeliveryMixin.receive", original,
                call -> CreateToolboxWheelActions.receive(inventory, slot, call::call), inventory, slot, stack);
    }
}
