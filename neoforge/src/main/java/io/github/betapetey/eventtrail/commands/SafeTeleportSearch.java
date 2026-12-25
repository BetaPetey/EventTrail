package io.github.betapetey.eventtrail.commands;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.BigDripleafBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.PointedDripstoneBlock;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.WitherRoseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Where a click on a result's coordinates puts the player (Owner 8:53 PM 12-24, point 10), in this order:
 * the exact spot; on top of the block there, at its real height; the nearest safe spot within {@value #REACH} blocks
 * in every direction; a spot in water only when no dry one is there; else none.
 *
 * <p>A spot is safe when the player's whole standing body fits (the game's own collision shapes, colliding entities
 * and the world border), something solid holds the feet up, and neither the body nor the floor touches a block that
 * hurts, moves or drops the player. Nearest is by real distance from the exact spot to the feet; ties go to the
 * smaller height difference, then the higher spot, then the smaller x, then the smaller z.
 *
 * <p>Server thread only. The search reads the clicked column first and works outwards, so a neighbouring chunk that
 * is not loaded is loaded only when no nearer spot was found: at most four chunks for a player of normal size.
 */
final class SafeTeleportSearch {
    /** How far the search goes from the logged block, in blocks, in every direction. */
    static final int REACH = 8;

    private static final double EPSILON = 1.0E-7D;
    /** Two heights closer than this are the same height. */
    private static final double SAME_HEIGHT = 1.0E-6D;
    /** How far under the feet the floor is looked for. */
    private static final double FLOOR_PROBE = 1.0E-4D;
    /** Every column within reach as {dx, dz, dx² + dz²}, nearest first, then smaller x, then smaller z. */
    private static final List<int[]> COLUMNS = columnsNearestFirst();

    private final CollisionGetter level;
    private final Entity traveller;
    private final EntityDimensions size;
    private final BlockPos logged;
    private final int roof;

    /**
     * A place to stand. {@code feet} is the exact position; {@code block} is what the message names: the logged
     * position itself for the exact spot, else the block space the feet are in.
     *
     * @param nearest true when neither the exact spot nor the block's top was safe
     */
    record Spot(BlockPos block, Vec3 feet, boolean nearest) {}

    private enum Footing { NONE, WATER, DRY }

    /** A safe place in one column, with its height above the exact spot and its squared distance from it. */
    private record Candidate(int dx, int dz, double height, double rise, double distanceSquared) {
        boolean closerThan(Candidate other) {
            if (other == null) return true;
            if (distanceSquared != other.distanceSquared) return distanceSquared < other.distanceSquared;
            if (Math.abs(rise) != Math.abs(other.rise)) return Math.abs(rise) < Math.abs(other.rise);
            if (rise != other.rise) return rise > other.rise;
            if (dx != other.dx) return dx < other.dx;
            return dz < other.dz;
        }
    }

    @FunctionalInterface
    private interface ShapeVisitor {
        /** Returns true to stop the walk. */
        boolean visit(BlockState state, BlockPos position, VoxelShape shape);
    }

    private SafeTeleportSearch(
            CollisionGetter level, Entity traveller, EntityDimensions size, BlockPos logged, int roof) {
        this.level = level;
        this.traveller = traveller;
        this.size = size;
        this.logged = logged.immutable();
        this.roof = roof;
    }

    /** The place for this player at the logged position, or null when there is none within reach. */
    static Spot find(ServerLevel level, ServerPlayer player, BlockPos logged) {
        DimensionType dimension = level.dimensionType();
        int roof = dimension.hasCeiling()
                ? level.getMinBuildHeight() + dimension.logicalHeight() : Integer.MAX_VALUE;
        // The standing size, whatever the player's pose is now; it carries the player's scale attribute.
        return find(level, player, player.getDimensions(Pose.STANDING), logged, roof);
    }

    /**
     * @param traveller who goes there (its own entity never blocks it), or null
     * @param roof      the first height above the dimension's bedrock roof, or {@link Integer#MAX_VALUE} with no roof
     */
    static Spot find(CollisionGetter level, Entity traveller, EntityDimensions size, BlockPos logged, int roof) {
        return new SafeTeleportSearch(level, traveller, size, logged, roof).search();
    }

    private Spot search() {
        int x = logged.getX();
        int y = logged.getY();
        int z = logged.getZ();
        // No block of the world is within reach from this far above or below it.
        if (y < level.getMinBuildHeight() - REACH || y > level.getMaxBuildHeight() + REACH) return null;

        // The exact spot: feet in the logged block's space, or on the floor right under it. That floor can be a little
        // lower than a full block (farmland, a chest, a slab), and the block in the space itself can be low as well.
        double exactHeight = highestTop(x, z, y - 1 + SAME_HEIGHT, y + 1 - SAME_HEIGHT);
        if (Double.isNaN(exactHeight) && canSwim(x, y, z)) exactHeight = y;
        Footing exactFooting = Double.isNaN(exactHeight) ? Footing.NONE : footing(x, z, exactHeight);
        Spot exact = new Spot(logged, feet(x, exactHeight, z), false);
        if (exactFooting == Footing.DRY) return exact;

        // On top of the block there, at its real height: a full block, a fence, a machine taller than one block.
        double topHeight = topOfLoggedBlock();
        Footing topFooting = topHeight > y + 1 - SAME_HEIGHT ? footing(x, z, topHeight) : Footing.NONE;
        Spot top = new Spot(new BlockPos(x, Mth.floor(topHeight + SAME_HEIGHT), z), feet(x, topHeight, z), false);
        if (topFooting == Footing.DRY) return top;

        Candidate dry = null;
        Candidate beyondRoof = null;
        Candidate water = null;
        for (int[] column : COLUMNS) {
            if (dry != null && column[2] > dry.distanceSquared()) break;
            for (int dy = REACH; dy >= -REACH; dy--) {
                Candidate candidate = candidateIn(column, y + dy);
                if (candidate == null || dry != null && !candidate.closerThan(dry)) continue;
                Footing footing = footing(x + candidate.dx(), z + candidate.dz(), candidate.height());
                if (footing == Footing.DRY) {
                    if (isAboveRoof(candidate.height()) == isAboveRoof(y)) {
                        dry = candidate;
                    } else if (candidate.closerThan(beyondRoof)) {
                        beyondRoof = candidate;
                    }
                } else if (footing == Footing.WATER && candidate.closerThan(water)) {
                    water = candidate;
                }
            }
        }
        if (dry != null) return nearest(dry);
        // The other side of a bedrock roof is safe but cut off from the logged block, so it comes after every dry spot
        // on the block's own side.
        if (beyondRoof != null) return nearest(beyondRoof);
        if (exactFooting == Footing.WATER) return exact;
        if (topFooting == Footing.WATER) return top;
        return water == null ? null : nearest(water);
    }

    private Spot nearest(Candidate candidate) {
        int x = logged.getX() + candidate.dx();
        int z = logged.getZ() + candidate.dz();
        return new Spot(new BlockPos(x, Mth.floor(candidate.height() + SAME_HEIGHT), z),
                feet(x, candidate.height(), z), true);
    }

    private boolean isAboveRoof(double height) {
        return height >= roof;
    }

    private static Vec3 feet(int x, double height, int z) {
        return new Vec3(x + 0.5D, height, z + 0.5D);
    }

    /** The one height a player could stand at with the feet in this block space, or null; not yet checked for safety. */
    private Candidate candidateIn(int[] column, int blockY) {
        // A floor needs a real block in this space or right under it.
        if (level.isOutsideBuildHeight(blockY) && level.isOutsideBuildHeight(blockY - 1)) return null;
        int x = logged.getX() + column[0];
        int z = logged.getZ() + column[1];
        // Only the highest top can do: a body on a lower one would be inside the block that has the higher one.
        double height = highestTop(x, z, blockY - SAME_HEIGHT, blockY + 1 - SAME_HEIGHT);
        if (Double.isNaN(height)) {
            if (!canSwim(x, blockY, z)) return null;
            height = blockY;
        }
        double rise = height - logged.getY();
        return new Candidate(column[0], column[1], height, rise, column[2] + rise * rise);
    }

    /** The highest top above {@code above} and up to {@code upTo} that is under the player's feet there, or NaN. */
    private double highestTop(int x, int z, double above, double upTo) {
        AABB footprint = bodyAt(x, z, above).deflate(EPSILON);
        AABB range = new AABB(footprint.minX, above, footprint.minZ, footprint.maxX, upTo, footprint.maxZ);
        double[] highest = {Double.NaN};
        walk(range, upTo, (state, position, shape) -> {
            double top = topUnder(footprint, position, shape, above, upTo);
            if (!Double.isNaN(top) && !(top <= highest[0])) highest[0] = top;
            return false;
        });
        return highest[0];
    }

    /** The top of the logged block's own shape under the player's feet, or NaN when it has none there. */
    private double topOfLoggedBlock() {
        int x = logged.getX();
        int y = logged.getY();
        int z = logged.getZ();
        if (level.isOutsideBuildHeight(y)) return Double.NaN;
        AABB footprint = bodyAt(x, z, y).deflate(EPSILON);
        // Seen from above, as someone standing on it.
        VoxelShape shape = level.getBlockState(logged)
                .getCollisionShape(level, logged, new StandingAt(traveller, y + 2.0D));
        return topUnder(footprint, logged, shape, y, y + 2.0D);
    }

    private static double topUnder(
            AABB footprint, BlockPos position, VoxelShape shape, double above, double upTo) {
        double highest = Double.NaN;
        for (AABB box : shape.toAabbs()) {
            double top = position.getY() + box.maxY;
            if (top <= above || top > upTo) continue;
            if (position.getX() + box.minX >= footprint.maxX || position.getX() + box.maxX <= footprint.minX
                    || position.getZ() + box.minZ >= footprint.maxZ || position.getZ() + box.maxZ <= footprint.minZ) {
                continue;
            }
            if (!(top <= highest)) highest = top;
        }
        return highest;
    }

    private AABB bodyAt(int x, int z, double height) {
        return size.makeBoundingBox(x + 0.5D, height, z + 0.5D);
    }

    /** Whether a player standing here at this height is safe, and whether that is in water. */
    private Footing footing(int x, int z, double height) {
        AABB body = bodyAt(x, z, height);
        if (!level.getWorldBorder().isWithinBounds(body)) return Footing.NONE;
        AABB inside = body.deflate(EPSILON);

        boolean inWater = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int blockY = Mth.floor(inside.minY); blockY <= Mth.floor(inside.maxY); blockY++) {
            for (int blockX = Mth.floor(inside.minX); blockX <= Mth.floor(inside.maxX); blockX++) {
                for (int blockZ = Mth.floor(inside.minZ); blockZ <= Mth.floor(inside.maxZ); blockZ++) {
                    BlockState state = level.getBlockState(cursor.set(blockX, blockY, blockZ));
                    if (state.isAir()) continue;
                    FluidState fluid = state.getFluidState();
                    // Lava, and any fluid of a mod that is not water.
                    if (!fluid.isEmpty() && !isWater(fluid)) return Footing.NONE;
                    if (isHarmful(state, cursor)) return Footing.NONE;
                    inWater |= !fluid.isEmpty();
                }
            }
        }

        if (walk(inside, height, (state, position, shape) -> meets(inside, position, shape))) return Footing.NONE;

        AABB floorProbe = inside.move(0.0D, -FLOOR_PROBE, 0.0D);
        boolean[] held = {false};
        boolean harmfulFloor = walk(floorProbe, height, (state, position, shape) -> {
            if (!meets(floorProbe, position, shape)) return false;
            held[0] = true;
            return isHarmful(state, position) || givesWay(state);
        });
        if (harmfulFloor) return Footing.NONE;
        if (!held[0] && !(inWater && canSwim(x, Mth.floor(height + SAME_HEIGHT), z))) return Footing.NONE;

        // Boats, shulkers and other entities that a player bumps into.
        if (!level.getEntityCollisions(traveller, inside).isEmpty()) return Footing.NONE;
        return inWater ? Footing.WATER : Footing.DRY;
    }

    /** Water at the feet and right under them: the player floats there instead of falling. */
    private boolean canSwim(int x, int y, int z) {
        BlockPos feet = new BlockPos(x, y, z);
        return isWater(level.getFluidState(feet)) && isWater(level.getFluidState(feet.below()));
    }

    private static boolean isWater(FluidState fluid) {
        return fluid.is(FluidTags.WATER) || fluid.getType().isSame(Fluids.WATER);
    }

    /** A block that hurts whoever stands in or on it, takes them elsewhere, or is moving. */
    private boolean isHarmful(BlockState state, BlockPos position) {
        // The game's own list: fire, soul fire, lava, magma, a lit campfire, a cauldron of lava.
        if (NodeEvaluator.isBurningBlock(state)) return true;
        Block block = state.getBlock();
        if (block instanceof BaseFireBlock || block instanceof MagmaBlock || block instanceof CactusBlock
                || block instanceof PowderSnowBlock || block instanceof SweetBerryBushBlock
                || block instanceof WitherRoseBlock || block instanceof PointedDripstoneBlock
                || block instanceof BubbleColumnBlock || block instanceof Portal
                || state.is(BlockTags.PORTALS) || state.is(Blocks.MOVING_PISTON)) {
            return true;
        }
        // A mod's portal can come without any sign the game knows (Draconic Evolution's does); its ID still says it.
        if (BuiltInRegistries.BLOCK.getKey(block).getPath().endsWith("portal")) return true;
        if (block instanceof CampfireBlock && state.hasProperty(CampfireBlock.LIT)
                && state.getValue(CampfireBlock.LIT)) {
            return true;
        }
        // What a mod says of its own block, asked the way the game asks it for mobs.
        PathType declared = state.getBlockPathType(level, position, null);
        return declared == PathType.LAVA || declared == PathType.POWDER_SNOW
                || declared == PathType.DAMAGE_FIRE || declared == PathType.DAMAGE_OTHER
                || declared == PathType.DAMAGE_CAUTIOUS || declared == PathType.DANGER_FIRE
                || declared == PathType.DANGER_OTHER || declared == PathType.DANGER_POWDER_SNOW;
    }

    /** A floor that drops whoever steps on it. */
    private static boolean givesWay(BlockState state) {
        return state.getBlock() instanceof BigDripleafBlock;
    }

    private static boolean meets(AABB box, BlockPos position, VoxelShape shape) {
        for (AABB part : shape.toAabbs()) {
            if (box.intersects(
                    position.getX() + part.minX, position.getY() + part.minY, position.getZ() + part.minZ,
                    position.getX() + part.maxX, position.getY() + part.maxY, position.getZ() + part.maxZ)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Visits every collision shape that can reach the box, as the game's own walk does
     * ({@code net.minecraft.world.level.BlockCollisions}): the blocks in the box, and one block further those whose
     * shape is larger than their block. The game's walk asks each block for its shape as seen from where the player is
     * now; here it's seen from the height the player would stand at (scaffolding, for example, answers differently).
     *
     * @return true when the visitor stopped the walk
     */
    private boolean walk(AABB box, double feetHeight, ShapeVisitor visitor) {
        int minX = Mth.floor(box.minX - EPSILON) - 1;
        int maxX = Mth.floor(box.maxX + EPSILON) + 1;
        int minY = Mth.floor(box.minY - EPSILON) - 1;
        int maxY = Mth.floor(box.maxY + EPSILON) + 1;
        int minZ = Mth.floor(box.minZ - EPSILON) - 1;
        int maxZ = Mth.floor(box.maxZ + EPSILON) + 1;
        CollisionContext context = new StandingAt(traveller, feetHeight);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            boolean edgeY = y == minY || y == maxY;
            for (int x = minX; x <= maxX; x++) {
                boolean edgeX = x == minX || x == maxX;
                if (edgeX && edgeY) continue;
                for (int z = minZ; z <= maxZ; z++) {
                    boolean edgeZ = z == minZ || z == maxZ;
                    if (edgeZ && (edgeX || edgeY)) continue;
                    boolean edge = edgeX || edgeY || edgeZ;
                    cursor.set(x, y, z);
                    BlockState state = edgeX || edgeZ ? loadedNeighbour(cursor) : level.getBlockState(cursor);
                    if (state.isAir() || edge && !state.hasLargeCollisionShape()) continue;
                    VoxelShape shape = state.getCollisionShape(level, cursor, context);
                    if (!shape.isEmpty() && visitor.visit(state, cursor, shape)) return true;
                }
            }
        }
        return false;
    }

    /** A block beside the player's column; as in the game's own walk, a chunk that isn't loaded counts as empty. */
    private BlockState loadedNeighbour(BlockPos position) {
        BlockGetter chunk = level.getChunkForCollisions(position.getX() >> 4, position.getZ() >> 4);
        return chunk == null ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(position);
    }

    private static List<int[]> columnsNearestFirst() {
        List<int[]> columns = new ArrayList<>();
        for (int dx = -REACH; dx <= REACH; dx++) {
            for (int dz = -REACH; dz <= REACH; dz++) {
                columns.add(new int[] {dx, dz, dx * dx + dz * dz});
            }
        }
        // A stable sort, so columns at the same distance keep the smaller x, then the smaller z, first.
        columns.sort(Comparator.comparingInt(column -> column[2]));
        return List.copyOf(columns);
    }

    /** The player as blocks see it when they work out their shape: standing upright with the feet at this height. */
    private static final class StandingAt extends EntityCollisionContext {
        StandingAt(Entity traveller, double feetHeight) {
            super(false, feetHeight,
                    traveller instanceof LivingEntity living ? living.getMainHandItem() : ItemStack.EMPTY,
                    fluid -> false, traveller);
        }
    }
}
