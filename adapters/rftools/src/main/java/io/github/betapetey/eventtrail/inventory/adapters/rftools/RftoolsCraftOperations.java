package io.github.betapetey.eventtrail.inventory.adapters.rftools;

import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import mcjty.rftoolsstorage.craftinggrid.IItemSource;
import mcjty.rftoolsstorage.craftinggrid.RFCraftingRecipe;
import mcjty.rftoolsstorage.craftinggrid.TileEntityItemSource;
import mcjty.rftoolsstorage.modules.scanner.blocks.StorageScannerContainer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

import java.util.HashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Accounts for ingredient calls made within one native scanner craft command. */
public final class RftoolsCraftOperations {
    private static final ThreadLocal<Frame> FRAME = new ThreadLocal<>();

    private RftoolsCraftOperations() {}

    public static void craftFromGrid(Player player, int count, boolean test, BlockPos pos,
            ResourceKey<Level> dimension, Runnable original) {
        Frame previous = FRAME.get();
        if (previous != null) {
            previous.valid = false;
            original.run();
            return;
        }
        Frame frame = null;
        try {
            if (!test && !RftoolsScannerOperations.disabled()
                    && player instanceof ServerPlayer serverPlayer && RftoolsScannerOperations.human(serverPlayer)
                    && serverPlayer.containerMenu instanceof StorageScannerContainer menu
                    && pos != null && dimension != null) {
                var binding = RftoolsStorageMenuAdapter.current(new MenuAdapterContext(menu, serverPlayer, false)).orElse(null);
                if (binding != null && pos.equals(binding.nativePosition) && serverPlayer.getServer() != null
                        && serverPlayer.getServer().getLevel(dimension) == binding.level
                        && binding.level.getBlockEntity(pos) == binding.scanner) {
                    var anchor = binding.target().orElse(null);
                    if (anchor != null) {
                        frame = new Frame(binding, anchor);
                        frame.token = UniversalContainerTracker.beforeAuthoritativeMenuAction(serverPlayer, menu);
                        if (frame.token == null) frame = null;
                    }
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            fail(frame, "craftFromGrid", failure);
            abort(frame);
            frame = null;
        }
        if (frame == null) {
            original.run();
            return;
        }
        FRAME.set(frame);
        boolean completed = false;
        try {
            original.run();
            completed = true;
            finish(frame);
        } finally {
            try {
                if (!frame.finished) abort(frame);
            } finally {
                if (!completed) frame.binding.invalidate();
                FRAME.remove();
            }
        }
    }

    public static void craftItems(Player player, int count, RFCraftingRecipe recipe, IItemSource source,
            Runnable original) {
        Frame frame = FRAME.get();
        if (frame == null) {
            original.run();
            return;
        }
        if (++frame.craftItemsCalls != 1 || player != frame.player || source == null
                || source.getClass() != TileEntityItemSource.class || frame.inCraft) {
            frame.valid = false;
        }
        if (!frame.valid) {
            original.run();
            return;
        }
        frame.source = (TileEntityItemSource) source;
        frame.inCraft = true;
        boolean completed = false;
        try {
            original.run();
            completed = true;
        } finally {
            frame.inCraft = false;
            if (!completed) frame.valid = false;
        }
    }

    public static ItemStack extracted(TileEntityItemSource self, IItemHandler handler, int slot, int amount,
            boolean simulate, Supplier<ItemStack> original) {
        Frame frame = activeSource(self);
        if (frame == null) return original.get();
        ItemStack result;
        boolean completed = false;
        try {
            result = original.get();
            completed = true;
        } finally {
            if (!completed) frame.valid = false;
        }
        try {
            if (frame.valid && !simulate && result != null && !result.isEmpty() && !ownInventory(frame, handler)) {
                frame.net.merge(InventoryItemIdentity.of(result), (long) result.getCount(), Math::addExact);
            }
        } catch (RuntimeException | LinkageError failure) {
            fail(frame, "extracted", failure);
        }
        return result;
    }

    public static boolean returned(TileEntityItemSource self, Object handler, int slot, ItemStack stack,
            BooleanSupplier original) {
        Frame frame = activeSource(self);
        if (frame == null) return original.getAsBoolean();
        Ingredient ingredient = beforeReturn(frame, handler, stack, "returned");
        boolean result;
        boolean completed = false;
        try {
            result = original.getAsBoolean();
            completed = true;
        } finally {
            if (!completed) frame.valid = false;
        }
        if (result && ingredient != null) accountReturn(frame, ingredient, 0, "returned");
        return result;
    }

    public static int returnedAnySlot(TileEntityItemSource self, Object handler, ItemStack stack,
            IntSupplier original) {
        Frame frame = activeSource(self);
        if (frame == null) return original.getAsInt();
        Ingredient ingredient = beforeReturn(frame, handler, stack, "returnedAnySlot");
        int remaining;
        boolean completed = false;
        try {
            remaining = original.getAsInt();
            completed = true;
        } finally {
            if (!completed) frame.valid = false;
        }
        if (ingredient != null) accountReturn(frame, ingredient, remaining, "returnedAnySlot");
        return remaining;
    }

    private static Frame activeSource(TileEntityItemSource source) {
        Frame frame = FRAME.get();
        return frame != null && frame.valid && frame.inCraft && frame.source == source ? frame : null;
    }

    private static boolean ownInventory(Frame frame, IItemHandler handler) {
        return handler instanceof InvWrapper wrapper && wrapper.getInv() == frame.player.getInventory();
    }

    private static Ingredient beforeReturn(Frame frame, Object handler, ItemStack stack, String site) {
        try {
            if (!(handler instanceof IItemHandler inventory)) {
                frame.valid = false;
                return null;
            }
            int count = stack.getCount();
            InventoryItemIdentity identity = ownInventory(frame, inventory) ? null : InventoryItemIdentity.of(stack);
            return new Ingredient(identity, count);
        } catch (RuntimeException | LinkageError failure) {
            fail(frame, site, failure);
            return null;
        }
    }

    private static void accountReturn(Frame frame, Ingredient ingredient, int remaining, String site) {
        if (!frame.valid) return;
        try {
            if (remaining < 0 || remaining > ingredient.count) {
                frame.valid = false;
            } else if (ingredient.identity != null && remaining < ingredient.count) {
                frame.net.merge(ingredient.identity, (long) remaining - ingredient.count, Math::addExact);
            }
        } catch (RuntimeException | LinkageError failure) {
            fail(frame, site, failure);
        }
    }

    private static void finish(Frame frame) {
        try {
            if (FRAME.get() != frame || !frame.valid || frame.craftItemsCalls != 1 || frame.source == null
                    || !frame.binding.current() || !frame.anchor.equals(frame.binding.target().orElse(null))
                    || frame.net.values().stream().anyMatch(quantity -> quantity < 0)) {
                abort(frame);
                return;
            }
            frame.net.forEach((identity, quantity) -> {
                if (quantity > 0) {
                    UniversalContainerTracker.recordAuthoritativeTransfer(frame.player, identity.stackWithCount(1),
                            TransactionDirection.WITHDRAWAL, quantity);
                }
            });
            UniversalContainerTracker.afterSuccessfulMenuAction(frame.player, frame.binding.menu, frame.token);
            frame.finished = true;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            fail(frame, "finish", failure);
        }
    }

    private static void fail(Frame frame, String site, Throwable failure) {
        if (frame != null) frame.valid = false;
        RftoolsScannerOperations.observationFailed("adapter:RftoolsCraftOperations." + site, failure);
    }

    private static void abort(Frame frame) {
        if (frame == null || frame.token == null || frame.finished) return;
        frame.finished = true;
        try {
            UniversalContainerTracker.menuActionFailed(frame.token);
        } catch (RuntimeException | LinkageError failure) {
            fail(frame, "abort", failure);
        }
    }

    public static int retainedFrames() {
        return FRAME.get() == null ? 0 : 1;
    }

    private record Ingredient(InventoryItemIdentity identity, int count) {}

    private static final class Frame {
        final RftoolsScannerBinding binding;
        final ServerPlayer player;
        final ContainerTarget anchor;
        final HashMap<InventoryItemIdentity, Long> net = new HashMap<>();
        UniversalContainerTracker.ActionToken token;
        TileEntityItemSource source;
        boolean valid = true;
        boolean finished;
        boolean inCraft;
        int craftItemsCalls;

        Frame(RftoolsScannerBinding binding, ContainerTarget anchor) {
            this.binding = binding;
            this.player = binding.player;
            this.anchor = anchor;
        }
    }
}
