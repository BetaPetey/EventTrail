package io.github.betapetey.eventtrail.mixin.transferlabels;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.adapters.hooks.HookSite;
import io.github.betapetey.eventtrail.inventory.adapters.transferlabels.TransferLabelsRemovals;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Wraps LabelStorage.removeLabel so the whole removal is attributed to its host position and face. */
@Pseudo
@Mixin(targets = "com.buuz135.transfer_labels.storage.LabelStorage", remap = false)
abstract class TransferLabelsStorageMixin {
    @WrapMethod(method = "removeLabel(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)V",
            remap = false, require = 0, expect = 0)
    @HookSite(require = 1, expect = 1, allow = 1)
    private static void eventtrail$removal(Player player, ServerLevel level, BlockPos pos, Direction face,
                                          Operation<Void> original) {
        HookGuard.wrap(AdapterKey.TRANSFER_LABELS, "hook:TransferLabelsStorageMixin.removal", original, once -> {
            var removal = TransferLabelsRemovals.beginRemoval(player, level, pos, face);
            boolean completed = false;
            try {
                once.call();
                completed = true;
            } finally {
                TransferLabelsRemovals.finishRemoval(removal, completed);
            }
        }, player, level, pos, face);
    }
}
