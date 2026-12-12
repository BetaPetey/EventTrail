package io.github.betapetey.eventtrail.mixin.create;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.create.CreateToolboxActions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.equipment.toolbox.ToolboxEquipPacket", remap = false)
public abstract class CreateToolboxEquipMixin {
    @Shadow @Final private BlockPos toolboxPos;
    @Shadow @Final private int hotbarSlot;

    @WrapMethod(method = "handle(Lnet/minecraft/server/level/ServerPlayer;)V", require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$equip(ServerPlayer player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE, "hook:CreateToolboxEquipMixin.equip", original,
                call -> CreateToolboxActions.equip(player, toolboxPos, hotbarSlot, call::call), player);
    }
}
