package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.equipment.toolbox.ToolboxBlockEntity;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateToolboxActions;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateToolboxWheelActions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.equipment.toolbox.ToolboxEquipPacket", remap = false)
public abstract class CreateToolboxEquipMixin {
    private static final String HANDLE = "handle(Lnet/minecraft/server/level/ServerPlayer;)V";

    @Shadow @Final private BlockPos toolboxPos;
    @Shadow @Final private int hotbarSlot;

    @WrapMethod(method = HANDLE, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$equip(ServerPlayer player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxEquipMixin.equip", original,
                call -> CreateToolboxActions.equip(player, toolboxPos, hotbarSlot, call::call), player);
    }

    /** Only a choice Create accepts reaches this link; the items follow on the Toolbox's next tick. */
    @WrapOperation(method = HANDLE, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/equipment/toolbox/ToolboxBlockEntity;"
                    + "connectPlayer(ILnet/minecraft/world/entity/player/Player;I)V"), require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$connect(ToolboxBlockEntity toolbox, int compartment, Player player, int slot,
            Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxEquipMixin.connect", original, call -> {
            CreateToolboxWheelActions.chosen(toolbox, compartment, player, slot);
            call.call();
        }, toolbox, compartment, player, slot);
    }
}
