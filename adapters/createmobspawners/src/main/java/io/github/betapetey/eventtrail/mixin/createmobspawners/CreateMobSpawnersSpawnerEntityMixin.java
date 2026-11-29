package io.github.betapetey.eventtrail.mixin.createmobspawners;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.createmobspawners.CreateMobSpawnersActions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

@Pseudo
@Mixin(targets = "dev.kvnmtz.createmobspawners.common.block.entity.MechanicalSpawnerBlockEntity", remap = false)
abstract class CreateMobSpawnersSpawnerEntityMixin {
    @WrapMethod(method = "ejectSoulCatcher(Lnet/minecraft/server/level/ServerPlayer;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private void eventtrail$eject(ServerPlayer player, Operation<Void> original) {
        HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersSpawnerEntityMixin.eject", original,
                once -> {
                    BlockEntity spawner = (BlockEntity) (Object) this;
                    CreateMobSpawnersActions.eject(spawner.getBlockPos(), spawner.getLevel(), player, once::call);
                }, (Object) player);
    }

    @WrapOperation(method = "ejectSoulCatcher(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At(value = "INVOKE",
                    target = "Ldev/kvnmtz/createmobspawners/common/util/DropUtils;dropItemStack(Lnet/minecraft/world/level/Level;DDDLnet/minecraft/world/item/ItemStack;)Ljava/util/Set;",
                    remap = false), remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    @SuppressWarnings("rawtypes") // The wrapped method's erased return type is Set.
    private Set eventtrail$ejectDrop(Level level, double x, double y, double z, ItemStack stack,
                                     Operation<Set> original) {
        return HookGuard.wrap(AdapterKey.CREATE_MOB_SPAWNERS, "hook:CreateMobSpawnersSpawnerEntityMixin.ejectDrop",
                original, once -> CreateMobSpawnersActions.withdraw(stack, once::call), level, x, y, z, stack);
    }
}
