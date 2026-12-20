package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandlerModifiable;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Custody of the one module put by BaseBlock's accepted ModuleTools call. */
final class McjtylibModuleInstallActions {
    private static final String HANDLER = "mcjty.lib.container.GenericItemHandler";
    private static final String POWER = "mcjty.rftoolspower.modules.dimensionalcell.blocks.DimensionalCell";
    private static final String UTILITY = "mcjty.rftoolsutility.modules.";
    private static final int MAX_BACKING_SLOTS = 64;

    private static final Map<String, Route> ROUTES = Map.of(
            "rftoolsbuilder:builder", new Route(
                    "mcjty.rftoolsbuilder.modules.builder.blocks.BuilderTileEntity", 0),
            "rftoolspower:dimensionalcell", power("Normal"),
            "rftoolspower:dimensionalcell_simple", power("Simple"),
            "rftoolspower:dimensionalcell_advanced", power("Advanced"),
            "rftoolspower:dimensionalcell_creative", power("Creative"),
            "rftoolsutility:screen", new Route(UTILITY + "screen.blocks.ScreenTileEntity", 10),
            "rftoolsutility:spawner", new Route(UTILITY + "spawner.blocks.SpawnerTileEntity", 0),
            "rftoolsutility:environmental_controller", new Route(
                    UTILITY + "environmental.blocks.EnvironmentalControllerTileEntity", 6));

    private McjtylibModuleInstallActions() {}

    private static Route power(String tier) {
        return new Route(POWER + tier + "TileEntity", POWER + "TileEntity", 0);
    }

    record Route(String tile, String owner, int last) {
        Route(String tile, int last) {
            this(tile, tile, last);
        }
    }

    static Route route(Block block, BlockEntity holder) {
        if (holder == null) return null;
        var route = ROUTES.get(BuiltInRegistries.BLOCK.getKey(block).toString());
        return route != null && route.tile().equals(holder.getClass().getName()) ? route : null;
    }

    static Witness capture(Route route, ServerPlayer player, ServerLevel level, BlockPos position, Block block,
                           BlockEntity holder, Inventory inventory) throws ReflectiveOperationException {
        Class<?> owner = holder.getClass();
        if (!route.owner().equals(route.tile())) owner = owner.getSuperclass();
        if (owner == null || !route.owner().equals(owner.getName()) || holder.getLevel() != level
                || !position.equals(holder.getBlockPos())) return null;

        var field = owner.getDeclaredField("items");
        if (!HANDLER.equals(field.getType().getName()) || !field.trySetAccessible()
                || !(field.get(holder) instanceof IItemHandlerModifiable handler)
                || level.getCapability(Capabilities.ItemHandler.BLOCK, position, null) != handler) return null;
        var receiver = field.getType().getDeclaredField("tileEntity");
        if (!receiver.trySetAccessible() || receiver.get(handler) != holder) return null;

        int slots = handler.getSlots();
        if (slots <= route.last() || slots > MAX_BACKING_SLOTS) return null;
        return new Witness(player, level, position, block, holder, field, handler, inventory, slots, route.last());
    }

    static boolean commandActive() {
        return DirectStoreActions.frameCommandActive() || CommandCreditGuard.active();
    }

    static final class Witness {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos position;
        private final Block block;
        private final BlockEntity holder;
        private final Field field;
        private final IItemHandlerModifiable handler;
        private final Inventory inventory;
        private final ItemStack[] storeBefore;
        private final ItemStack[] playerBefore;
        private final int handSlot;
        private final int last;
        private final int destination;
        private final ItemStack moved;
        private boolean observed;
        private boolean repeated;
        private boolean completed;
        private boolean command;

        private Witness(ServerPlayer player, ServerLevel level, BlockPos position, Block block, BlockEntity holder,
                        Field field, IItemHandlerModifiable handler, Inventory inventory, int slots, int last) {
            this.player = player;
            this.level = level;
            this.position = position;
            this.block = block;
            this.holder = holder;
            this.field = field;
            this.handler = handler;
            this.inventory = inventory;
            this.handSlot = inventory.selected;
            this.last = last;
            this.storeBefore = new ItemStack[slots];
            this.playerBefore = new ItemStack[inventory.getContainerSize()];
            int firstEmpty = -1;
            for (int slot = 0; slot < storeBefore.length; slot++) {
                storeBefore[slot] = handler.getStackInSlot(slot).copy();
                if (firstEmpty == -1 && slot <= last && storeBefore[slot].isEmpty()) firstEmpty = slot;
            }
            for (int slot = 0; slot < playerBefore.length; slot++) {
                playerBefore[slot] = inventory.getItem(slot).copy();
            }
            this.destination = firstEmpty;
            this.moved = playerBefore[handSlot].copyWithCount(1);
        }

        boolean observe(ItemStack stack, InteractionHand hand, int first, int last, BooleanSupplier original)
                throws IllegalAccessException {
            repeated |= observed;
            boolean enter = !observed && destination >= 0 && !moved.isEmpty()
                    && first == 0 && last == this.last && hand == InteractionHand.MAIN_HAND
                    && !player.isShiftKeyDown() && stack == player.getMainHandItem() && matches(false);
            observed = true;
            completed = false;
            if (!enter) return original.getAsBoolean();
            command = commandActive();
            boolean accepted = original.getAsBoolean();
            command |= commandActive();
            completed = accepted && matches(true);
            return accepted;
        }

        boolean commandTainted(long commandAtBegin) {
            return command || commandActive() || commandAtBegin != CommandEntryCount.count();
        }

        Transfer transfer() throws IllegalAccessException {
            if (repeated || !completed || !matches(true)) return null;
            return new Transfer(TransactionDirection.DEPOSIT, InventoryItemIdentity.of(moved), 1L);
        }

        private boolean matches(boolean installed) throws IllegalAccessException {
            if (player.serverLevel() != level || player.getInventory() != inventory || inventory.selected != handSlot
                    || inventory.getContainerSize() != playerBefore.length || !level.hasChunkAt(position)
                    || level.getBlockEntity(position) != holder || holder.getLevel() != level || holder.isRemoved()
                    || level.getBlockState(position).getBlock() != block || holder.getBlockState().getBlock() != block
                    || field.get(holder) != handler || handler.getSlots() != storeBefore.length
                    || level.getCapability(Capabilities.ItemHandler.BLOCK, position, null) != handler) return false;

            for (int slot = 0; slot < storeBefore.length; slot++) {
                ItemStack expected = installed && slot == destination ? moved : storeBefore[slot];
                if (!ItemStack.matches(expected, handler.getStackInSlot(slot))) return false;
            }
            for (int slot = 0; slot < playerBefore.length; slot++) {
                ItemStack expected = playerBefore[slot];
                if (installed && slot == handSlot) expected = expected.copyWithCount(expected.getCount() - 1);
                if (!ItemStack.matches(expected, inventory.getItem(slot))) return false;
            }
            return true;
        }
    }
}
