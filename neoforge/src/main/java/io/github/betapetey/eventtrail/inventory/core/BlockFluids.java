package io.github.betapetey.eventtrail.inventory.core;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How much of each fluid a block or a container item holds. Read only: nothing is filled or drained.
 *
 * <p>Most tanks show their fluid through NeoForge's own block capability. Two big ones show it at a few of their blocks
 * only, though a bucket works at all of them, so there the fluid is read where the mod keeps it: in the formed structure
 * of Mekanism (10.7.19.85) and in the main block of Immersive Engineering's sheet metal tank (12.4.2-194).</p>
 */
public final class BlockFluids {
    private static final String MEKANISM = "mekanism.common.";
    /** Every casing and valve of a structure. */
    private static final String STRUCTURE_BLOCK = MEKANISM + "tile.prefab.TileEntityMultiblock";
    /** Structural glass, which may stand between two structures. */
    private static final String STRUCTURE_GLASS = MEKANISM + "tile.prefab.TileEntityStructuralMultiblock";
    private static final String STRUCTURE = MEKANISM + "lib.multiblock.Structure";

    /** One exact fluid, whatever its amount. */
    public record Kind(Fluid fluid, DataComponentPatch components) {}

    private BlockFluids() {}

    /** Millibuckets of each fluid behind the block, or null when it shows none of its tanks. */
    public static Map<Kind, Long> of(Level level, BlockPos position, BlockEntity block)
            throws ReflectiveOperationException {
        List<IFluidHandler> tanks = structureTanks(block);
        if (tanks.isEmpty()) {
            IFluidHandler tank = MultiblockMachineStores.sheetMetalTank(block, level);
            if (tank == null) {
                tank = level.getCapability(Capabilities.FluidHandler.BLOCK, position, block.getBlockState(), block, null);
            }
            if (tank == null) return null;
            tanks = List.of(tank);
        }
        return totals(tanks);
    }

    /** Millibuckets of each fluid in one container item, or null when the item is no fluid container. */
    public static Map<Kind, Long> in(ItemStack container) {
        IFluidHandler inside = container.copyWithCount(1).getCapability(Capabilities.FluidHandler.ITEM);
        return inside == null ? null : totals(List.of(inside));
    }

    private static Map<Kind, Long> totals(List<IFluidHandler> tanks) {
        Map<Kind, Long> totals = new HashMap<>();
        for (IFluidHandler tank : tanks) {
            for (int index = 0; index < tank.getTanks(); index++) {
                FluidStack fluid = tank.getFluidInTank(index);
                if (!fluid.isEmpty()) {
                    totals.merge(new Kind(fluid.getFluid(), fluid.getComponentsPatch()), (long) fluid.getAmount(), Long::sum);
                }
            }
        }
        return totals;
    }

    /** The contents of every Mekanism structure the block belongs to; empty at any other block. */
    private static List<IFluidHandler> structureTanks(BlockEntity block) throws ReflectiveOperationException {
        for (Class<?> type = block.getClass(); type != null && type.getName().startsWith(MEKANISM); type = type.getSuperclass()) {
            if (type.getName().equals(STRUCTURE_BLOCK)) return contents(List.of(type.getMethod("getStructure").invoke(block)));
            if (type.getName().equals(STRUCTURE_GLASS)) {
                return contents(((Map<?, ?>) type.getMethod("getStructureMap").invoke(block)).values());
            }
        }
        return List.of();
    }

    /** A structure that is not formed has no contents, or contents that show no tank. */
    private static List<IFluidHandler> contents(Iterable<?> structures) throws ReflectiveOperationException {
        List<IFluidHandler> contents = new ArrayList<>();
        for (Object structure : structures) {
            if (!structure.getClass().getName().equals(STRUCTURE)) continue;
            if (structure.getClass().getMethod("getMultiblockData").invoke(structure) instanceof IFluidHandler tanks) {
                contents.add(tanks);
            }
        }
        return contents;
    }
}
