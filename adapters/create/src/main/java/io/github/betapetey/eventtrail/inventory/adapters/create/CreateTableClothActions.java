package io.github.betapetey.eventtrail.inventory.adapters.create;

import io.github.betapetey.eventtrail.events.platform.DirectStoreActions;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Evidence from Create's synchronous use of an ordinary Table Cloth. */
public final class CreateTableClothActions {
    private CreateTableClothActions() {
    }

    public static boolean watching() {
        return DirectStoreActions.hasClothWatch();
    }

    public static ItemInteractionResult use(BlockEntity holder, Player player, BlockHitResult hit,
                                            BooleanSupplier shop, Supplier<List<ItemStack>> items,
                                            Supplier<ItemInteractionResult> original) {
        if (!watching()) return original.get();
        var witness = DirectStoreActions.openClothUse(holder, player, hit.getBlockPos());
        if (witness == null) return original.get();
        try {
            witness.atHead(shop.getAsBoolean(), items.get());
            var result = original.get();
            witness.atReturn(shop.getAsBoolean(), items.get());
            return result;
        } finally {
            DirectStoreActions.noteClothUse(witness);
        }
    }
}
