package io.github.betapetey.eventtrail.events.submarine;

import io.github.betapetey.eventtrail.events.platform.ExplosionRemovalAudit;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Records the Underwater Mine's block removals through the shared explosion bracket. */
public final class CreateSubmarineMineBlasts {
    public static final String MINE_BLOCK_ID = "create_submarine:underwater_mine";

    private static final ExplosionRemovalAudit.Cause CAUSE = ExplosionRemovalAudit.Cause.neutral(
            ResourceLocation.fromNamespaceAndPath("create_submarine", "underwater_mine"));

    private CreateSubmarineMineBlasts() {
    }

    public static BlockPos center(double x, double y, double z) {
        return BlockPos.containing(new Vec3(x, y, z));
    }

    public static <T> T blast(Level level, BlockPos center, ExplosionRemovalAudit.Body<T> explode) {
        return ExplosionRemovalAudit.run(level, center, CAUSE, explode);
    }

    public static <T> T removal(Level level, BlockPos position, ExplosionRemovalAudit.Body<T> removeBlock) {
        return ExplosionRemovalAudit.around(level, position, removeBlock);
    }
}
