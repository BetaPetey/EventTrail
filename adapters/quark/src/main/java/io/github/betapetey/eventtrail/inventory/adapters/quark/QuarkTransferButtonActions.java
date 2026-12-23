package io.github.betapetey.eventtrail.inventory.adapters.quark;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.BalancedTransferWriter;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.WholeMenuPhysicalTargetResolver;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Quark's Insert, Smart Deposit, Extract and Restock buttons and keys: one packet, one {@code Transfer.execute()}.
 * What that call moved is read in the player's own inventory and in the block or blocks behind the open screen; only
 * the blocks get rows. With no block behind the screen (an Ender Chest, a chest boat or minecart, a box held in the
 * hand) the call is one tracker action, and gets the rows a click there gets. The one case
 * {@link QuarkSmartTransferActions} proves move by move (Smart Deposit into a single vanilla chest) stays with it, and
 * this class writes nothing for it.
 *
 * <p>No row and one gap when neither a proved block nor a tracked screen is behind it, when what moved does not
 * balance, when a block does not hold the items in its own saved data, or when a command ran inside the call.</p>
 */
public final class QuarkTransferButtonActions {
    private static final String HANDLER = "org.violetmoon.quark.base.handler.InventoryTransferHandler";
    private static final String TRANSFER = HANDLER + "$Transfer";
    private static final String RESTOCK = HANDLER + "$Restock";
    private static final QuarkHeldShulkerMenuAdapter QUARK = new QuarkHeldShulkerMenuAdapter();
    private static final String PROVIDER = "quark-transfer-button-4.1-488";
    private static final String SITE = "adapter:QuarkTransferButtonActions";

    /** The block entity or entities whose own store the open screen shows. */
    interface Screens {
        Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget> resolve(AbstractContainerMenu menu,
                                                                         Inventory inventory, Level level);
    }

    // Package-private for the test, whose double chest needs the compound's halves read without the game's mixin.
    static Screens screens = (menu, inventory, level) ->
            WholeMenuPhysicalTargetResolver.resolveByBacking(menu, inventory, level, menu.slots.size());

    /** One click's readings, taken before Quark's call. */
    private static final class Reading {
        ServerPlayer player;
        ServerLevel level;
        AbstractContainerMenu menu;
        /** The blocks behind the screen, both halves of a double chest; empty when none is proved. */
        final List<BlockEntity> blocks = new ArrayList<>(2);
        final List<CompoundTag> saved = new ArrayList<>(2);
        /** The player's inventory first, then each block. */
        final List<Map<InventoryItemIdentity, Long>> totals = new ArrayList<>(3);
        final long when = System.currentTimeMillis();
        long commandMark;
        boolean commandAtStart;
        /** The screen is open and usable, and no block or blocks show it. */
        boolean noBlock;
    }

    private QuarkTransferButtonActions() {
    }

    /** True for the one case the move-by-move Smart Deposit observer writes itself (or reports its own gap for). */
    public static boolean landedSmartDeposit(Player actor, boolean smart, String receiver) {
        if (!smart || !TRANSFER.equals(receiver) || actor == null) return false;
        AbstractContainerMenu menu = actor.containerMenu;
        return menu != null && menu.getClass() == ChestMenu.class
                && ((ChestMenu) menu).getContainer() instanceof ChestBlockEntity chest
                && chest.getClass() == ChestBlockEntity.class && chest.getBlockState().is(Blocks.CHEST)
                && chest.getBlockState().getValue(ChestBlock.TYPE) == ChestType.SINGLE;
    }

    /**
     * Around {@code execute()}. Returns false, without running {@code original}, for the one case the move-by-move
     * observer follows; otherwise runs {@code original} exactly once, whatever happens here, and returns true.
     */
    public static boolean run(Player actor, boolean smart, String receiver, Runnable original) {
        return run(actor, smart, receiver, QuarkSmartTransferActions::nativeCallers, original);
    }

    static boolean run(Player actor, boolean smart, String receiver, Supplier<List<String>> callers, Runnable original) {
        boolean landed = false;
        try {
            landed = landedSmartDeposit(actor, smart, receiver);
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.QUARK, SITE + ".route", failure);
        }
        if (landed) return false;
        execute(actor, receiver, callers, original);
        return true;
    }

    private static void execute(Player actor, String receiver, Supplier<List<String>> callers, Runnable original) {
        Reading before = null;
        try {
            before = before(actor, receiver, callers);
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.QUARK, SITE + ".before", failure);
        }
        if (before == null) {
            original.run();
            return;
        }
        UniversalContainerTracker.ActionToken screen = before.noBlock
                ? UniversalContainerTracker.beforeScreenTransfer(AdapterKey.QUARK, before.player, before.menu)
                : null;
        if (screen != null) {
            boolean ran = false;
            try {
                original.run();
                ran = true;
            } finally {
                if (!ran) UniversalContainerTracker.screenTransferFailed(screen);
            }
            UniversalContainerTracker.afterScreenTransfer(before.player, before.menu, screen);
            return;
        }
        BlockPos first = before.blocks.isEmpty() ? null : before.blocks.get(0).getBlockPos();
        BlockPos second = before.blocks.size() < 2 ? null : before.blocks.get(1).getBlockPos();
        try (DirectStoreClaims.Claim one = DirectStoreClaims.claim(before.level, first);
             DirectStoreClaims.Claim other = DirectStoreClaims.claim(before.level, second)) {
            original.run();
            try {
                after(before);
            } catch (RuntimeException | LinkageError failure) {
                AdapterFailSafe.report(AdapterKey.QUARK, SITE + ".after", failure);
            }
        }
        // Quark changed the inventory outside the tracker: a stack still held on the mouse is kept, with fresh totals.
        UniversalContainerTracker.onCommittedPlayerInventoryMutation(before.player);
    }

    private static Reading before(Player actor, String receiver, Supplier<List<String>> callers) {
        // Only the server's own button packet: a mod calling the helper itself is not this player's click.
        if (!TRANSFER.equals(receiver) && !RESTOCK.equals(receiver)) return null;
        if (!(actor instanceof ServerPlayer player) || !live(player) || player.containerMenu == null
                || player.containerMenu == player.inventoryMenu
                || !QuarkSmartTransferActions.NATIVE_CALLERS.equals(callers.get())
                || !EventTrailManager.getInstance().admitCapture()) return null;
        Reading reading = new Reading();
        reading.commandMark = CommandEntryCount.count();
        reading.commandAtStart = CommandPresence.inCommand();
        reading.player = player;
        reading.level = player.serverLevel();
        reading.menu = player.containerMenu;
        reading.totals.add(BalancedTransferWriter.totals(player.getInventory()));
        var target = screens.resolve(reading.menu, player.getInventory(), reading.level).orElse(null);
        if (!reading.menu.stillValid(player)) return reading;
        if (target == null) {
            reading.noBlock = true;
            return reading;
        }
        for (BlockEntity block : target.ownershipMembers()) {
            // Reading an unrolled loot chest would roll it with no player.
            if (!(block instanceof Container container) || !current(reading.level, block)
                    || block instanceof RandomizableContainer loot && loot.getLootTable() != null) {
                reading.blocks.clear();
                reading.saved.clear();
                reading.totals.subList(1, reading.totals.size()).clear();
                return reading;
            }
            reading.blocks.add(block);
            reading.saved.add(block.saveWithoutMetadata(reading.level.registryAccess()));
            reading.totals.add(BalancedTransferWriter.totals(container));
        }
        return reading;
    }

    private static void after(Reading before) {
        List<Map<InventoryItemIdentity, Long>> now = new ArrayList<>(before.totals.size());
        now.add(BalancedTransferWriter.totals(before.player.getInventory()));
        if (before.blocks.isEmpty()) {
            // Nothing left or reached the player: there was nothing to miss.
            if (!now.get(0).equals(before.totals.get(0))) gap("the open screen has no proved block behind it");
            return;
        }
        for (BlockEntity block : before.blocks) now.add(BalancedTransferWriter.totals((Container) block));
        BalancedTransferWriter.Moves moves = BalancedTransferWriter.between(before.totals, now);
        if (moves.nothing()) return;
        if (before.commandAtStart || CommandPresence.inCommand() || CommandEntryCount.count() != before.commandMark) {
            gap("a command ran during the click");
            return;
        }
        if (moves.unbalanced()) {
            gap("what left one side is not what arrived at the other");
            return;
        }
        if (!live(before.player) || before.player.containerMenu != before.menu) {
            gap("the player or the screen changed during the click");
            return;
        }
        List<ContainerTarget> targets = new ArrayList<>(before.totals.size());
        targets.add(null);
        for (int index = 0; index < before.blocks.size(); index++) {
            int store = index + 1;
            if (moves.moved().values().stream().allMatch(change -> change[store] == 0)) {
                targets.add(null);
                continue;
            }
            ContainerTarget target = target(before, index);
            if (target == null) {
                gap("the block does not hold these items itself");
                return;
            }
            targets.add(target);
        }
        BalancedTransferWriter.write(before.player, before.when, BalancedTransferWriter.newAction(), 1L, moves,
                targets, PROVIDER);
    }

    /** The changed block, which must show the change in its own saved data: a link saves nothing new. */
    private static ContainerTarget target(Reading before, int index) {
        BlockEntity block = before.blocks.get(index);
        if (!current(before.level, block)
                || block.saveWithoutMetadata(before.level.registryAccess()).equals(before.saved.get(index))) {
            return null;
        }
        BlockPos pos = block.getBlockPos().immutable();
        String dimension = before.level.dimension().location().toString();
        ContainerTarget at = ContainerTarget.block(dimension, pos,
                DisplayNameResolver.blockDisplayName(before.level.getBlockState(pos).getBlock()),
                BackingContextKind.WORLD_BLOCK,
                dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
        return PhysicalContainerLocationBinding.capture(before.level, at, List.of(block), () -> !block.isRemoved())
                .flatMap(PhysicalContainerLocationBinding::currentTarget).orElse(null);
    }

    private static boolean current(ServerLevel level, BlockEntity block) {
        return !block.isRemoved() && block.getLevel() == level && level.hasChunkAt(block.getBlockPos())
                && level.getBlockEntity(block.getBlockPos()) == block;
    }

    private static boolean live(ServerPlayer player) {
        return player.server != null && player.server.isSameThread() && !player.isRemoved() && !player.isSpectator()
                && NeoForgePlayerProvenance.isAdmittedPlayer(player)
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void gap(String detail) {
        UniversalContainerTracker.reportUnattributableAction(QUARK, "Quark transfer button: " + detail);
    }
}
