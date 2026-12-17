package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** Proof of one Mekanism Generators blade transfer at the server's native block-use boundary. */
final class TurbineRotorActions {
    private static final String ROTOR = "mekanism.generators.common.block.turbine.BlockTurbineRotor";
    private static final String HOLDER = "mekanism.generators.common.tile.turbine.TileEntityTurbineRotor";
    private static final String BLADE = "mekanism.generators.common.item.ItemTurbineBlade";
    private static final ResourceLocation BLADE_ID =
            ResourceLocation.fromNamespaceAndPath("mekanismgenerators", "turbine_blade");
    private static final int CAPACITY = 2;
    // Inventory contains main, armour, then offhand.
    private static final int OFFHAND_SLOT = DirectStoreActions.PLAYER_SLOTS - 1;

    private static final ClassValue<Field> BLADES = new ClassValue<>() {
        @Override
        protected Field computeValue(Class<?> holder) {
            try {
                Field field = holder.getDeclaredField("blades");
                if (field.getType() == int.class) return field;
                throw new IllegalStateException("Rotor blade count is not an int");
            } catch (NoSuchFieldException failure) {
                throw new IllegalStateException("Rotor blade count is unavailable", failure);
            }
        }
    };

    private TurbineRotorActions() {}

    static boolean isRotor(Block block) {
        return block.getClass().getName().equals(ROTOR);
    }

    static boolean isHolder(BlockEntity holder) {
        return holder != null && holder.getClass().getName().equals(HOLDER);
    }

    static Item registeredBlade() {
        Item item = BuiltInRegistries.ITEM.get(BLADE_ID);
        return item.getClass().getName().equals(BLADE) ? item : null;
    }

    private record Cell(BlockPos position, BlockEntity holder, int blades) {}

    static Witness capture(ServerPlayer player, ServerLevel level, BlockPos clicked, Block block, InteractionHand hand,
                           Inventory inventory) {
        if (hand == null) return null;
        Item blade = registeredBlade();
        if (blade == null) return null;
        boolean taking = player.isShiftKeyDown();
        ItemStack held = player.getItemInHand(hand);
        if (taking ? !held.isEmpty() && (!held.is(blade) || held.getCount() >= held.getMaxStackSize()) : !held.is(blade)) {
            return null;
        }

        List<Cell> column = column(level, clicked, block);
        if (column.isEmpty()) return null;
        int clickedIndex = 0;
        while (!column.get(clickedIndex).position().equals(clicked)) clickedIndex++;
        int expectedIndex = taking ? takeIndex(column, clickedIndex) : putIndex(column, clickedIndex);
        if (expectedIndex < 0) return null;

        Cell destination = column.get(expectedIndex);
        BlockPos position = destination.position();
        String dimension = level.dimension().location().toString();
        ContainerTarget nativeTarget = ContainerTarget.block(dimension, position, block.getName().getString(),
                BackingContextKind.WORLD_BLOCK,
                dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ());
        var binding = PhysicalContainerLocationBinding.capture(level, nativeTarget, List.of(destination.holder()),
                () -> level.hasChunkAt(position) && level.getBlockState(position).getBlock() == block);
        if (binding.isEmpty()) return null;

        int selected = inventory.selected;
        int slot = hand == InteractionHand.MAIN_HAND ? selected : OFFHAND_SLOT;
        List<ItemStack> before = new ArrayList<>(inventory.getContainerSize());
        for (int index = 0; index < inventory.getContainerSize(); index++) {
            before.add(inventory.getItem(index).copy());
        }
        if (!ItemStack.matches(held, before.get(slot))) return null;
        ItemStack moved = held.isEmpty() ? new ItemStack(blade) : held.copyWithCount(1);
        ItemStack after = held.copy();
        if (!player.isCreative()) {
            // The three native branches are put (shrink), empty-hand take (set), and partial-stack take (grow).
            if (!taking) after.shrink(1);
            else if (held.isEmpty()) after = moved.copy();
            else after.grow(1);
        }
        var direction = taking ? TransactionDirection.WITHDRAWAL : TransactionDirection.DEPOSIT;
        return new Witness(level, clicked, block, hand, selected, slot, taking, player.isCreative(), before, after,
                column, expectedIndex, binding.orElseThrow(), new Transfer(direction, InventoryItemIdentity.of(moved), 1));
    }

    /** addBlade(true) descends through available capacity before trying the local rotor and addBlade(false) above. */
    private static int putIndex(List<Cell> column, int index) {
        while (index > 0 && column.get(index - 1).blades() < CAPACITY) index--;
        while (index < column.size() && column.get(index).blades() == CAPACITY) index++;
        return index < column.size() ? index : -1;
    }

    /** removeBlade() prefers an occupied upper rotor, then takes locally or descends through empty rotors. */
    private static int takeIndex(List<Cell> column, int index) {
        while (index + 1 < column.size() && column.get(index + 1).blades() > 0) index++;
        while (index >= 0 && column.get(index).blades() == 0) index--;
        return index;
    }

    private static List<Cell> column(ServerLevel level, BlockPos clicked, Block block) {
        Cell center = read(level, clicked, block);
        if (center == null) return List.of();
        List<Cell> cells = new ArrayList<>();
        for (Cell cell = read(level, clicked.below(), block); cell != null;
             cell = read(level, cell.position().below(), block)) {
            cells.add(cell);
        }
        Collections.reverse(cells);
        cells.add(center);
        for (Cell cell = read(level, clicked.above(), block); cell != null;
             cell = read(level, cell.position().above(), block)) {
            cells.add(cell);
        }
        return cells;
    }

    private static Cell read(ServerLevel level, BlockPos position, Block block) {
        if (level.isOutsideBuildHeight(position)) return null;
        if (!level.hasChunkAt(position)) throw new IllegalStateException("Rotor column lost its loaded chunk");
        BlockEntity holder = level.getBlockEntity(position);
        BlockState state = level.getBlockState(position);
        if (state.getBlock() != block && !isHolder(holder)) return null;
        if (state.getBlock() != block || !isHolder(holder) || holder.isRemoved() || holder.getLevel() != level
                || !position.equals(holder.getBlockPos()) || holder.getBlockState().getBlock() != block) {
            throw new IllegalStateException("Rotor column lost its holder backing");
        }
        try {
            int blades = BLADES.get(holder.getClass()).getInt(holder);
            if (blades < 0 || blades > CAPACITY) throw new IllegalStateException("Rotor blade count is out of range");
            return new Cell(position, holder, blades);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Rotor blade count could not be read", failure);
        }
    }

    static final class Witness {
        private final ServerLevel level;
        private final BlockPos clicked;
        private final Block block;
        private final InteractionHand hand;
        private final int selected;
        private final int slot;
        private final boolean taking;
        private final boolean creative;
        private final List<ItemStack> before;
        private final ItemStack afterHand;
        private final List<Cell> column;
        private final int changedIndex;
        private final PhysicalContainerLocationBinding binding;
        private final Transfer transfer;
        private boolean seen;
        private boolean ambiguous;
        private boolean committed;

        private Witness(ServerLevel level, BlockPos clicked, Block block, InteractionHand hand, int selected, int slot,
                        boolean taking, boolean creative, List<ItemStack> before, ItemStack afterHand, List<Cell> column,
                        int changedIndex, PhysicalContainerLocationBinding binding, Transfer transfer) {
            this.level = level;
            this.clicked = clicked;
            this.block = block;
            this.hand = hand;
            this.selected = selected;
            this.slot = slot;
            this.taking = taking;
            this.creative = creative;
            this.before = before;
            this.afterHand = afterHand;
            this.column = column;
            this.changedIndex = changedIndex;
            this.binding = binding;
            this.transfer = transfer;
        }

        BlockPos position() {
            return column.get(changedIndex).position();
        }

        boolean enter(ServerPlayer actor, BlockState state, ItemStack usedStack, InteractionHand usedHand,
                      boolean admitted, long commandAtBegin) {
            committed = false;
            if (seen) {
                ambiguous = true;
                return false;
            }
            seen = true;
            // The scope chooses this actor, clicked position and hand. The native call must still see that preimage.
            return admitted && state == level.getBlockState(clicked) && usedHand == hand
                    && usedStack == actor.getItemInHand(hand) && CommandEntryCount.count() == commandAtBegin
                    && current(actor, false);
        }

        void complete(ServerPlayer actor, ItemInteractionResult result, boolean admitted, long commandAtBegin) {
            // CONSUME on the admitted blade or empty-hand route follows the corresponding native blade call's success.
            committed = !ambiguous && admitted && result == ItemInteractionResult.CONSUME
                    && CommandEntryCount.count() == commandAtBegin && current(actor, true);
        }

        Optional<ContainerTarget> resolve(ServerPlayer actor) {
            return committed && current(actor, true) ? binding.currentTarget() : Optional.empty();
        }

        Transfer transfer() {
            return transfer;
        }

        private boolean current(ServerPlayer actor, boolean after) {
            if (actor.isShiftKeyDown() != taking || actor.isCreative() != creative) return false;
            Inventory inventory = actor.getInventory();
            if (inventory.selected != selected || inventory.getContainerSize() != before.size()) return false;
            for (int index = 0; index < before.size(); index++) {
                ItemStack expected = after && index == slot ? afterHand : before.get(index);
                if (!ItemStack.matches(expected, inventory.getItem(index))) return false;
            }
            List<Cell> now = column(level, clicked, block);
            if (now.size() != column.size()) return false;
            for (int index = 0; index < column.size(); index++) {
                Cell original = column.get(index);
                Cell current = now.get(index);
                int delta = after && index == changedIndex ? (taking ? -1 : 1) : 0;
                if (current.holder() != original.holder() || !current.position().equals(original.position())
                        || current.blades() != original.blades() + delta) return false;
            }
            return true;
        }
    }
}
